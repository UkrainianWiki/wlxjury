package services
package distribution

import db.scalikejdbc._
import org.specs2.execute.{AsResult, Result}
import org.specs2.specification.AfterEach
import play.api.libs.json.{JsObject, Json}
import scalikejdbc._
import services.jobs._
import testkit.CleanTablesEachExample
import testkit.DbSpec
import testkit.TestData._
import testkit.{AnotherRequest, SerialGroup}
import ua.org.wikimedia.wlx.jury.ContestJury

import scala.collection.concurrent.TrieMap
import scala.collection.mutable
import scala.concurrent.duration._
import scala.util.Try

/** The hold of a round by a job of its own of the pausing kinds ([[RoundRebalanceHandler.PausingKinds]]: a juror's add
  * or reassign, a change of the jurors per file, an apply of a change of its files, a disqualify or requalify of its
  * conflicts of interest; [[Round.heldCond]], finding F11 of the round-editing workflow review), checked once for
  * every pausing kind with a handler that does the least to hold its round ([[Holding]]): an open round paused for its
  * jurors and a stopped one closed to them while it runs, each back as it was at its end; a Start or Stop made
  * meanwhile saved for the job's end, also through a failure, a Cancel and a Retry; one made while the job is queued
  * applied at once; the round's key refusing a juror's Start or Stop and a round taking its files; and a takeover by
  * another instance after the job's own died. A job of another kind that freezes the round holds nothing. Each
  * handler's spec keeps one example that it holds its round (`RoundMembershipHandlerSpec`, `RoundRebalanceJobSpec`,
  * `RoundReassignJobSpec`, `RoundQuorumJobSpec`, `RoundConflictsHandlerSpec`); the Rounds page's view of the hold is
  * `controllers.jobs.RoundJobHoldSpec`'s. Jobs run inline, the takeover's on a background scheduler; truncation.
  */
class RoundHoldSpec extends DbSpec with AfterEach with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "runs another request on a thread of its own and starts or polls a job scheduler, which reads every job, and empties the tables before each example"

  override protected def cleanTablesReason: String =
    "the scheduler polls the whole job table: it would claim the jobs that other specs leave queued, and a running one whose heartbeat went stale"

  /** The rating a vote's page showed, which every vote names: a yes/no round's. */
  private val PageRates = Round.binaryRound.id

  private val schedulers = mutable.Buffer.empty[JobScheduler]
  override protected def after: Any = { schedulers.foreach(_.stop()); schedulers.clear() }

  /** Not a pausing kind: a job of it that freezes its round holds nothing. */
  private val OtherKind = "round_hold_spec_other"

  /** The least a job does to hold its round, as the pausing kinds' handlers do: its first step freezes the round under
    * its lock and lists it in its state's `frozen` (a step run again after a takeover finds it there and freezes
    * nothing), its last releases it; a failure and a Cancel release it, and so does a Retry, whose next step freezes it
    * again. (The source apply and the quorum change, Retried after their commit, freeze it in the Retry itself and
    * resume at their cursor: their specs check the round paused in the Retry's work.) Hooks: code run as a step
    * starts, before it locks anything, or after its commit, and a step that crashes once.
    */
  private final class Holding(val kind: String, steps: Int = 3) extends JobHandler {
    val before: TrieMap[Int, () => Unit] = TrieMap.empty
    val after: TrieMap[Int, () => Unit] = TrieMap.empty
    @volatile var crashAt: Option[Int] = None

    override def step(job: Job, ctx: StepContext): StepResult = {
      implicit val s: DBSession = ctx.session
      val n = (job.state \ "step").asOpt[Int].getOrElse(0) + 1
      before.remove(n).foreach(f => AnotherRequest(f()))
      val r = roundOf(job)
      Round.lock(Seq(r))
      val frozen = if (frozenOf(job).nonEmpty) frozenOf(job) else { Round.freeze(Seq(r)); Seq(r) }
      if (crashAt.contains(n)) { crashAt = None; throw new IllegalStateException(s"simulated crash in step $n") }
      after.remove(n).foreach(f => ctx.afterCommit(f()))
      if (n < steps) StepResult.Continue(Json.obj("step" -> n, "frozen" -> frozen), Progress())
      else {
        Round.release(frozen, close = false)
        StepResult.Done(Json.obj("step" -> n, "frozen" -> Seq.empty[Long]), Progress())
      }
    }

    override def onFailed(job: Job, ctx: StepContext): JsObject = release(job, ctx)
    override def onCancelled(job: Job, ctx: StepContext): JsObject = release(job, ctx)
    override def onRetry(job: Job, ctx: StepContext): JsObject = release(job, ctx)

    private def release(job: Job, ctx: StepContext): JsObject = {
      implicit val s: DBSession = ctx.session
      Round.lock(Seq(roundOf(job)))
      Round.release(frozenOf(job), close = false)
      job.state ++ Json.obj("frozen" -> Seq.empty[Long])
    }

    private def roundOf(job: Job): Long = (job.params \ "roundId").as[Long]
    private def frozenOf(job: Job): Seq[Long] = (job.state \ "frozen").asOpt[Seq[Long]].getOrElse(Nil)
  }

  /** A contest with an open round, its juror and its admin. */
  private final case class Fixture(contest: ContestJury, r: Long, juror: User, admin: User) {
    def round: Round = Round.findById(r).get

    /** The juror as a request has them: with their role in the contest. */
    def jurorInContest: User = User.findInContest(juror.getId, contest.getId).get
  }

  private def fixture(name: String, stopped: Boolean = false): Fixture = {
    val contest = createContest(name)
    val round = createRound(contest, 1, "R")
    val juror = createUser(s"Juror $name", "jury", contest.id)
    val admin = createUser(s"Admin $name", "admin", contest.id)
    addJurors(round, juror)
    if (stopped) require(Round.setActiveGuarded(round.getId, active = false))
    Fixture(contest, round.getId, juror, admin)
  }

  /** A job of `kind` holding `f`'s round's key, created and started (inline: run to its end, or as far as it gets). */
  private def run(scheduler: JobScheduler, kind: String, f: Fixture): Job = {
    val job = DB.localTx(implicit s =>
      scheduler.enqueue(NewJob(kind, Some(f.contest.getId), Some(RoundDistributionHandler.SubjectType), Some(f.r),
        Some(RoundDistributionHandler.dedupeKey(f.r)), params = Json.obj("roundId" -> f.r), createdBy = f.admin.id)))
      .toOption.get
    scheduler.started(job.id)
    JobJdbc.findById(job.id).get
  }

  private def `inline`(h: Holding): JobScheduler = TestRoundServices.inlineScheduler(h)

  /** The round's active flag, freeze count, saved flag and status. */
  private def roundState(r: Long): (Boolean, Int, Option[Boolean], Option[String]) =
    sql"SELECT active, freeze_count, active_before_freeze, status FROM round WHERE id = $r"
      .map(rs => (rs.boolean(1), rs.int(2), rs.booleanOpt(3), rs.stringOpt(4))).single().get

  private val Open = (true, 0, None, Some(Round.Status.Active))
  private val Stopped = (false, 0, None, Some(Round.Status.Paused))

  /** The round as its jurors meet it: held, paused for them (the paused page's rule), and a vote's gate. */
  private def jurorsView(f: Fixture): (Boolean, Boolean, Boolean, Round.VoteGate) =
    (Round.isHeldByJob(f.r), Round.isPaused(f.r), new GalleryService().pausedFor(f.jurorInContest, f.round),
      DB.localTx(implicit s => Round.voteGate(f.r, PageRates)))

  private val PausedView = (true, true, true, Round.VoteGate.Paused)
  private val HeldStoppedView = (true, false, false, Round.VoteGate.Closed)

  /** The juror's `round_user.active`. */
  private def jurorActive(f: Fixture): Option[Boolean] =
    sql"SELECT active FROM round_user WHERE round_id = ${f.r} AND user_id = ${f.juror.getId}".map(_.boolean(1)).single()

  /** The paths of the round's settings log entries. */
  private def paths(r: Long): Seq[Option[String]] =
    sql"""SELECT JSON_UNQUOTE(JSON_EXTRACT(detail, '$$.path')) FROM contest_change
          WHERE JSON_EXTRACT(detail, '$$.round') = $r ORDER BY id""".map(_.stringOpt(1)).list()

  /** The pausing kinds, named here rather than read from [[RoundRebalanceHandler.PausingKinds]]: a kind dropped from
    * it fails these examples.
    */
  private val PausingKinds = Seq(RoundRebalanceHandler.Kind, RoundMembershipHandler.Kind, RoundConflictsHandler.Kind)

  /** `check` for each pausing kind, each on a contest of its own. */
  private def eachKind[R: AsResult](check: String => R): Result =
    PausingKinds.map(kind => AsResult(check(kind))).reduce(_ and _)

  "a job of a pausing kind" should {

    "pause an open round for its jurors while it runs and close a stopped one to them, each back as it was at its end; " +
      "a job of another kind freezing it holds nothing" in {
        val pausing = eachKind { kind =>
          Seq(false, true).map { stopped =>
            val f = fixture(s"$kind $stopped", stopped)
            val h = new Holding(kind)
            val seen = mutable.Buffer.empty[(Boolean, Boolean, Boolean, Round.VoteGate)]
            h.after(2) = () => seen += jurorsView(f)
            val job = run(`inline`(h), kind, f)
            (job.status aka s"$kind stopped=$stopped" must_== JobStatus.Done) and
              (seen.toSeq aka s"$kind stopped=$stopped" must_== Seq(if (stopped) HeldStoppedView else PausedView)) and
              (roundState(f.r) aka s"$kind stopped=$stopped" must_== (if (stopped) Stopped else Open)) and
              (Round.isHeldByJob(f.r) must beFalse)
          }.reduce(_ and _)
        }
        val f = fixture("other")
        val h = new Holding(OtherKind)
        val seen = mutable.Buffer.empty[(Boolean, Boolean, Boolean, Round.VoteGate)]
        h.after(2) = () => seen += jurorsView(f)
        val job = run(`inline`(h), OtherKind, f)
        pausing and AsResult((job.status === JobStatus.Done) and
          (seen.toSeq === Seq((false, false, false, Round.VoteGate.Closed))) and (roundState(f.r) === Open))
      }

    "save a Start or a Stop made while it holds the round for the job's end, logged as during the job; the job goes " +
      "on, paused for its jurors only if started, and the round ends as last set" in {
        val pausing = eachKind { kind =>
          Seq(true, false).map { startedMeanwhile =>
            val what = s"$kind started=$startedMeanwhile"
            val f = fixture(what, stopped = startedMeanwhile)
            val h = new Holding(kind)
            val outcomes = mutable.Buffer.empty[Round.StartStop]
            val seen = mutable.Buffer.empty[(Boolean, Boolean, Boolean, Round.VoteGate)]
            h.after(1) = () => outcomes += Round.setActiveOutcome(f.r, active = startedMeanwhile, f.admin.id)
            h.after(2) = () => seen += jurorsView(f)
            val job = run(`inline`(h), kind, f)
            (job.status aka what must_== JobStatus.Done) and
              (outcomes.toSeq aka what must_== Seq(Round.StartStop.SavedForJob)) and
              (seen.toSeq aka what must_== Seq(if (startedMeanwhile) PausedView else HeldStoppedView)) and
              (roundState(f.r) aka what must_== (if (startedMeanwhile) Open else Stopped)) and
              (paths(f.r) aka what must contain(Some(if (startedMeanwhile) RoundChanges.Path.StartDuringJob
              else RoundChanges.Path.StopDuringJob)))
          }.reduce(_ and _)
        }
        // not held: the Stop is no request for the job's end, and its release applies it as a freeze's
        val f = fixture("other")
        val h = new Holding(OtherKind)
        val outcomes = mutable.Buffer.empty[Round.StartStop]
        h.after(1) = () => outcomes += Round.setActiveOutcome(f.r, active = false, f.admin.id)
        run(`inline`(h), OtherKind, f)
        pausing and AsResult((outcomes.toSeq === Seq(Round.StartStop.Done)) and (roundState(f.r) === Stopped) and
          (paths(f.r) must not(contain(Some(RoundChanges.Path.StopDuringJob)))))
      }

    "keep a Stop saved while it holds the round when the job then fails or is cancelled, the round ending stopped" in {
      eachKind { kind =>
        Seq("failed", "cancelled").map { end =>
          val what = s"$kind $end"
          val f = fixture(what)
          val h = new Holding(kind)
          val sch = `inline`(h)
          val outcomes = mutable.Buffer.empty[Round.StartStop]
          h.after(1) = () => {
            outcomes += Round.setActiveOutcome(f.r, active = false, f.admin.id)
            if (end == "cancelled") sch.cancel(JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(f.r)).get.id)
          }
          if (end == "failed") h.crashAt = Some(2)
          val job = run(sch, kind, f)
          (job.status aka what must_== (if (end == "failed") JobStatus.Failed else JobStatus.Cancelled)) and
            (outcomes.toSeq aka what must_== Seq(Round.StartStop.SavedForJob)) and
            (roundState(f.r) aka what must_== Stopped) and (Round.isHeldByJob(f.r) must beFalse)
        }.reduce(_ and _)
      }
    }

    "leave the round to its jurors while failed, as it was; a Retry holds it again and ends it as it was" in {
      eachKind { kind =>
        Seq(false, true).map { stopped =>
          val what = s"$kind stopped=$stopped"
          val f = fixture(what, stopped)
          val h = new Holding(kind)
          val s = `inline`(h)
          h.crashAt = Some(2)
          val failed = run(s, kind, f)
          val whileFailed = (roundState(f.r), jurorsView(f))
          val seen = mutable.Buffer.empty[(Boolean, Boolean, Boolean, Round.VoteGate)]
          // the Retry's first step is the failed one, which freezes the round again
          h.after(2) = () => seen += jurorsView(f)
          val retried = s.retry(failed.id).toOption.get
          (failed.status aka what must_== JobStatus.Failed) and
            (whileFailed aka what must_== (if (stopped) (Stopped, (false, false, false, Round.VoteGate.Closed))
                                           else (Open, (false, false, false, Round.VoteGate.Open)))) and
            (retried.status aka what must_== JobStatus.Done) and
            (seen.toSeq aka what must_== Seq(if (stopped) HeldStoppedView else PausedView)) and
            (roundState(f.r) aka what must_== (if (stopped) Stopped else Open))
        }.reduce(_ and _)
      }
    }

    "apply at once a Start or a Stop made before it holds the round (its first step started, the round not frozen yet)" in {
      eachKind { kind =>
        val f = fixture(kind)
        val h = new Holding(kind)
        val outcomes = mutable.Buffer.empty[(Round.StartStop, (Boolean, Int, Option[Boolean], Option[String]))]
        // its first step started, the round not locked yet: the Rounds page's Stop, committed on its own
        h.before(1) = () => outcomes += (Round.setActiveOutcome(f.r, active = false, f.admin.id) -> roundState(f.r))
        val job = run(`inline`(h), kind, f)
        (job.status aka kind must_== JobStatus.Done) and
          (outcomes.toSeq aka kind must_== Seq(Round.StartStop.Done -> Stopped)) and
          (paths(f.r) aka kind must contain(Some(RoundChanges.Path.Stop))) and (roundState(f.r) === Stopped)
      }
    }

    "while it holds the round's key (queued): refuse a juror's Start or Stop and a round taking the round's files, " +
      "and answer Distribute new files with it" in {
        val rounds = TestRoundServices.roundService()
        eachKind { kind =>
          val f = fixture(kind)
          // a scheduler that never runs its jobs: the job stays queued, holding the round's key
          val idle = new JobScheduler(Seq(new Holding(kind)), JobScheduler.Settings())
          val job = run(idle, kind, f)
          val startStop = RoundRebalanceService.setJurorActive(f.r, f.juror.getId, active = false)
          val next = Round(None, 0, Some("Next"), f.contest.getId, distribution = 0, active = true,
            previous = Some(f.r.toString))
          val created = Try(rounds.createNewRound(next, Seq(f.juror.getId)))
          val newFiles = rounds.distributeNewFiles(f.r)
          (job.status aka kind must_== JobStatus.Queued) and (startStop aka kind must beFalse) and
            (jurorActive(f) aka kind must beSome(true)) and
            (created.failed.toOption.collect { case e: RoundDistributionHandler.ExcludeRoundsRefused => e.refusal.key }
              aka kind must beSome(RoundDistributionHandler.PreviousRebalancing)) and
            (Round.findByContest(f.contest.getId).size aka kind must_== 1) and
            (newFiles must beAnInstanceOf[RoundService.AlreadyRunning]) and (newFiles.job.id aka kind must_== job.id)
        }
      }

    "be taken over by another instance after its own died mid-job, the round held meanwhile (a Stop saved for its " +
      "end) and released once at its end" in {
        val runs = PausingKinds.map { kind =>
          val f = fixture(kind)
          val h = new Holding(kind)
          // its instance dies once its first step committed: its job running, its lease expired, the round frozen
          h.after(1) = () =>
            sql"""UPDATE job SET owner = 'dead-instance', heartbeat_at = NOW(3) - INTERVAL 120 SECOND
                    WHERE dedupe_key = ${RoundDistributionHandler.dedupeKey(f.r)}""".update(): Unit
          val job = run(`inline`(h), kind, f)
          val held = (job.status, roundState(f.r))
          val stop = Round.setActiveOutcome(f.r, active = false, f.admin.id)
          (kind, f, job, held, stop)
        }
        val other =
          new JobScheduler(PausingKinds.map(new Holding(_)),
            JobScheduler.Settings(pollInterval = 50.millis, heartbeatInterval = 200.millis, lease = 60.seconds))
        schedulers += other
        other.start()
        runs.map { case (kind, f, job, held, stop) =>
          val done = other.await(job.id, 30.seconds)
          (held aka kind must_== (JobStatus.Running -> (false, 1, Some(true), Some(Round.Status.Active)))) and
            (stop aka kind must_== Round.StartStop.SavedForJob) and (done.status aka kind must_== JobStatus.Done) and
            ((done.state \ "step").as[Int] aka kind must_== 3) and (roundState(f.r) aka kind must_== Stopped)
        }.reduce(_ and _)
      }
  }
}
