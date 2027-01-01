package services
package distribution
package jurors

import db.scalikejdbc._
import org.specs2.specification.AfterEach
import play.api.Configuration
import play.api.libs.json.{JsObject, Json}
import scalikejdbc.DBSession
import services.jobs._
import services.{RoundService, TestRoundServices}
import testkit.CleanTablesEachExample
import testkit.TestData.{addToContestCategory, newFiles}
import testkit.{DbSpec, SerialGroup}
import ua.org.wikimedia.wlx.jury.ContestJury
import views.RoundChangeText

import scala.collection.mutable
import scala.concurrent.duration._

/** The jury's changes in the round's settings log (RoundChanges): a juror added (its job's first "stop", or a round
  * held in review at once), a juror's files reassigned (its job's first "stop"), a juror paused or resumed, each one
  * line by the admin with the juror's account id (never a name or an email); an add's or a reassign's job writes one
  * more when it ends. A refused change writes none. Jobs run inline unless a spec queues them on a scheduler it starts
  * later; truncation.
  */
class RoundJuryChangesSpec extends DbSpec with AfterEach with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "starts or polls a job scheduler, which reads every job, and empties the tables before each example"

  override protected def cleanTablesReason: String =
    "the scheduler polls the whole job table: it would claim the jobs that other specs leave queued, and a running one whose heartbeat went stale"

  private val schedulers = mutable.Buffer.empty[JobScheduler]
  override protected def after: Any = { schedulers.foreach(_.stop()); schedulers.clear() }

  private val roundService: RoundService = TestRoundServices.roundService()

  private def `inline`(): RoundRebalanceService =
    new RoundRebalanceService(TestRoundServices.inlineScheduler(new RoundRebalanceHandler(Configuration())))

  /** A contest of `n` files, `jurors` jurors in a round given out (open) with `perFile` jurors per file, one more
    * contest juror (`y`) outside it, its admin, and the files' page ids, ascending.
    */
  private def setUp(n: Int = 6, perFile: Int = 0, jurors: Int = 3)
      : (ContestJury, Round, Seq[User], User, User, Seq[Long]) = {
    implicit val contest: ContestJury = newContest()
    val imgs = newFiles(n)(i => s"12-345-$i")
    addToContestCategory(contest.getId, imgs)
    val js = createUsers("jury", 1 to jurors).sortBy(_.getId)
    val y = createUsers("jury", 100).head
    val admin = createUsers("admin", 200).head
    val round = roundService.createNewRound(
      Round(None, 0, Some("R"), contest.getId, distribution = perFile, active = true), js.map(_.getId))
    (contest, Round.findById(round.getId).get, js, y, admin, imgs.map(_.pageId))
  }

  private def entries(r: Round): Seq[ContestChange] =
    ContestChangeJdbc.findByRound(r.contestId, r.getId, 50)
      .filter(c => ContestChangeJdbc.RoundSettingKinds.contains(c.kind)).reverse

  private def path(c: ContestChange): String = (c.detail \ "path").as[String]

  private def jury(c: ContestChange): JsObject = (c.detail \ "jury").as[JsObject]

  private def ended(c: ContestChange): JsObject = (c.detail \ "ended").as[JsObject]

  private def signature(service: RoundRebalanceService, round: Round): String = service.preview(round, 0L).signature

  private def fresh(r: Round): Round = Round.findById(r.getId).get

  private def queued(outcome: RoundRebalanceService.Outcome): Job = outcome match {
    case RoundRebalanceService.Queued(job) => job
    case other                             => throw new IllegalStateException(s"not queued: $other")
  }

  /** No entry's detail holds an account's name or email: ids only. */
  private def noPersonalData(users: Seq[User], logged: Seq[ContestChange]) = {
    val texts = logged.map(e => Json.stringify(e.detail))
    forall(users.flatMap(u => Seq(u.fullname, u.email)).filter(_.nonEmpty)) { s =>
      texts.exists(_.contains(s)) aka s must beFalse
    }
  }

  "a juror added" should {

    "write one line by the admin with the juror's id, and its job's end, done at once (inline)" in {
      val (_, round, js, y, admin, _) = setUp()
      val service = `inline`()
      val job = queued(service.add(round, y.getId, admin, signature(service, round)))
      val logged = entries(round)
      (JobJdbc.findById(job.id).map(_.status) must beSome(JobStatus.Done)) and
        (logged.map(e => (path(e), e.actorId)) === Seq(RoundChanges.Path.JurorAdd -> admin.getId,
          RoundChanges.Path.JurorAddEnd -> admin.getId)) and
        (jury(logged.head) === Json.obj("juror" -> y.getId)) and
        ((logged.head.detail \ "job").asOpt[Long] must beSome(job.id)) and
        (ended(logged(1)) === Json.obj("outcome" -> "finished", "juror" -> y.getId, "files" -> 6)) and
        (RoundChangeText.headKey(logged.head) === "round.change.juror.add") and
        (RoundChangeText.headKey(logged(1)) === "round.change.juror.add.finished") and
        noPersonalData(js :+ y :+ admin, logged)
    }

    "write its line once its job starts and its end once it finishes (queued)" in {
      val (_, round, _, y, admin, _) = setUp(perFile = 1)
      val h = new RoundRebalanceHandler(Configuration())
      val scheduler = new JobScheduler(Seq(h),
        JobScheduler.Settings(workers = 1, pollInterval = 20.millis,
          heartbeatInterval = 200.millis, lease = 60.seconds))
      schedulers += scheduler
      val service = new RoundRebalanceService(scheduler)
      val donors = User.findRoundJurors(round.getId).map(_.getId).sorted.take(2)
      val job = queued(service.add(round, y.getId, admin, signature(service, round), donors))
      val whileQueued = entries(round)
      scheduler.start()
      val done = scheduler.await(job.id, 60.seconds)
      val logged = entries(round)
      (job.isDone must beFalse) and (whileQueued must beEmpty) and (done.status === JobStatus.Done) and
        (logged.map(e => (path(e), e.actorId)) === Seq(RoundChanges.Path.JurorAdd -> admin.getId,
          RoundChanges.Path.JurorAddEnd -> admin.getId)) and
        (jury(logged.head) === Json.obj("juror" -> y.getId, "donors" -> donors)) and
        ((ended(logged(1)) \ "outcome").as[String] === "finished")
    }

    "write the variant \"Resume and give a fair share\" as such" in {
      val (_, round, js, _, admin, _) = setUp()
      val service = `inline`()
      RoundRebalanceService.setJurorActive(round.getId, js.head.getId, active = false) must beTrue
      queued(service.add(fresh(round), js.head.getId, admin, signature(service, fresh(round)), restart = true))
      val logged = entries(round)
      (logged.map(path) === Seq(RoundChanges.Path.JurorAdd, RoundChanges.Path.JurorAddEnd)) and
        (jury(logged.head) === Json.obj("juror" -> js.head.getId, "restart" -> true)) and
        (RoundChangeText.headKey(logged.head) === "round.change.juror.restart")
    }

    "write one line for a round held in review (no job, no end)" in {
      val (contest, _, js, y, admin, _) = setUp()
      val r = roundService.submit(Round(None, 0, Some("Q"), contest.getId, distribution = 0, active = true),
        js.map(_.getId), None, review = true).round
      val service = `inline`()
      val outcome = service.add(fresh(r), y.getId, admin, signature(service, fresh(r)))
      val logged = entries(r)
      (outcome === RoundRebalanceService.AddedToReview) and
        (logged.map(e => (path(e), e.actorId)) === Seq(RoundChanges.Path.JurorAdd -> admin.getId)) and
        (jury(logged.head) === Json.obj("juror" -> y.getId))
    }

    "write nothing when refused: an active juror of the round, the jury changed since the page" in {
      val (_, round, js, y, admin, _) = setUp()
      val service = `inline`()
      val already = service.add(round, js.head.getId, admin, signature(service, round))
      val changed = service.add(round, y.getId, admin, "stale")
      (already must beAnInstanceOf[RoundRebalanceService.Refused]) and
        (changed === RoundRebalanceService.JuryChanged) and (entries(round) must beEmpty)
    }

    "write its end when its job is cancelled, by who pressed Cancel" in {
      val (contest, round, _, y, admin, _) = setUp()
      val other = createUsers("admin", 201)(contest, s).head
      // a handler whose first "give" fails: the job stops failed after its "stop", then Cancel
      val h = new RoundRebalanceHandler(Configuration("jobs.roundRebalance.chunkRows" -> 2)) {
        @volatile var failed = false
        override protected def beforeGive(roundId: Long, pageIds: Seq[Long])(
            implicit session: DBSession): Unit =
          if (!failed) { failed = true; throw new IllegalStateException("simulated failure") }
      }
      val scheduler = TestRoundServices.inlineScheduler(h)
      val service = new RoundRebalanceService(scheduler)
      val job = queued(service.add(round, y.getId, admin, signature(service, round)))
      val failure = JobJdbc.findById(job.id).flatMap(_.failure).flatMap(_.reference)
      scheduler.cancel(job.id, Some(other.getId))
      val logged = entries(round)
      (logged.map(e => (path(e), e.actorId)) === Seq(RoundChanges.Path.JurorAdd -> admin.getId,
        RoundChanges.Path.JurorAddEnd -> admin.getId, RoundChanges.Path.JurorAddEnd -> other.getId)) and
        (ended(logged(1)) === Json.obj("outcome" -> "failed", "juror" -> y.getId, "reference" -> failure.get)) and
        (ended(logged(2)) === Json.obj("outcome" -> "cancelled", "juror" -> y.getId))
    }
  }

  "a job queued before this change (no `logged` param)" should {

    "write no line of its add, nor of its end" in {
      val (_, round, _, y, admin, _) = setUp()
      val scheduler = TestRoundServices.inlineScheduler(new RoundRebalanceHandler(Configuration()))
      // the params the add wrote before this change
      val job = scheduler.enqueue(NewJob(kind = RoundRebalanceHandler.Kind, contestId = Some(round.contestId),
        subjectType = Some(RoundDistributionHandler.SubjectType), subjectId = round.id,
        dedupeKey = Some(RoundDistributionHandler.dedupeKey(round.getId)),
        params = Json.obj("roundId" -> round.getId, "add" -> y.getId, "donors" -> Seq.empty[Long], "by" -> admin.getId),
        state = Json.toJsObject(RebalanceState()), progress = Progress(unit = Some("files")), createdBy = admin.id))
        .toOption.get
      scheduler.started(job.id)
      (JobJdbc.findById(job.id).map(_.status) must beSome(JobStatus.Done)) and (entries(round) must beEmpty)
    }
  }

  "a juror added, after a Retry that counted again" should {

    "leave the files out of its end (the count is that run's only)" in {
      val (_, round, _, y, admin, pages) = setUp(n = 4)
      val r = round.getId
      // a row of the new juror's deleted behind the job's back after its first give: its count check fails
      val h = new RoundRebalanceHandler(Configuration("jobs.roundRebalance.chunkRows" -> 10)) {
        @volatile var once = true
        override def step(job: Job, ctx: StepContext): StepResult = {
          val before = RoundRebalanceHandler.filesGiven(job)
          val result = super.step(job, ctx)
          if (once && (result.state \ "filesGiven").asOpt[Long].exists(_ > before)) {
            once = false
            ctx.afterCommit {
              import scalikejdbc._
              sql"DELETE FROM vote WHERE round_id = $r AND jury_id = ${y.getId} AND page_id = ${pages(3)}".update.apply()(
                s): Unit
            }
          }
          result
        }
      }
      val scheduler = TestRoundServices.inlineScheduler(h)
      val service = new RoundRebalanceService(scheduler)
      val job = queued(service.add(round, y.getId, admin, signature(service, round)))
      val failed = JobJdbc.findById(job.id).flatMap(_.failure).map(_.key)
      val retried = scheduler.retry(job.id, by = Some(admin.getId))
      val logged = entries(round)
      (failed must beSome(RoundRebalanceHandler.VerifyKey)) and (retried.map(_.status) must beRight(JobStatus.Done)) and
        (logged.map(path) === Seq(RoundChanges.Path.JurorAdd, RoundChanges.Path.JurorAddEnd,
          RoundChanges.Path.JurorAddEnd)) and
        (ended(logged(1)) === Json.obj("outcome" -> "failed", "juror" -> y.getId)) and
        (ended(logged(2)) === Json.obj("outcome" -> "finished", "juror" -> y.getId))
    }
  }

  "a juror's files reassigned" should {

    "write its end when its job fails (the job's reference) and when it is then cancelled, by who pressed Cancel" in {
      val (contest, round, js, _, admin, _) = setUp(n = 6, perFile = 1)
      val other = createUsers("admin", 201)(contest, s).head
      val h = new RoundRebalanceHandler(Configuration()) {
        @volatile var failed = false
        override protected def beforeReassign(roundId: Long, voteIds: Seq[Long])(
            implicit session: DBSession): Unit =
          if (!failed) { failed = true; throw new IllegalStateException("simulated failure") }
      }
      val scheduler = TestRoundServices.inlineScheduler(h)
      val service = new RoundRebalanceService(scheduler)
      val job = queued(service.reassign(round, js.head.getId, admin, signature(service, round), Seq(js(1).getId)))
      val reference = JobJdbc.findById(job.id).flatMap(_.failure).flatMap(_.reference)
      scheduler.cancel(job.id, Some(other.getId))
      val logged = entries(round)
      (reference must beSome) and
        (logged.map(e => (path(e), e.actorId)) === Seq(RoundChanges.Path.JurorReassign -> admin.getId,
          RoundChanges.Path.JurorReassignEnd -> admin.getId, RoundChanges.Path.JurorReassignEnd -> other.getId)) and
        (ended(logged(1)) === Json.obj("outcome" -> "failed", "juror" -> js.head.getId,
          "reference" -> reference.get)) and
        (ended(logged(2)) === Json.obj("outcome" -> "cancelled", "juror" -> js.head.getId)) and
        (RoundChangeText.headKey(logged(1)) === "round.change.juror.reassign.failed") and
        (RoundChangeText.headKey(logged(2)) === "round.change.juror.reassign.cancelled")
    }

    "write one line by the admin with the juror and the receivers, and its job's end" in {
      val (_, round, js, y, admin, _) = setUp(n = 6, perFile = 1)
      val service = `inline`()
      queued(service.reassign(round, js.head.getId, admin, signature(service, round), Seq(js(1).getId)))
      val logged = entries(round)
      (logged.map(e => (path(e), e.actorId)) === Seq(RoundChanges.Path.JurorReassign -> admin.getId,
        RoundChanges.Path.JurorReassignEnd -> admin.getId)) and
        (jury(logged.head) === Json.obj("juror" -> js.head.getId, "receivers" -> Seq(js(1).getId))) and
        ((ended(logged(1)) \ "outcome").as[String] === "finished") and
        ((ended(logged(1)) \ "juror").as[Long] === js.head.getId) and
        (RoundChangeText.headKey(logged.head) === "round.change.juror.reassign") and
        noPersonalData(js :+ y :+ admin, logged)
    }

    "say \"to all\" where every juror has every file" in {
      val (_, round, js, _, admin, _) = setUp(n = 4, perFile = 0)
      val service = `inline`()
      queued(service.reassign(round, js.head.getId, admin, signature(service, round), Nil))
      val logged = entries(round)
      (logged.map(path) === Seq(RoundChanges.Path.JurorReassign, RoundChanges.Path.JurorReassignEnd)) and
        (jury(logged.head) === Json.obj("juror" -> js.head.getId, "toAll" -> true))
    }

    "write nothing when refused (the jury changed since the page)" in {
      val (_, round, js, _, admin, _) = setUp(n = 6, perFile = 1)
      val service = `inline`()
      (service.reassign(round, js.head.getId, admin, "stale",
        Seq(js(1).getId)) === RoundRebalanceService.JuryChanged) and
        (entries(round) must beEmpty)
    }
  }

  "a juror paused or resumed" should {

    "write one line each by the admin with the juror's id; none for no change, none without an account" in {
      val (_, round, js, y, admin, _) = setUp()
      val r = round.getId
      val paused = RoundRebalanceService.setJurorActive(r, js.head.getId, active = false, by = Some(admin.getId))
      val again = RoundRebalanceService.setJurorActive(r, js.head.getId, active = false, by = Some(admin.getId))
      val resumed = RoundRebalanceService.setJurorActive(r, js.head.getId, active = true, by = Some(admin.getId))
      val anonymous = RoundRebalanceService.setJurorActive(r, js.head.getId, active = false)
      val logged = entries(round)
      (Seq(paused, again, resumed, anonymous) must contain(beTrue).forall) and
        (logged.map(e => (path(e), e.actorId)) === Seq(RoundChanges.Path.JurorPause -> admin.getId,
          RoundChanges.Path.JurorResume -> admin.getId)) and
        (logged.map(jury) === Seq(Json.obj("juror" -> js.head.getId), Json.obj("juror" -> js.head.getId))) and
        (logged.map(RoundChangeText.headKey) === Seq("round.change.juror.pause", "round.change.juror.resume")) and
        noPersonalData(js :+ y :+ admin, logged)
    }

    "write nothing when refused (a job holds the round)" in {
      val (_, round, js, y, admin, _) = setUp()
      // an add queued on a scheduler that doesn't run it: its job holds the round's key
      val idle = new RoundRebalanceService(new JobScheduler(Seq(new RoundRebalanceHandler(Configuration())),
        JobScheduler.Settings(mode = JobScheduler.Mode.Background)))
      queued(idle.add(round, y.getId, admin, signature(idle, round)))
      val refused =
        RoundRebalanceService.setJurorActive(round.getId, js.head.getId, active = false, by = Some(admin.getId))
      (refused must beFalse) and (entries(round) must beEmpty)
    }
  }
}
