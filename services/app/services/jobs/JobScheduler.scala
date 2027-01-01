package services.jobs

import db.scalikejdbc.DbErrors
import db.scalikejdbc.{PoolTxRunner, SqlLogging}
import play.api.{Configuration, Logging}
import scalikejdbc.DBSession
import services.LogSafe
import services.jobs.FetchingJobHandler.Step

import java.net.InetAddress
import java.util.UUID
import java.util.concurrent._
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable
import scala.concurrent.duration._
import scala.util.Try
import scala.util.control.NonFatal

/** Runs [[Job]]s in the background: one step at a time, taking turns, on a small pool of
  * its own threads, separate from Play's dispatchers, so jobs never hold a request thread.
  *
  *  - '''Claiming and the lease.''' Every `pollInterval` the scheduler claims queued jobs of
  *    the kinds it has handlers for, and running jobs whose heartbeat is older than the
  *    `lease` (their instance died). It renews the heartbeat of the jobs it holds every
  *    `heartbeatInterval`; each step renews it too. On a graceful stop it hands its running
  *    jobs back to the queue, so the next instance takes them at once; after a crash they
  *    are taken over when the lease expires. So is a job the scheduler dropped without
  *    recording why (a step or fetch that crashed on a database error): it holds it no
  *    more, so its heartbeat stops. Each step checks, under the job's row lock,
  *    that this instance still owns the job, so two instances never run the same job.
  *    A job taken over this way `maxAttempts` times (claims since its last Retry, `attempts`)
  *    is failed instead of claimed again ([[giveUpIfExhausted]]): a step that ends the JVM
  *    would otherwise restart the site every lease, forever.
  *  - '''Turns.''' A worker runs one step (one chunk) of one job, then the job goes back in
  *    line. The next step goes to the contest that has had the least step time, and
  *    within it to the job that has had the least ("virtual time", as in a fair-share
  *    scheduler): a job whose steps are cheap gets more of them, so a small job finishes
  *    in seconds while a big one runs, and one contest's many jobs don't starve another
  *    contest's. A job or contest that arrives starts level with the least served one
  *    present, so it neither waits behind the others nor monopolizes the workers.
  *  - '''Priority.''' A job of a kind whose handler has [[JobHandler.priority]] (a rebalance,
  *    which holds its round paused) gets the next free worker before the turns are considered.
  *  - '''Limits.''' At most `workers` steps run at once overall, and at most the kind's
  *    concurrency limit of one kind (e.g. 2 distributions, 1 Commons import).
  *  - '''The fetch lane.''' A handler that calls an external API before each step
  *    (a [[FetchingJobHandler]], e.g. a page of Commons files) has it called on
  *    a pool of its own (`fetchWorkers`), within the kind's limit; the job takes its turn
  *    for a step once the fetch is done. A slow API thus never holds one of the few
  *    workers that write to the database, and only step time counts in the turns.
  *  - '''Cancel and retry''' go through the job's row lock: a cancel waits for the
  *    running step (a chunk, short) to commit, then the job stops.
  *
  * In `inline` mode (tests, scripts) there are no threads: a job is claimed when it is
  * created and run to its end by the thread that calls [[started]].
  *
  * @param claimContests the contests whose jobs its poll claims; None (production) every job's. A spec's scheduler
  *                      that runs beside other specs is given its example's contests, so that its poll reads no other
  *                      spec's job (testing practices §2.7)
  */
class JobScheduler(handlerList: Seq[JobHandler], val settings: JobScheduler.Settings,
    claimContests: Option[Set[Long]] = None) extends Logging {

  import JobScheduler._

  /** This app instance, as the owner of the jobs it runs. */
  val instanceId: String = {
    val host = Try(InetAddress.getLocalHost.getHostName).getOrElse("host")
    s"$host-${ProcessHandle.current().pid()}-${UUID.randomUUID().toString.take(8)}".take(64)
  }

  private val handlers: Map[String, JobHandler] = handlerList.map(h => h.kind -> h).toMap

  def handler(kind: String): Option[JobHandler] = handlers.get(kind)

  /** What the job does (its handler's title, e.g. "Distributing images to round {0}"), or its kind: a message key,
    * made a text by `views.JobTitleText`.
    */
  def title(job: Job): JobTitle =
    handler(job.kind).fold[JobTitle](JobTitle.Plain(JobTitle.KindKey, Seq(job.kind)))(_.title(job))

  private def `inline`: Boolean = settings.mode == Mode.Inline

  // ── background machinery ───────────────────────────────────────────────────

  private final class Held(val id: Long, val kind: String, val contestId: Option[Long], var vtime: Long) {
    var inFlight = false

    /** On the fetch lane now. */
    var fetching = false

    /** What a fetch got, as the step that writes it: the step may run. */
    var fetched: Option[Step] = None
  }

  private val lock = new Object
  private val held = mutable.LinkedHashMap.empty[Long, Held]

  /** Step time (ns) per contest with held jobs: the contests' virtual time. */
  private val contestTime = mutable.Map.empty[Option[Long], Long]
  private val inFlightByKind = mutable.Map.empty[String, Int].withDefaultValue(0)
  private var inFlightTotal = 0
  private val fetchingByKind = mutable.Map.empty[String, Int].withDefaultValue(0)
  private var fetchingTotal = 0

  private def priority(h: Held): Boolean = handlers.get(h.kind).exists(_.priority)

  private def external(h: Held): Boolean = handlers.get(h.kind).exists(_.isInstanceOf[FetchingJobHandler[_]])

  /** Adds a claimed job, level with the least served job, and its contest level with the
    * least served contest (caller holds `lock`).
    */
  private def hold(id: Long, kind: String, contestId: Option[Long]): Unit = {
    val start = if (held.isEmpty) 0L else held.values.map(_.vtime).min
    if (!contestTime.contains(contestId))
      contestTime(contestId) = if (contestTime.isEmpty) 0L else contestTime.values.min
    held.put(id, new Held(id, kind, contestId, start))
  }

  private def release(h: Held): Unit = {
    held.remove(h.id)
    if (!held.values.exists(_.contestId == h.contestId)) contestTime.remove(h.contestId)
  }
  @volatile private var stopping = false
  @volatile private var lastPollWarning = 0L

  private var workers: ExecutorService = _
  private var fetchers: ExecutorService = _
  private var timer: ScheduledExecutorService = _

  def start(): Unit =
    if (!`inline` && timer == null) {
      workers = Executors.newFixedThreadPool(settings.workers, threadFactory("job-worker"))
      fetchers = Executors.newFixedThreadPool(settings.fetchWorkers, threadFactory("job-fetcher"))
      timer = Executors.newSingleThreadScheduledExecutor(threadFactory("job-scheduler"))
      val poll = settings.pollInterval.toMillis
      timer.scheduleWithFixedDelay(() => this.poll(), poll, poll, TimeUnit.MILLISECONDS)
      val hb = settings.heartbeatInterval.toMillis
      timer.scheduleWithFixedDelay(() => heartbeat(), hb, hb, TimeUnit.MILLISECONDS)
      logger.info(
        s"Job scheduler $instanceId: ${settings.workers} workers, ${settings.fetchWorkers} fetchers, " +
          s"limits ${settings.kindLimits}, " +
          s"kinds ${handlers.keys.mkString(", ")}"
      )
    }

  /** Stops taking steps, lets the running ones finish, and hands this instance's running
    * jobs back to the queue.
    */
  def stop(): Unit =
    if (timer != null) {
      stopping = true
      timer.shutdownNow()
      fetchers.shutdownNow() // an interrupted fetch is redone by whoever resumes the job
      workers.shutdown()
      if (!workers.awaitTermination(settings.lease.toSeconds / 2 max 1, TimeUnit.SECONDS))
        logger.warn(s"Job scheduler $instanceId: steps still running at shutdown")
      try {
        val n = PoolTxRunner.autoCommit(implicit s => JobJdbc.requeueOwned(instanceId, heldJobs.toSeq))
        if (n > 0) logger.info(s"Job scheduler $instanceId: $n running jobs handed back to the queue")
      } catch { case NonFatal(e) => logger.warn(s"Job scheduler $instanceId: could not requeue its jobs", e) }
      timer = null
    }

  /** Whether [[start]] started the background threads (and [[stop]] hasn't stopped them): for the tests' runner of one
    * job by its id, which refuses a started scheduler (testing practices §2.7); production doesn't call it.
    */
  private[jobs] def isStarted: Boolean = timer != null

  /** Claims what is claimable now instead of at the next poll (a job was just created). */
  def wake(): Unit = if (!`inline` && timer != null && !stopping) timer.execute(() => poll())

  private[jobs] def poll(): Unit =
    if (!stopping && tableReady())
      try {
        // the poll's read, before its claims (each an auto-commit write of its own)
        val ids = PoolTxRunner.read(implicit s =>
          JobJdbc.claimable(handlers.keys.toSeq, settings.lease.toSeconds, limit = 200, contests = claimContests))
        val known = lock.synchronized(held.keySet.toSet)
        ids.filterNot(known.contains).foreach { id =>
          if (PoolTxRunner.autoCommit(implicit s =>
              JobJdbc.claim(id, instanceId, settings.lease.toSeconds, settings.maxAttempts)))
            // read after the claim committed: the job as claimed
            PoolTxRunner.read(implicit s => JobJdbc.findById(id)).foreach { j =>
              lock.synchronized(hold(id, j.kind, j.contestId))
            }
          else
            // one row that can't be given up (e.g. unreadable) must not stop the others' claims
            try giveUpIfExhausted(id)
            catch { case NonFatal(e) => logger.error(s"Job $id: could not give it up after its attempts", e) }
        }
        dispatch()
      } catch {
        // e.g. the job table not migrated yet: once a minute, not every poll
        case NonFatal(e) =>
          val now = System.currentTimeMillis()
          if (now - lastPollWarning > 60000) {
            lastPollWarning = now
            logger.warn(s"Job scheduler $instanceId: poll failed: ${SqlLogging.describe(e)}")
          }
      }

  @volatile private var tableExists = false

  /** The job table exists. The app starts the scheduler only after the migrations
    * (modules.JobSchedulerProvider depends on modules.DatabaseMigrations); a scheduler started
    * on a database without the table yet waits instead of failing a query every poll.
    */
  private def tableReady(): Boolean =
    tableExists || {
      tableExists =
        // a read of its own, only until the table is first found (the heartbeat asks too)
        try PoolTxRunner.read(implicit s => JobJdbc.tableExists())
        catch { case NonFatal(_) => false }
      tableExists
    }

  private def heartbeat(): Unit =
    try {
      if (!stopping && tableReady())
        PoolTxRunner.autoCommit(implicit s => JobJdbc.heartbeat(instanceId, heldJobs.toSeq))
    } catch { case NonFatal(e) => logger.warn(s"Job scheduler $instanceId: heartbeat failed", e) }

  private def limit(kind: String): Int = settings.kindLimits.getOrElse(kind, settings.defaultKindLimit)

  private def dispatch(): Unit = lock.synchronized {
    dispatchFetches()
    var more = true
    while (more && !stopping && inFlightTotal < settings.workers) {
      val ready = held.values.filter(h =>
        !h.inFlight && !h.fetching && (h.fetched.isDefined || !external(h)) && inFlightByKind(h.kind) < limit(h.kind))
      if (ready.isEmpty) more = false
      else {
        // a priority kind's job first ([[JobHandler.priority]]), then by the turns
        val h = ready.minBy(h => (if (priority(h)) 0 else 1, contestTime.getOrElse(h.contestId, 0L), h.vtime, h.id))
        h.inFlight = true
        inFlightByKind(h.kind) += 1
        inFlightTotal += 1
        try workers.execute(() => work(h))
        catch {
          case _: RejectedExecutionException =>
            h.inFlight = false; inFlightByKind(h.kind) -= 1; inFlightTotal -= 1; more = false
        }
      }
    }
  }

  /** Sends the jobs that need a fetch before their next step to the fetch lane, in the
    * same order as steps, within the kinds' limits (caller holds `lock`).
    */
  private def dispatchFetches(): Unit = {
    var more = true
    while (more && !stopping && fetchingTotal < settings.fetchWorkers) {
      val ready = held.values.filter(h =>
        external(h) && !h.inFlight && !h.fetching && h.fetched.isEmpty && fetchingByKind(h.kind) < limit(h.kind))
      if (ready.isEmpty) more = false
      else {
        val h = ready.minBy(h => (contestTime.getOrElse(h.contestId, 0L), h.vtime, h.id))
        h.fetching = true
        fetchingByKind(h.kind) += 1
        fetchingTotal += 1
        try fetchers.execute(() => fetch(h))
        catch {
          case _: RejectedExecutionException =>
            h.fetching = false; fetchingByKind(h.kind) -= 1; fetchingTotal -= 1; more = false
        }
      }
    }
  }

  private def fetch(h: Held): Unit = {
    var step: Option[Step] = None
    try step = prepareStep(h.id)
    catch { case NonFatal(e) => logger.error(s"Job ${h.id}: fetch crashed", e) }
    finally
      lock.synchronized {
        h.fetching = false
        fetchingByKind(h.kind) -= 1
        fetchingTotal -= 1
        if (step.isDefined) h.fetched = step else release(h)
      }
    if (!stopping) dispatch()
  }

  private def work(h: Held): Unit = {
    val started = System.nanoTime()
    val again =
      try runStep(h.id, h.fetched)
      catch { case NonFatal(e) => logger.error(s"Job ${h.id}: step crashed", e); false }
    val took = System.nanoTime() - started
    lock.synchronized {
      h.inFlight = false
      h.fetched = None
      h.vtime += took
      contestTime(h.contestId) = contestTime.getOrElse(h.contestId, 0L) + took
      inFlightByKind(h.kind) -= 1
      inFlightTotal -= 1
      if (!again) release(h)
    }
    if (!stopping) dispatch()
  }

  /** The jobs this instance holds (claimed and not finished): for tests and diagnostics. */
  def heldJobs: Set[Long] = lock.synchronized(held.keySet.toSet)

  // ── the generic job API ────────────────────────────────────────────────────

  /** Creates a job in the caller's transaction, or returns its subject's active job
    * (Left) if it has one: the unique active dedupe key decides, also between instances.
    * Call [[started]] once the transaction has committed.
    */
  def enqueue(job: NewJob)(implicit session: DBSession): Either[Job, Job] = {
    require(handlers.contains(job.kind), s"no handler for job kind ${job.kind}")
    try {
      val id = JobJdbc.insert(job, owner = Option.when(`inline`)(instanceId))
      Right(JobJdbc.findById(id).get)
    } catch {
      case e: Throwable if JobJdbc.isDuplicateActive(e) =>
        // a plain read, the latest committed at READ COMMITTED (no lock on the active job's row,
        // which its running step holds before anything else)
        Left(job.dedupeKey.flatMap(JobJdbc.activeByDedupeKey(_)).getOrElse(throw e))
    }
  }

  /** A job was created or queued again and its transaction committed: in the background
    * the scheduler takes it at once; inline it runs to its end now.
    */
  def started(jobId: Long): Unit = if (`inline`) runInline(jobId) else wake()

  /** The job as it is now, `job` if it is gone: read again in a read of its own after the transaction that queued or
    * changed it committed (and [[started]]: inline, it has run to its end), so that the caller shows its state after.
    */
  def current(job: Job): Job = PoolTxRunner.read(implicit s => JobJdbc.findById(job.id)).getOrElse(job)

  /** Cancels a queued, running or failed job; waits for a running step to commit first.
    * @param by who cancels it (the job page's admin), for the handler's cleanup ([[StepContext.by]])
    * @return the job afterwards, None if it doesn't exist
    */
  def cancel(jobId: Long, by: Option[Long] = None): Option[Job] =
    // a refusal rolled back: the job read after it, as it is
    cancelOrRefuse(jobId, by).fold(_ => PoolTxRunner.read(implicit s => JobJdbc.findById(jobId)), identity)

  /** [[cancel]], or why the job's handler refuses it ([[JobHandler.onCancelled]] threw a
    * [[JobScheduler.CancelRefusal]]: rolled back, the job as it was), e.g. an account join after
    * its first round step.
    */
  def cancelOrRefuse(jobId: Long, by: Option[Long] = None): Either[JobScheduler.CancelRefused, Option[Job]] = {
    val ctx =
      try
        Right(PoolTxRunner.localTx { implicit s =>
          JobJdbc.lock(jobId).filter(j => j.isActive || j.isFailed).map { j =>
            val ctx = new StepContext(s, by)
            val state = handlers.get(j.kind).fold(j.state)(_.onCancelled(j, ctx))
            JobJdbc.update(jobId, JobStatus.Cancelled, state, progressOf(j), j.error)
            ctx
          }
        })
      catch {
        case refusal: JobScheduler.CancelRefusal => Left(JobScheduler.CancelRefused(refusal.messageKey, refusal.args: _*))
      }
    ctx.map { c =>
      c.foreach(runAfterCommit)
      handlers.values.foreach(_.forget(jobId))
      // read after the cancel committed
      PoolTxRunner.read(implicit s => JobJdbc.findById(jobId))
    }
  }

  /** Queues a failed job again; it resumes from its state.
    * @param explicit the user's Retry (the job's page). Only it resets `attempts`; an implicit
    *                 resume (the round form submitted again, "Distribute new files") keeps the
    *                 count, and refuses a job given up after its attempts
    *                 ([[JobScheduler.AttemptsRefusedKey]]): that one waits for the cause to be fixed
    * @param by       who retries it (the job page's admin), for the handler ([[StepContext.by]])
    * @return the job, or why it can't be retried
    */
  def retry(jobId: Long, explicit: Boolean = true, by: Option[Long] = None): Either[JobScheduler.RetryRefused, Job] = {
    val result =
      try
        PoolTxRunner.localTx { implicit s =>
          JobJdbc.lock(jobId) match {
            case None                   => Left(JobScheduler.RetryRefused("job.retry.missing"))
            case Some(j) if !j.isFailed => Left(JobScheduler.RetryRefused("job.retry.not.failed", j.status))
            case Some(j) if !explicit && j.failure.exists(_.key == JobError.AttemptsKey) =>
              Left(
                JobScheduler.RetryRefused(JobScheduler.AttemptsRefusedKey, j.failure.flatMap(_.reference).getOrElse("")))
            case Some(j) =>
              handlers.get(j.kind) match {
                case None    => Left(JobScheduler.RetryRefused("job.retry.no.handler", j.kind))
                case Some(h) =>
                  val ctx = new StepContext(s, by)
                  JobJdbc.requeue(jobId, h.onRetry(j, ctx), Option.when(`inline`)(instanceId), resetAttempts = explicit)
                  Right(ctx)
              }
          }
        }
      catch {
        case e: Throwable if JobJdbc.isDuplicateActive(e) =>
          Left(JobScheduler.RetryRefused("job.retry.duplicate"))
        // the handler's own refusal (onRetry), its transaction rolled back
        case refusal: JobScheduler.RetryRefusal => Left(JobScheduler.RetryRefused(refusal.messageKey, refusal.args: _*))
      }
    result.map { ctx =>
      runAfterCommit(ctx)
      started(jobId)
      // read after the requeue committed and started
      PoolTxRunner.read(implicit s => JobJdbc.findById(jobId)).get
    }
  }

  /** Waits until the job is no longer queued or running (scripts and tests). */
  def await(jobId: Long, timeout: FiniteDuration = 30.minutes): Job = {
    val deadline = timeout.fromNow
    var job = PoolTxRunner.read(implicit s => JobJdbc.findById(jobId)).getOrElse(
      throw new NoSuchElementException(s"Job $jobId not found"))
    while (job.isActive && deadline.hasTimeLeft()) {
      Thread.sleep(50)
      // a read of its own each poll: no connection held while another thread's step commits
      job = PoolTxRunner.read(implicit s => JobJdbc.findById(jobId)).get
    }
    job
  }

  // ── running steps ──────────────────────────────────────────────────────────

  private def runInline(jobId: Long): Unit = {
    var again = true
    while (again) again = runStep(jobId)
  }

  /** Prepares the next step of a job this instance owns, outside any transaction: the
    * handler's [[JobHandler.prepare]], or a [[FetchingJobHandler]]'s fetch. A failure
    * fails the job, unless the scheduler is stopping (an interrupted fetch): whoever
    * resumes the job prepares it again.
    * @return the step to run, None if it may not run
    */
  private[jobs] def prepareStep(jobId: Long): Option[Step] = {
    // closed before the preparation, which may read Commons
    val job = PoolTxRunner.read(implicit s => JobJdbc.findById(jobId)) match {
      case Some(j) if j.status == JobStatus.Running && j.owner.contains(instanceId) => j
      case _ => handlers.values.foreach(_.forget(jobId)); return None
    }
    handlers.get(job.kind) match {
      case None    => None
      case Some(h) =>
        try
          h match {
            case f: FetchingJobHandler[_] => Some(f.fetchStep(job))
            case _                        => h.prepare(job); Some(h.step)
          }
        catch {
          case e: Throwable if stopping && (NonFatal(e) || e.isInstanceOf[InterruptedException]) =>
            h.forget(jobId)
            None
          case NonFatal(e) =>
            val reference = LogSafe.newReference()
            logger.error(s"job_crashed ${JobScheduler.jobFields(job)} ref=$reference preparing=true", e)
            fail(jobId, JobError.crashed(reference))
            h.forget(jobId)
            None
        }
    }
  }

  /** Runs one step of a job this instance owns.
    * @param prepared the step, if the fetch lane has prepared it (else [[prepareStep]] does)
    * @return true if the job has more steps
    */
  private[jobs] def runStep(jobId: Long, prepared: Option[Step] = None): Boolean = {
    val step = prepared.orElse(prepareStep(jobId)) match {
      case Some(s) => s
      case None    => return false
    }
    // read again after the preparation (a Commons fetch may have taken long): still this instance's
    val job = PoolTxRunner.read(implicit s => JobJdbc.findById(jobId)) match {
      case Some(j) if j.status == JobStatus.Running && j.owner.contains(instanceId) => j
      case _ => handlers.values.foreach(_.forget(jobId)); return false
    }
    val h = handlers.get(job.kind) match {
      case Some(handler) => handler
      case None          => return false
    }

    var attempt = 0
    while (true) {
      try {
        val outcome = PoolTxRunner.localTx { implicit s =>
          JobJdbc.lock(jobId).filter(j => j.status == JobStatus.Running && j.owner.contains(instanceId)).map { j =>
            val ctx = new StepContext(s)
            val result = step(j, ctx)
            result match {
              case StepResult.Continue(state, p) => JobJdbc.update(jobId, JobStatus.Running, state, p, None)
              case done: StepResult.Done         =>
                JobJdbc.update(jobId, JobStatus.Done, done.state, done.progress, None)
                // queued once this job is done, in its transaction: the dedupe key is free now
                done.followUp.foreach { next =>
                  enqueue(next) match {
                    case Right(queued) =>
                      done.onFollowUpQueued(queued, s)
                      ctx.afterCommit(started(queued.id))
                    case Left(active) =>
                      logger.warn(s"Job $jobId: its follow-up was not queued, job ${active.id} holds its key")
                  }
                }
              case StepResult.Failed(error, state, p) =>
                // the job as it fails, with its error (a handler's change log entry keeps its reference)
                val after = h.onFailed(j.copy(state = state, error = Some(error.encode)), ctx)
                JobJdbc.update(jobId, JobStatus.Failed, after, p, Some(error.encode), giveBackClaim = true)
            }
            (result, ctx)
          }
        }
        outcome match {
          case None =>
            h.forget(jobId)
            return false
          case Some((result, ctx)) =>
            runAfterCommit(ctx)
            result match {
              case _: StepResult.Continue => return true
              case f: StepResult.Failed   =>
                logger.warn(
                  s"job_failed ${JobScheduler.jobFields(job)} error=${LogSafe.logValue(f.error.describe)}")
                h.forget(jobId)
                return false
              case _ =>
                logger.info(s"job_done ${JobScheduler.jobFields(job)}")
                h.forget(jobId)
                return false
            }
        }
      } catch {
        case NonFatal(e) if isTransient(e) && attempt < settings.transientRetries =>
          attempt += 1
          logger.warn(
            s"Job $jobId (${job.kind}): transient error, retrying the step ($attempt): ${SqlLogging.describe(e)}")
          Thread.sleep(100L * attempt)
        // a step's own check failed after its writes: thrown, so that the writes and the job's state roll back together;
        // the job fails with the check's key and the reference of this line, which has what it found (ids and counts)
        case failure: JobScheduler.StepCheckFailed =>
          val reference = LogSafe.newReference()
          logger.error(s"job_check_failed ${JobScheduler.jobFields(job)} ref=$reference error=${failure.error.key} " +
            LogSafe.logValue(failure.detail))
          fail(jobId, failure.error.copy(reference = Some(reference)))
          h.forget(jobId)
          return false
        case NonFatal(e) =>
          val reference = LogSafe.newReference()
          logger.error(s"job_crashed ${JobScheduler.jobFields(job)} ref=$reference", e)
          fail(jobId, JobError.crashed(reference))
          h.forget(jobId)
          return false
      }
    }
    false
  }

  /** Marks a job this instance runs as failed, with its handler's cleanup. */
  private def fail(jobId: Long, error: JobError): Unit =
    try {
      val ctx = PoolTxRunner.localTx { implicit s =>
        JobJdbc.lock(jobId).filter(j => j.status == JobStatus.Running && j.owner.contains(instanceId)).map { j =>
          val ctx = new StepContext(s)
          val state = handlers.get(j.kind).fold(j.state)(_.onFailed(j.copy(error = Some(error.encode)), ctx))
          JobJdbc.update(jobId, JobStatus.Failed, state, progressOf(j), Some(error.encode), giveBackClaim = true)
          ctx
        }
      }
      ctx.foreach(runAfterCommit)
    } catch {
      case NonFatal(e) =>
        logger.error(s"Job $jobId: could not record its failure (${LogSafe.logValue(error.describe)})", e)
    }

  /** Fails a running job whose lease expired after `maxAttempts` claims instead of claiming
    * it again: each of its runs ended without recording an outcome (a step that ended the
    * JVM, or a crash whose failure couldn't be written), so another run would do the same,
    * every lease, forever. Its handler's cleanup runs; if that fails too, the job is failed
    * without it, so the loop ends either way. A Retry starts the count again.
    */
  private[jobs] def giveUpIfExhausted(jobId: Long): Unit = {
    val reference = LogSafe.newReference()
    def record(cleanup: Boolean): Option[(Job, StepContext)] =
      PoolTxRunner.localTx { implicit s =>
        JobJdbc.lockExhausted(jobId, settings.lease.toSeconds, settings.maxAttempts).map { j =>
          val ctx = new StepContext(s)
          val error = JobError.attemptsExhausted(j.attempts, reference)
          val state = if (cleanup) handlers.get(j.kind).fold(j.state)(_.onFailed(j.copy(error = Some(error.encode)), ctx))
          else j.state
          JobJdbc.update(jobId, JobStatus.Failed, state, progressOf(j), Some(error.encode))
          (j, ctx)
        }
      }
    val `given` =
      try record(cleanup = true)
      catch {
        case NonFatal(e) =>
          logger.error(s"Job $jobId: its handler's cleanup failed while giving it up ref=$reference", e)
          record(cleanup = false)
      }
    `given`.foreach { case (j, ctx) =>
      logger.error(s"Job $jobId (${j.kind}): failed after ${j.attempts} claims that ended without an outcome " +
        s"(jobs.maxAttempts = ${settings.maxAttempts}) ref=$reference")
      runAfterCommit(ctx)
      handlers.get(j.kind).foreach(_.forget(jobId))
    }
  }

  private def runAfterCommit(ctx: StepContext): Unit =
    ctx.afterCommitActions.foreach { f =>
      try f()
      catch { case NonFatal(e) => logger.warn("Job: an after-commit action failed", e) }
    }
}

object JobScheduler {

  /** A job's fields of the `job_done`, `job_failed`, `job_crashed` and `job_check_failed` lines (INFO / WARN / ERROR /
    * ERROR on `services.jobs`, operations §1): key-value, `-` for a job of no contest. A step's failed check
    * ([[StepCheckFailed]]) is `job_check_failed` only: neither `job_failed` nor `job_crashed`.
    */
  def jobFields(job: Job): String =
    s"job=${job.id} kind=${job.kind} contestId=${job.contestId.getOrElse("-")}"

  /** Why a job can't be retried: a message key and its arguments. */
  final case class RetryRefused(messageKey: String, args: String*)

  /** Thrown by a step whose own check failed after its writes (a `round_conflicts` window's): the step's transaction rolls
    * back, writes and state together, and the job fails with `error` and the reference of the logged line, which carries
    * `detail` (ids and counts only, never a name or a request's text).
    */
  final case class StepCheckFailed(error: JobError, detail: String) extends RuntimeException(error.key)

  /** Thrown by a handler's [[JobHandler.onRetry]] to refuse the Retry (rolled back; the job stays
    * failed): [[retry]] answers it as a [[RetryRefused]] with its message key and arguments.
    */
  final case class RetryRefusal(messageKey: String, args: Seq[String] = Nil) extends RuntimeException(messageKey)

  /** Why a job can't be cancelled: a message key and its arguments. */
  final case class CancelRefused(messageKey: String, args: String*)

  /** Thrown by a handler's [[JobHandler.onCancelled]] to refuse the Cancel (rolled back; the job
    * stays as it was): [[cancelOrRefuse]] answers it as a [[CancelRefused]].
    */
  final case class CancelRefusal(messageKey: String, args: Seq[String] = Nil) extends RuntimeException(messageKey)

  /** An implicit resume of a job given up after `jobs.maxAttempts`: its reference the argument. */
  val AttemptsRefusedKey = "job.retry.attempts"

  sealed trait Mode
  object Mode {
    case object Background extends Mode
    case object Inline extends Mode
  }

  final case class Settings(
      mode: Mode = Mode.Background,
      workers: Int = 3,
      fetchWorkers: Int = 2,
      kindLimits: Map[String, Int] = Map.empty,
      defaultKindLimit: Int = 1,
      pollInterval: FiniteDuration = 2.seconds,
      heartbeatInterval: FiniteDuration = 10.seconds,
      lease: FiniteDuration = 60.seconds,
      transientRetries: Int = 3,
      maxAttempts: Int = 5,
      statusPollInterval: FiniteDuration = Settings.DefaultStatusPoll
  )

  object Settings {

    /** How often a page polls a job it shows, by default (`jobs.statusPollInterval`). */
    val DefaultStatusPoll: FiniteDuration = 3.seconds

    /** The shortest `jobs.statusPollInterval` the app starts with: a page's polls are requests of every viewer. */
    val MinStatusPoll: FiniteDuration = 250.millis

    /** The longest `jobs.statusPollInterval` the app starts with: a page's `setTimeout` runs a delay of 2^31 ms or more
      * at once, and a job page that asks less than once a minute looks stuck. The scripts keep their own 3 s for a
      * `pollMs` outside these bounds (job-status.js's `nextPollDelay`).
      */
    val MaxStatusPoll: FiniteDuration = 60.seconds

    /** `jobs.*` in application.conf. */
    def from(config: Configuration): Settings = {
      val c = config.getOptional[Configuration]("jobs").getOrElse(Configuration.empty)
      def dur(key: String, default: FiniteDuration) = c.getOptional[FiniteDuration](key).getOrElse(default)
      val d = Settings()
      Settings(
        mode = c.getOptional[String]("mode") match {
          case Some("inline") => Mode.Inline
          case _              => Mode.Background
        },
        workers = c.getOptional[Int]("workers").getOrElse(d.workers),
        fetchWorkers = c.getOptional[Int]("fetchWorkers").getOrElse(d.fetchWorkers),
        kindLimits = c
          .getOptional[Configuration]("concurrency")
          .map(cc => cc.subKeys.map(k => k -> cc.get[Int](k)).toMap)
          .getOrElse(Map.empty),
        defaultKindLimit = c.getOptional[Int]("defaultConcurrency").getOrElse(d.defaultKindLimit),
        pollInterval = dur("pollInterval", d.pollInterval),
        heartbeatInterval = dur("heartbeatInterval", d.heartbeatInterval),
        lease = dur("lease", d.lease),
        maxAttempts = c.getOptional[Int]("maxAttempts").getOrElse(d.maxAttempts),
        statusPollInterval = {
          val poll = dur("statusPollInterval", d.statusPollInterval)
          require(poll >= MinStatusPoll && poll <= MaxStatusPoll,
            s"jobs.statusPollInterval must be from ${MinStatusPoll.toMillis} ms to ${MaxStatusPoll.toMillis} ms, " +
              s"not ${poll.toMillis} ms")
          poll
        }
      )
    }
  }

  def progressOf(j: Job): Progress = Progress(j.progressDone, j.progressTotal, j.progressUnit)

  /** A database error worth retrying the step for: a deadlock or a lock wait timeout. */
  def isTransient(e: Throwable): Boolean = DbErrors.isTransient(e, lockWaitTimeout = true)

  private def threadFactory(prefix: String): ThreadFactory = {
    val n = new AtomicInteger()
    (r: Runnable) => {
      val t = new Thread(r, s"$prefix-${n.incrementAndGet()}")
      t.setDaemon(true)
      t
    }
  }
}
