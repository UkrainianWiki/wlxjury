package services.jobs

import org.specs2.specification.AfterEach
import play.api.Configuration
import play.api.libs.json.{JsObject, JsValue, Json}
import scalikejdbc._
import testkit.CleanTablesEachExample
import testkit.{DbSpec, SerialGroup}

import java.sql.{SQLException, SQLTransactionRollbackException}
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ConcurrentHashMap, CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import scala.collection.mutable
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

/** The generic job machinery, with a test handler: dedupe, lease and restart recovery,
  * per-kind limits, turns between contests, cancel, failure and retry.
  */
class JobSchedulerSpec extends DbSpec with AfterEach with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "runs its work on threads of its own and starts or polls a job scheduler, which reads every job"

  override protected def cleanTablesReason: String =
    "the scheduler polls the whole job table, and the examples' jobs have fixed contest ids (no contest rows) and dedupe keys"

  private val schedulers = mutable.Buffer.empty[JobScheduler]
  override protected def after: Any = { schedulers.foreach(_.stop()); schedulers.clear() }

  /** Counts to `params.steps`, one per step, sleeping `params.sleepMs` in each; records
    * the steps running at once per kind, the order steps ran in, and its hooks' calls.
    */
  private class CountingHandler(val kind: String) extends JobHandler {
    val running = new AtomicInteger()
    val maxRunning = new AtomicInteger()
    val stepsRun: CopyOnWriteArrayList[Long] = new CopyOnWriteArrayList[Long]()
    val failed = new CopyOnWriteArrayList[Long]()
    val cancelled = new CopyOnWriteArrayList[Long]()
    val retried = new CopyOnWriteArrayList[Long]()
    val failAt = new ConcurrentHashMap[Long, Int]()

    def step(job: Job, ctx: StepContext): StepResult = {
      val now = running.incrementAndGet()
      maxRunning.accumulateAndGet(now, math.max)
      try {
        stepsRun.add(job.id)
        Thread.sleep((job.params \ "sleepMs").asOpt[Long].getOrElse(0L))
        val done = (job.state \ "done").asOpt[Int].getOrElse(0) + 1
        if (failAt.get(job.id) == done) {
          failAt.remove(job.id)
          throw new RuntimeException(s"simulated failure at step $done")
        }
        val steps = (job.params \ "steps").as[Int]
        val state = Json.obj("done" -> done)
        val progress = Progress(Some(done.toLong), Some(steps.toLong), Some("steps"))
        if (done >= steps) StepResult.Done(state, progress) else StepResult.Continue(state, progress)
      } finally running.decrementAndGet()
    }

    override def onFailed(job: Job, ctx: StepContext): JsObject = { failed.add(job.id); job.state }
    override def onCancelled(job: Job, ctx: StepContext): JsObject = { cancelled.add(job.id); job.state }
    override def onRetry(job: Job, ctx: StepContext): JsObject = { retried.add(job.id); job.state }
  }

  /** Fetches page `state.page` before each step (waiting for `gate` first, as for a slow
    * API) and writes it; `params.steps` pages. Records its fetches and writes.
    */
  private class PagingHandler(val kind: String) extends FetchingJobHandler[Int] {
    val fetches = new CopyOnWriteArrayList[Int]()
    val writes = new CopyOnWriteArrayList[Int]()
    @volatile var gate = new CountDownLatch(0)
    val failAtPage = new ConcurrentHashMap[Long, Int]()

    private def page(job: Job) = (job.state \ "page").asOpt[Int].getOrElse(0)

    def cursorOf(job: Job): JsValue = Json.toJson(page(job))

    def fetch(job: Job): Int = {
      gate.await(10, TimeUnit.SECONDS)
      val p = page(job)
      if (failAtPage.containsKey(job.id) && failAtPage.get(job.id) == p)
        throw new RuntimeException(s"API down at page $p")
      fetches.add(p)
      p
    }

    def write(job: Job, fetched: Int, ctx: StepContext): StepResult = {
      writes.add(fetched)
      val pages = (job.params \ "steps").as[Int]
      val state = Json.obj("page" -> (fetched + 1))
      val progress = Progress(Some(fetched + 1L), Some(pages.toLong), Some("pages"))
      if (fetched + 1 >= pages) StepResult.Done(state, progress) else StepResult.Continue(state, progress)
    }
  }

  /** A step that crashes and a cleanup that fails too, while `crash`: the scheduler can't
    * record the failure, so the job stays running and its lease expires.
    */
  private class CrashingHandler(kind: String) extends CountingHandler(kind) {
    @volatile var crash = true
    val cleanups = new AtomicInteger()
    override def step(job: Job, ctx: StepContext): StepResult =
      if (crash) { stepsRun.add(job.id); throw new RuntimeException("simulated crash") }
      else super.step(job, ctx)
    override def onFailed(job: Job, ctx: StepContext): JsObject = {
      cleanups.incrementAndGet()
      if (crash) throw new RuntimeException("simulated cleanup failure") else super.onFailed(job, ctx)
    }
  }

  private def background(handlers: Seq[JobHandler], workers: Int = 3, limits: Map[String, Int] = Map.empty,
      lease: FiniteDuration = 60.seconds, maxAttempts: Int = 5): JobScheduler = {
    val s = new JobScheduler(handlers,
      JobScheduler.Settings(
        workers = workers, kindLimits = limits, defaultKindLimit = 3,
        pollInterval = 50.millis, heartbeatInterval = 200.millis, lease = lease, maxAttempts = maxAttempts))
    schedulers += s
    s
  }

  private def newJob(kind: String, steps: Int, sleepMs: Long = 0, contest: Long = 1, subject: Option[Long] = None) =
    NewJob(kind, contestId = Some(contest), subjectType = subject.map(_ => "thing"), subjectId = subject,
      dedupeKey = subject.map(id => s"$kind:thing:$id"), params = Json.obj("steps" -> steps, "sleepMs" -> sleepMs))

  private def enqueue(s: JobScheduler, job: NewJob): Job =
    DB.localTx(implicit session => s.enqueue(job)).fold(identity, identity)

  private def status(id: Long) = JobJdbc.findById(id).get.status

  "the active dedupe key" should {

    "admit one active job per subject; the second request gets the active one" in {
      val h = new CountingHandler("count")
      val s = background(Seq(h)) // not started: the jobs stay queued
      val first = DB.localTx(implicit session => s.enqueue(newJob("count", 1, subject = Some(42))))
      val second = DB.localTx(implicit session => s.enqueue(newJob("count", 1, subject = Some(42))))
      first must beRight
      second must beLeft(first.toOption.get)
      DB.localTx(implicit session => s.enqueue(newJob("count", 1, subject = Some(43)))) must beRight
    }

    "admit a new job once the subject's job has finished or failed" in {
      val h = new CountingHandler("count")
      val s = background(Seq(h))
      val first = enqueue(s, newJob("count", 1, subject = Some(42)))
      sql"UPDATE job SET status = 'done' WHERE id = ${first.id}".update()(AutoSession)
      val second = DB.localTx(implicit session => s.enqueue(newJob("count", 1, subject = Some(42))))
      second must beRight
      sql"UPDATE job SET status = 'failed' WHERE id = ${second.toOption.get.id}".update()(AutoSession)
      DB.localTx(implicit session => s.enqueue(newJob("count", 1, subject = Some(42)))) must beRight
    }

    "refuse a retry while another job of the subject is active" in {
      val h = new CountingHandler("count")
      val s = background(Seq(h))
      val failed = enqueue(s, newJob("count", 1, subject = Some(7)))
      sql"UPDATE job SET status = 'failed' WHERE id = ${failed.id}".update()(AutoSession)
      enqueue(s, newJob("count", 1, subject = Some(7)))
      s.retry(failed.id) must beLeft
      status(failed.id) === JobStatus.Failed // its onRetry's writes rolled back with the requeue
    }

    "give the second request the active job committed after its transaction first read" in {
      val h = new CountingHandler("count")
      val s = background(Seq(h))
      val (first, second) = DB.localTx { implicit session =>
        sql"SELECT COUNT(*) FROM job".map(_.long(1)).single() // the transaction's snapshot: no job yet
        val first = enqueue(s, newJob("count", 1, subject = Some(42))) // another request, committed
        (first, s.enqueue(newJob("count", 1, subject = Some(42))))
      }
      second must beLeft(first)
    }
  }

  "a background scheduler" should {

    "run queued jobs to their end, recording state and progress" in {
      val h = new CountingHandler("count")
      val s = background(Seq(h))
      s.start()
      val job = enqueue(s, newJob("count", 5))
      s.started(job.id)
      val done = s.await(job.id, 10.seconds)
      done.status === JobStatus.Done
      (done.state \ "done").as[Int] === 5
      done.progressDone === Some(5L)
      done.progressTotal === Some(5L)
      done.finishedAt must beSome
      done.owner must beNone
    }

    "keep each kind under its concurrency limit, and all steps under the workers" in {
      val a = new CountingHandler("kind_a")
      val b = new CountingHandler("kind_b")
      val s = background(Seq(a, b), workers = 3, limits = Map("kind_a" -> 1, "kind_b" -> 2))
      s.start()
      val jobs = (1 to 3).map(i => enqueue(s, newJob("kind_a", 4, sleepMs = 30, contest = i))) ++
        (1 to 3).map(i => enqueue(s, newJob("kind_b", 4, sleepMs = 30, contest = i)))
      s.wake()
      jobs.map(j => s.await(j.id, 20.seconds).status).toSet === Set(JobStatus.Done)
      a.maxRunning.get === 1
      b.maxRunning.get === 2
    }

    "claim a priority kind's steps before the others' turns (a rebalance holding its round paused)" in {
      val order = new CopyOnWriteArrayList[String]()
      class Recording(k: String, urgent: Boolean) extends CountingHandler(k) {
        override def priority: Boolean = urgent
        override def step(job: Job, ctx: StepContext): StepResult = { order.add(kind); super.step(job, ctx) }
      }
      val slow = new Recording("slow", urgent = false)
      val urgent = new Recording("urgent", urgent = true)
      val s = background(Seq(slow, urgent), workers = 1)
      s.start()
      val big = enqueue(s, newJob("slow", 30, sleepMs = 20))
      s.started(big.id)
      val deadline = System.currentTimeMillis() + 10000
      while (slow.stepsRun.size < 3 && System.currentTimeMillis() < deadline) Thread.sleep(10)
      val small = enqueue(s, newJob("urgent", 4))
      s.started(small.id)
      s.await(small.id, 30.seconds)
      s.await(big.id, 30.seconds)
      val seq = order.asScala.toSeq
      val (first, last) = (seq.indexOf("urgent"), seq.lastIndexOf("urgent"))
      // its 4 steps one after another, the big job's turns resumed after them
      (seq.count(_ == "urgent") === 4) and (seq.slice(first, last + 1).forall(_ == "urgent") must beTrue) and
        (last must be_<(seq.size - 1)) and (status(small.id) === JobStatus.Done) and (status(big.id) === JobStatus.Done)
    }

    "give a small job of another contest turns while a big one runs" in {
      val h = new CountingHandler("count")
      val s = background(Seq(h), workers = 1)
      s.start()
      val big = enqueue(s, newJob("count", 40, sleepMs = 20, contest = 1))
      s.wake()
      eventually(500, 20.millis)(h.stepsRun.contains(big.id) must beTrue) // it runs
      val small = enqueue(s, newJob("count", 3, sleepMs = 20, contest = 2))
      s.wake()
      s.await(small.id, 10.seconds).status === JobStatus.Done
      status(big.id) === JobStatus.Running // still going: the small one didn't wait for it
      s.await(big.id, 20.seconds).status === JobStatus.Done
    }

    "cancel a running job between steps: no further steps, its handler's cleanup runs" in {
      val h = new CountingHandler("count")
      val sch = background(Seq(h), workers = 1)
      sch.start()
      val job = enqueue(sch, newJob("count", 1000, sleepMs = 10))
      sch.wake()
      eventually(500, 20.millis)(h.stepsRun.asScala.count(_ == job.id) must beGreaterThanOrEqualTo(3)) // it runs
      val cancelled = sch.cancel(job.id).get
      cancelled.status === JobStatus.Cancelled
      h.cancelled.asScala.toSeq === Seq(job.id)
      val stepsAtCancel = (cancelled.state \ "done").as[Int]
      // let go once its next step finds it cancelled; then a poll, which doesn't claim it again
      eventually(500, 20.millis)(sch.heldJobs must not(contain(job.id)))
      sch.poll()
      // a re-claim would hold it until its step ran: once let go, the count holds every step
      eventually(500, 20.millis)(sch.heldJobs must not(contain(job.id)))
      h.stepsRun.asScala.count(_ == job.id) must beLessThanOrEqualTo(stepsAtCancel + 1)
      (JobJdbc.findById(job.id).get.state \ "done").as[Int] === stepsAtCancel
      sch.heldJobs must not(contain(job.id))
    }

    "fail a job whose step throws, keep its committed state, and resume it on retry" in {
      val h = new CountingHandler("count")
      val s = background(Seq(h))
      s.start()
      val job = enqueue(s, newJob("count", 6))
      h.failAt.put(job.id, 4)
      s.started(job.id)
      val failed = s.await(job.id, 10.seconds)
      failed.status === JobStatus.Failed
      (failed.failure.map(_.key) must beSome(_root_.services.jobs.JobError.CrashedKey)) and
        (failed.failure.flatMap(_.reference) must beSome) and (failed.error must not(beSome(contain("simulated failure"))))
      (failed.state \ "done").as[Int] === 3 // the failed step rolled back
      h.failed.asScala.toSeq === Seq(job.id)

      s.retry(job.id) must beRight
      h.retried.asScala.toSeq === Seq(job.id)
      val done = s.await(job.id, 10.seconds)
      done.status === JobStatus.Done
      (done.state \ "done").as[Int] === 6
      done.error must beNone
    }

    "fail a job whose step's own check fails (StepCheckFailed): its writes and state rolled back, onFailed once with the key and a reference, no after-commit action, no transient retry, its claim given back [final review Y2]" in {
      val steps = new AtomicInteger()
      val afterCommits = new AtomicInteger()
      val failedWith = new CopyOnWriteArrayList[Option[JobError]]()
      val h = new JobHandler {
        val kind = "checking"
        def step(job: Job, ctx: StepContext): StepResult = {
          steps.incrementAndGet()
          val done = (job.state \ "done").asOpt[Int].getOrElse(0) + 1
          if (done == 2) {
            // a write, an after-commit action, then the check fails
            sql"UPDATE job SET progress_unit = 'written' WHERE id = ${job.id}".update()(ctx.session)
            ctx.afterCommit(afterCommits.incrementAndGet(): Unit)
            throw JobScheduler.StepCheckFailed(JobError("job.error.check", Seq("1")), "found=1 expected=2")
          }
          StepResult.Continue(Json.obj("done" -> done), Progress(Some(done.toLong), Some(3L), Some("steps")))
        }
        override def onFailed(job: Job, ctx: StepContext): JsObject = { failedWith.add(job.failure); job.state }
      }
      val sch = new JobScheduler(Seq(h), JobScheduler.Settings(mode = JobScheduler.Mode.Inline))
      val queued = DB.localTx(implicit s => sch.enqueue(newJob("checking", 3))).toOption.get
      sch.started(queued.id)
      val job = JobJdbc.findById(queued.id).get
      (job.status === JobStatus.Failed) and (job.failure.map(_.key) must beSome("job.error.check")) and
        (job.failure.map(_.args) must beSome(Seq("1"))) and (job.failure.flatMap(_.reference) must beSome) and
        ((job.state \ "done").as[Int] === 1) and (job.progressDone === Some(1L)) and
        (job.progressUnit === Some("steps")) and
        (steps.get === 2) and (afterCommits.get === 0) and
        (failedWith.asScala.toSeq.map(_.map(e => (e.key, e.reference.isDefined))) === Seq(
          Some(("job.error.check", true)))) and
        (job.owner must beNone) and (job.attempts === math.max(queued.attempts - 1, 0))
    }

    "take over a running job whose lease expired (its instance died), but not a live one" in {
      val h = new CountingHandler("count")
      val dead = enqueue(background(Seq(h)), newJob("count", 3))
      val live = enqueue(background(Seq(h)), newJob("count", 3))
      sql"""UPDATE job SET status = 'running', owner = 'dead-instance', state = '{"done": 1}',
              heartbeat_at = NOW(3) - INTERVAL 120 SECOND WHERE id = ${dead.id}""".update()(AutoSession)
      sql"""UPDATE job SET status = 'running', owner = 'live-instance', heartbeat_at = NOW(3)
              WHERE id = ${live.id}""".update()(AutoSession)

      val sch = background(Seq(h), lease = 60.seconds)
      sch.start()
      val recovered = sch.await(dead.id, 10.seconds)
      recovered.status === JobStatus.Done
      (recovered.state \ "done").as[Int] === 3 // resumed from its committed state
      h.stepsRun.asScala.count(_ == dead.id) === 2
      JobJdbc.findById(live.id).get.owner === Some("live-instance")
      status(live.id) === JobStatus.Running
    }

    "not renew the lease of its job that it dropped, and take it over when the lease expires" in {
      val h = new CountingHandler("count")
      val s = background(Seq(h), lease = 1.second)
      // its own, but not held: as after a step crashed on a database error it couldn't record
      val dropped = enqueue(s, newJob("count", 2))
      sql"""UPDATE job SET status = 'running', owner = ${s.instanceId}, heartbeat_at = NOW(3)
              WHERE id = ${dropped.id}""".update()(AutoSession)
      s.start()
      s.await(dropped.id, 10.seconds).status === JobStatus.Done
    }

    "fail a job whose runs keep crashing without recording it after jobs.maxAttempts claims; a Retry starts again" in {
      val h = new CrashingHandler("count")
      val s = background(Seq(h), lease = 1.second, maxAttempts = 3)
      val job = enqueue(s, newJob("count", 2))
      s.start()
      s.wake()
      val failed = s.await(job.id, 30.seconds)
      failed.status === JobStatus.Failed
      failed.attempts === 3
      failed.failure.map(_.key) must beSome(JobError.AttemptsKey)
      failed.failure.map(_.args) must beSome(Seq("3"))
      failed.failure.flatMap(_.reference) must beSome
      failed.owner must beNone
      h.stepsRun.asScala.count(_ == job.id) === 3 // one run per claim, none after the cap
      h.cleanups.get === 4 // each crash's, and the give-up's (which then fails the job without it)
      // its lease long expired (as more than a lease later), a poll: not claimed again
      sql"UPDATE job SET heartbeat_at = NOW(3) - INTERVAL 120 SECOND WHERE id = ${job.id}".update()(AutoSession)
      s.poll()
      // a re-claim would hold it until its step ran: once let go, the count holds every step
      eventually(500, 20.millis)(s.heldJobs must not(contain(job.id)))
      h.stepsRun.asScala.count(_ == job.id) === 3
      status(job.id) === JobStatus.Failed

      h.crash = false
      s.retry(job.id) must beRight
      val done = s.await(job.id, 10.seconds)
      done.status === JobStatus.Done
      done.attempts === 1 // the Retry's claim: the count started again
    }

    "give up an exhausted job with its handler's cleanup when that works" in {
      val h = new CountingHandler("count")
      val s = background(Seq(h), lease = 1.second, maxAttempts = 2)
      val job = enqueue(s, newJob("count", 2))
      // two claims whose runs ended the JVM: running, its lease expired
      sql"""UPDATE job SET status = 'running', owner = 'dead-instance', attempts = 2,
              heartbeat_at = NOW(3) - INTERVAL 120 SECOND WHERE id = ${job.id}""".update()(AutoSession)
      s.start()
      val failed = s.await(job.id, 10.seconds)
      failed.status === JobStatus.Failed
      failed.failure.map(_.key) must beSome(JobError.AttemptsKey)
      h.failed.asScala.toSeq === Seq(job.id)
      h.stepsRun.asScala.count(_ == job.id) === 0
    }

    "read jobs.maxAttempts, 5 by default" in {
      JobScheduler.Settings.from(Configuration()).maxAttempts === 5
      JobScheduler.Settings.from(Configuration("jobs.maxAttempts" -> 2)).maxAttempts === 2
    }

    "hand its running jobs back to the queue when stopped, for the next instance to resume" in {
      val h = new CountingHandler("count")
      val first = background(Seq(h), workers = 1)
      first.start()
      val job = enqueue(first, newJob("count", 1000, sleepMs = 10))
      first.wake()
      eventually(500, 20.millis)((JobJdbc.findById(job.id).get.state \ "done").asOpt[Int] must beSome(be_>(0)))
      first.stop()
      val stopped = JobJdbc.findById(job.id).get
      stopped.status === JobStatus.Queued
      stopped.owner must beNone
      stopped.attempts === 0 // the handed-back claim doesn't count toward jobs.maxAttempts
      val doneBefore = (stopped.state \ "done").as[Int]
      doneBefore must beGreaterThan(0)

      val next = background(Seq(h), workers = 1)
      next.start()
      eventually(10, 100.millis)((JobJdbc.findById(job.id).get.state \ "done").as[Int] must beGreaterThan(doneBefore))
      JobJdbc.findById(job.id).get.owner === Some(next.instanceId)
      JobJdbc.findById(job.id).get.attempts === 1
    }

    "not fail a job on its first crash after it lived through graceful restarts" in {
      val h = new CountingHandler("count")
      val job = enqueue(background(Seq(h)), newJob("count", 2))
      // claimed and handed back on 5 deploys, then its instance crashed holding it
      (1 to 5).foreach { i =>
        sql"UPDATE job SET status = 'running', owner = ${s"deploy-$i"}, attempts = attempts + 1 WHERE id = ${job.id}"
          .update()(AutoSession)
        JobJdbc.requeueOwned(s"deploy-$i", Seq(job.id))(AutoSession)
      }
      JobJdbc.findById(job.id).get.attempts === 0
      sql"""UPDATE job SET status = 'running', owner = 'crashed', attempts = attempts + 1,
              heartbeat_at = NOW(3) - INTERVAL 120 SECOND WHERE id = ${job.id}""".update()(AutoSession)
      val sch = background(Seq(h), maxAttempts = 2)
      sch.start()
      val done = sch.await(job.id, 10.seconds)
      done.status === JobStatus.Done // taken over, not given up
      done.attempts === 2
    }

    "not give up a job after ordinary failures resumed implicitly, then one lease lapse" in {
      val h = new CountingHandler("count")
      val sch = background(Seq(h), maxAttempts = 2)
      val job = enqueue(sch, newJob("count", 40, sleepMs = 50))
      h.failAt.put(job.id, 2)
      sch.start()
      sch.wake()
      sch.await(job.id, 10.seconds).status === JobStatus.Failed
      JobJdbc.findById(job.id).get.attempts === 0 // the recorded failure gave its claim back
      // two more ordinary failures, each resumed as the round form or "Distribute new files" do
      Seq(4, 6).foreach { at =>
        h.failAt.put(job.id, at)
        sch.retry(job.id, explicit = false) must beRight
        sch.await(job.id, 10.seconds).status === JobStatus.Failed
        JobJdbc.findById(job.id).get.attempts === 0
      }
      sch.retry(job.id, explicit = false) must beRight
      // then its instance stops renewing the lease mid-run: a claim that ended without an outcome
      eventually(50, 100.millis)((JobJdbc.findById(job.id).get.state \ "done").as[Int] must beGreaterThan(6))
      sch.stop()
      status(job.id) === JobStatus.Queued
      sql"""UPDATE job SET status = 'running', owner = 'lapsed', attempts = attempts + 1,
              heartbeat_at = NOW(3) - INTERVAL 120 SECOND WHERE id = ${job.id}""".update()(AutoSession)
      JobJdbc.findById(job.id).get.attempts === 1
      val next = background(Seq(h), maxAttempts = 2)
      next.start()
      val done = next.await(job.id, 10.seconds)
      done.status === JobStatus.Done // taken over (attempts 1 < 2), not given up
    }

    "hand back on stop only the jobs it still holds: a dropped one's unrecorded crash counts" in {
      val h = new CountingHandler("count")
      val sch = background(Seq(h), workers = 1)
      sch.start()
      val held = enqueue(sch, newJob("count", 1000, sleepMs = 10))
      sch.wake()
      eventually(50, 100.millis)(sch.heldJobs must contain(held.id))
      // its own, but not held: as after a step crashed and fail() couldn't record it
      // inserted running for it (claimed, attempts 1), so its poll never holds it
      val dropped = DB.localTx(implicit s => JobJdbc.insert(newJob("count", 2), Some(sch.instanceId)))
      sch.stop()
      val handedBack = JobJdbc.findById(held.id).get
      handedBack.status === JobStatus.Queued
      handedBack.attempts === 0
      val left = JobJdbc.findById(dropped).get
      left.status === JobStatus.Running // to its lease: not forgiven
      left.owner === Some(sch.instanceId)
      left.attempts === 1
    }

    "give up the other exhausted jobs and claim the rest when one can't be given up" in {
      val h = new CountingHandler("count")
      val s = background(Seq(h), lease = 1.second, maxAttempts = 2)
      val broken = enqueue(s, newJob("count", 2))
      val exhausted = enqueue(s, newJob("count", 2))
      val queued = enqueue(s, newJob("count", 2))
      // both ran out of attempts; the first's row can't be read (its params aren't an object)
      sql"""UPDATE job SET status = 'running', owner = 'dead-instance', attempts = 2,
              heartbeat_at = NOW(3) - INTERVAL 120 SECOND WHERE id IN (${broken.id}, ${exhausted.id})"""
        .update()(AutoSession)
      sql"UPDATE job SET params = '[]' WHERE id = ${broken.id}".update()(AutoSession)
      s.start()
      s.await(queued.id, 10.seconds).status === JobStatus.Done
      s.await(exhausted.id, 10.seconds).status === JobStatus.Failed
      // the local `s` (the scheduler) hides the spec's session
      DB.readOnly(implicit s => sql"SELECT status FROM job WHERE id = ${broken.id}".map(_.string(1)).single()) ===
        Some(JobStatus.Running)
    }

    "not touch the jobs of kinds it has no handler for" in {
      val h = new CountingHandler("count")
      val other = enqueue(background(Seq(new CountingHandler("other"))), newJob("other", 1))
      val s = background(Seq(h))
      s.start()
      s.poll() // a claim, as every pollInterval
      (status(other.id) === JobStatus.Queued) and (s.heldJobs must beEmpty)
    }
  }

  "the fetch lane" should {

    "fetch off the workers: a waiting fetch doesn't hold up another kind's steps" in {
      val paging = new PagingHandler("paging")
      paging.gate = new CountDownLatch(1)
      val count = new CountingHandler("count")
      val s = background(Seq(paging, count), workers = 1)
      s.start()
      val p = enqueue(s, newJob("paging", 3))
      val c = enqueue(s, newJob("count", 5, contest = 2))
      s.wake()
      s.await(c.id, 10.seconds).status === JobStatus.Done
      status(p.id) === JobStatus.Running
      paging.writes.isEmpty must beTrue

      paging.gate.countDown()
      s.await(p.id, 10.seconds).status === JobStatus.Done
      paging.fetches.asScala.toSeq === Seq(0, 1, 2)
      paging.writes.asScala.toSeq === Seq(0, 1, 2)
    }

    "fail a job whose fetch fails, and resume it from that page on retry" in {
      val paging = new PagingHandler("paging")
      val s = background(Seq(paging))
      s.start()
      val p = enqueue(s, newJob("paging", 4))
      paging.failAtPage.put(p.id, 2)
      s.started(p.id)
      val failed = s.await(p.id, 10.seconds)
      failed.status === JobStatus.Failed
      (failed.failure.map(_.key) must beSome(_root_.services.jobs.JobError.CrashedKey)) and
        (failed.failure.flatMap(_.reference) must beSome) and (failed.error must not(beSome(contain("API down"))))
      (failed.state \ "page").as[Int] === 2

      paging.failAtPage.remove(p.id)
      s.retry(p.id) must beRight
      s.await(p.id, 10.seconds).status === JobStatus.Done
      paging.writes.asScala.toSeq === Seq(0, 1, 2, 3)
    }

    "write nothing when the job's cursor moved since its fetch" in {
      val paging = new PagingHandler("paging")
      val job = enqueue(background(Seq(paging)), newJob("paging", 3))
      val step = paging.fetchStep(job) // page 0
      val moved = job.copy(state = Json.obj("page" -> 1))
      DB.localTx(s => step(moved, new StepContext(s))) must beLike {
        case StepResult.Continue(state, _) => state === moved.state
      }
      paging.writes.isEmpty must beTrue
    }

    "fetch and write in the starting call when inline" in {
      val paging = new PagingHandler("paging")
      val s = new JobScheduler(Seq(paging), JobScheduler.Settings(mode = JobScheduler.Mode.Inline))
      val job = DB.localTx(implicit session => s.enqueue(newJob("paging", 3))).toOption.get
      s.started(job.id)
      status(job.id) === JobStatus.Done
      paging.writes.asScala.toSeq === Seq(0, 1, 2)
    }
  }

  "a job run by its id (JobById, the tests' runner)" should {
    "be refused on a started scheduler: its poll would take the job over once the lease ran out" in {
      val s = background(Seq(new CountingHandler("count")))
      s.start()
      JobById.claim(s, Long.MaxValue) must throwA[IllegalArgumentException]
    }
  }

  "an inline scheduler" should {
    "claim a job when it is created and run it to its end in the starting call" in {
      val h = new CountingHandler("count")
      val s = new JobScheduler(Seq(h), JobScheduler.Settings(mode = JobScheduler.Mode.Inline))
      val job = DB.localTx(implicit session => s.enqueue(newJob("count", 4))).toOption.get
      job.status === JobStatus.Running
      job.owner === Some(s.instanceId)
      s.started(job.id)
      status(job.id) === JobStatus.Done
    }
  }

  "isTransient" should {
    "recognize deadlocks and lock wait timeouts, also as causes" in {
      JobScheduler.isTransient(new SQLTransactionRollbackException("x")) must beTrue
      JobScheduler.isTransient(
        new RuntimeException(new SQLException("Lock wait timeout exceeded"))) must beTrue
      JobScheduler.isTransient(new RuntimeException("Duplicate entry")) must beFalse
    }
  }
}
