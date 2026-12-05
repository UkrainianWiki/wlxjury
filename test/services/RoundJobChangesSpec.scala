package services

import db.scalikejdbc._
import org.intracer.wmua.cmd.DistributeImages
import org.intracer.wmua.{ContestJury, Image}
import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAll, BeforeEach}
import play.api.libs.json.{JsObject, Json}
import services.distribution.RoundDistributionHandler
import services.jobs._

/** The end of a distribution to the round's jurors in the round's settings log (RoundChanges): a distribution whose
  * start the log has (the jurors form's Distribute, "Distribute new files") gets exactly one line when its job ends
  * (finished, failed, cancelled), written by the job's ending step, with the account that queued it (finished,
  * failed) or the one who pressed Cancel; a fill that only finds files for review writes none; a Retry belongs to the
  * same distribution (no new "started"). Jobs run inline unless a spec queues them on a scheduler that doesn't run
  * them; truncation.
  */
class RoundJobChangesSpec extends Specification with TestDb with BeforeAll with BeforeEach {

  sequential

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()

  private def image(i: Long) = Image(i, s"File:Image$i.jpg", None, None, 1000, 800, Some(s"14-101-$i"))

  /** Files 1-8 in the contest's category; three jurors, two admins. */
  private def setUp(): (ContestJury, Seq[User], User, User) = {
    implicit val contest: ContestJury = createContests(10).head
    val imgs = (1L to 8L).map(image)
    imageDao.batchInsert(imgs)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, imgs)
    val admins = createUsers("admin", 9, 10).sortBy(_.getId)
    (contest, createUsers("jury", 1, 2, 3).sortBy(_.getId), admins.head, admins(1))
  }

  /** Files 9-10 added to the contest's category since. */
  private def moreFiles(contest: ContestJury): Unit = {
    val imgs = Seq(image(9), image(10))
    imageDao.batchInsert(imgs)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, imgs)
  }

  private def newRound(contest: ContestJury) = Round(None, 0, Some("R"), contest.getId, distribution = 0, active = true)

  private def round(id: Long): Round = roundDao.findById(id).get

  private def entries(roundId: Long, contestId: Long): Seq[ContestChange] =
    ContestChangeJdbc.findByRound(contestId, roundId, 50)
      .filter(c => ContestChangeJdbc.RoundSettingKinds.contains(c.kind)).reverse

  private def path(c: ContestChange): String = (c.detail \ "path").as[String]

  private def ended(c: ContestChange): JsObject = (c.detail \ "ended").as[JsObject]

  private def outcome(c: ContestChange): String = (ended(c) \ "outcome").as[String]

  private val Distribution = Set(RoundChanges.Path.Jurors, RoundChanges.Path.NewFiles, RoundChanges.Path.DistributionEnd)

  /** A distribution handler whose distribute steps crash while `crash` is set. */
  private class Crashing extends RoundDistributionHandler(new DistributeImages(ImageJdbc), TestRoundServices.config(100),
      TestRoundServices.emptyCommons) {
    @volatile var crash = false
    override def step(job: Job, ctx: StepContext): StepResult =
      if (crash && RoundDistributionHandler.distributeMode(job)) throw new IllegalStateException("simulated crash")
      else super.step(job, ctx)
  }

  /** A distribution handler whose distribute fails its count check once at "complete", as a file left to give would
    * (`verifyFailed`): its Retry rescans with fresh counts.
    */
  private class FailingCount extends RoundDistributionHandler(new DistributeImages(ImageJdbc), TestRoundServices.config(100),
      TestRoundServices.emptyCommons) {
    @volatile var once = true
    override def step(job: Job, ctx: StepContext): StepResult = {
      val st = RoundDistributionHandler.stateOf(job)
      if (once && RoundDistributionHandler.distributeMode(job) && st.phase == RoundDistributionHandler.Phase.Complete) {
        once = false
        StepResult.Failed(JobError(JobError.CountMismatchKey, Seq("1", "1", "0")), Json.toJsObject(st.copy(verifyFailed = true)),
          Progress())
      } else super.step(job, ctx)
    }
  }

  /** A scheduler that queues jobs and never runs them (not started): the job page's Cancel ends them. */
  private def idle(h: JobHandler) = new JobScheduler(Seq(h), JobScheduler.Settings(mode = JobScheduler.Mode.Background))

  private def jobOf(started: RoundService.ReviewDistribution): Job = started match {
    case RoundService.ReviewDistribution.Started(job) => job
    case other                                        => throw new IllegalStateException(s"not started: $other")
  }

  "the jurors form's Distribute" should {

    "write one end when its job finishes: the files given out and the jurors, by who pressed Distribute" in {
      val (contest, jurors, admin, _) = setUp()
      val service = TestRoundServices.roundService()
      val r = service.submit(newRound(contest), jurors.map(_.getId), None, review = true).round.getId
      val job = jobOf(service.distributeReviewed(r, Some(admin.getId)))
      val logged = entries(r, contest.getId)
      (JobJdbc.findById(job.id).map(_.status) must beSome(JobStatus.Done)) and
        (logged.map(e => (path(e), e.actorId)) === Seq(RoundChanges.Path.Jurors -> admin.getId,
          RoundChanges.Path.DistributionEnd -> admin.getId)) and
        (ended(logged(1)) === Json.obj("outcome" -> "finished", "files" -> 8, "jurors" -> 3)) and
        ((logged(1).detail \ "job").asOpt[Long] must beSome(job.id)) and
        (views.RoundChangeText.headKey(logged(1)) === "round.change.distribution.finished")
    }

    "write one end when its job fails: the reference of its error, by who pressed Distribute; a Retry is the same " +
      "distribution (no new start), its end written again" in {
      val (contest, jurors, admin, other) = setUp()
      val h = new Crashing
      val scheduler = TestRoundServices.inlineScheduler(h)
      val service = new RoundService(Round, scheduler, h)
      val r = service.submit(newRound(contest), jurors.map(_.getId), None, review = true).round.getId
      h.crash = true
      val job = jobOf(service.distributeReviewed(r, Some(admin.getId)))
      val failed = JobJdbc.findById(job.id).get
      val atFailure = entries(r, contest.getId)
      h.crash = false
      val retried = scheduler.retry(job.id, by = Some(other.getId))
      val logged = entries(r, contest.getId)
      (failed.status === JobStatus.Failed) and (failed.failure.flatMap(_.reference) must beSome) and
        (atFailure.map(e => (path(e), e.actorId)) === Seq(RoundChanges.Path.Jurors -> admin.getId,
          RoundChanges.Path.DistributionEnd -> admin.getId)) and
        (ended(atFailure(1)) === Json.obj("outcome" -> "failed", "reference" -> failed.failure.flatMap(_.reference).get)) and
        (views.RoundChangeText.headKey(atFailure(1)) === "round.change.distribution.failed") and
        (retried.map(_.status) must beRight(JobStatus.Done)) and
        (logged.map(e => (path(e), outcome(e, default = "")) ) === Seq(RoundChanges.Path.Jurors -> "",
          RoundChanges.Path.DistributionEnd -> "failed", RoundChanges.Path.DistributionEnd -> "finished"))
    }

    "write one end when its job is cancelled, by who pressed Cancel" in {
      val (contest, jurors, admin, other) = setUp()
      val h = TestRoundServices.handler()
      val scheduler = idle(h)
      val service = new RoundService(Round, scheduler, h)
      val r = TestRoundServices.roundService().submit(newRound(contest), jurors.map(_.getId), None, review = true).round.getId
      val job = jobOf(service.distributeReviewed(r, Some(admin.getId)))
      val cancelled = scheduler.cancel(job.id, Some(other.getId))
      val logged = entries(r, contest.getId)
      (cancelled.map(_.status) must beSome(JobStatus.Cancelled)) and
        (logged.map(e => (path(e), e.actorId)) === Seq(RoundChanges.Path.Jurors -> admin.getId,
          RoundChanges.Path.DistributionEnd -> other.getId)) and
        (ended(logged(1)) === Json.obj("outcome" -> "cancelled")) and
        (views.RoundChangeText.headKey(logged(1)) === "round.change.distribution.cancelled")
    }

    "leave the files out of its end after a Retry that counted them again (a failed count check)" in {
      val (contest, jurors, admin, _) = setUp()
      val h = new FailingCount
      val scheduler = TestRoundServices.inlineScheduler(h)
      val service = new RoundService(Round, scheduler, h)
      val r = service.submit(newRound(contest), jurors.map(_.getId), None, review = true).round.getId
      val job = jobOf(service.distributeReviewed(r, Some(admin.getId)))
      val failed = JobJdbc.findById(job.id).get
      val retried = scheduler.retry(job.id, by = Some(admin.getId))
      val logged = entries(r, contest.getId)
      (failed.failure.map(_.key) must beSome(JobError.CountMismatchKey)) and (retried.map(_.status) must beRight(JobStatus.Done)) and
        (logged.map(path) === Seq(RoundChanges.Path.Jurors, RoundChanges.Path.DistributionEnd, RoundChanges.Path.DistributionEnd)) and
        // a count check's failure carries no reference
        (ended(logged(1)) === Json.obj("outcome" -> "failed")) and
        (ended(logged(2)) === Json.obj("outcome" -> "finished", "jurors" -> 3))
    }

    "write no end for a cancel without an account (a shutdown, a script)" in {
      val (contest, jurors, admin, _) = setUp()
      val h = TestRoundServices.handler()
      val scheduler = idle(h)
      val service = new RoundService(Round, scheduler, h)
      val r = TestRoundServices.roundService().submit(newRound(contest), jurors.map(_.getId), None, review = true).round.getId
      val job = jobOf(service.distributeReviewed(r, Some(admin.getId)))
      scheduler.cancel(job.id)
      entries(r, contest.getId).map(path) === Seq(RoundChanges.Path.Jurors)
    }
  }

  "Distribute new files" should {

    "write its start, by who asked, with what was asked, and one end when the distribution after its fill finishes" in {
      val (contest, jurors, admin, _) = setUp()
      val service = TestRoundServices.roundService()
      val r = service.submit(newRound(contest), jurors.map(_.getId), None, review = false).round.getId
      moreFiles(contest)
      val started = service.distributeNewFiles(r, Some(admin.getId))
      val logged = entries(r, contest.getId).filter(e => Distribution(path(e)))
      (started must beAnInstanceOf[RoundService.Started]) and
        (logged.map(e => (path(e), e.actorId)) === Seq(RoundChanges.Path.NewFiles -> admin.getId,
          RoundChanges.Path.DistributionEnd -> admin.getId)) and
        ((logged.head.detail \ "newFiles").asOpt[JsObject] must beSome(Json.obj("files" -> true))) and
        (views.RoundChangeText.headKey(logged.head) === "round.change.new.files") and
        (ended(logged(1)) === Json.obj("outcome" -> "finished", "files" -> 2, "jurors" -> 3))
    }

    "write the top-up alone as such: its start asks for the waiting files, its end (nothing waiting) gives none" in {
      val (contest, jurors, admin, _) = setUp()
      val service = TestRoundServices.roundService()
      val r = service.submit(newRound(contest).copy(distribution = 2), jurors.map(_.getId), None, review = false).round.getId
      val started = service.distributeNewFiles(r, Some(admin.getId), newFiles = false, topUpWaiting = true)
      val logged = entries(r, contest.getId).filter(e => Distribution(path(e)))
      (started must beAnInstanceOf[RoundService.Started]) and
        (logged.map(path) === Seq(RoundChanges.Path.NewFiles, RoundChanges.Path.DistributionEnd)) and
        ((logged.head.detail \ "newFiles").asOpt[JsObject] must beSome(Json.obj("waiting" -> true))) and
        (ended(logged(1)) === Json.obj("outcome" -> "finished", "files" -> 0, "jurors" -> 3))
    }

    "write a finished end with no file given when a setup's list gave the round no file (no distribute queued)" in {
      val (contest, jurors, admin, _) = setUp()
      val h = TestRoundServices.handler()
      val scheduler = idle(h)
      // a setup to be given out after its fill, from a list whose file Commons doesn't have, cancelled before it ran
      val r = new RoundService(Round, scheduler, h).submit(newRound(contest), jurors.map(_.getId), None, Some(admin.getId),
        review = false, explicitSource = Some("list"), sourceList = Some("File:Missing1.jpg")).round.getId
      RoundService.latestJob(round(r)).foreach(j => scheduler.cancel(j.id, Some(admin.getId)))
      val again = TestRoundServices.roundService().distributeNewFiles(r, Some(admin.getId))
      val logged = entries(r, contest.getId).filter(e => Distribution(path(e)))
      (again must beAnInstanceOf[RoundService.Started]) and (round(r).inReview must beTrue) and
        (logged.map(path) === Seq(RoundChanges.Path.NewFiles, RoundChanges.Path.DistributionEnd)) and
        (ended(logged(1)) === Json.obj("outcome" -> "finished", "files" -> 0))
    }

    "write nothing for a fill that only finds files for review (a round in review)" in {
      val (contest, jurors, admin, _) = setUp()
      val service = TestRoundServices.roundService()
      val r = service.submit(newRound(contest), jurors.map(_.getId), None, review = true).round.getId
      moreFiles(contest)
      val started = service.distributeNewFiles(r, Some(admin.getId))
      (started must beAnInstanceOf[RoundService.Started]) and (round(r).inReview must beTrue) and
        (entries(r, contest.getId).filter(e => Distribution(path(e))) must beEmpty)
    }

    "write no second line for a cancel that cancels a round's creation (its own line says it)" in {
      val (contest, jurors, admin, other) = setUp()
      val h = TestRoundServices.handler()
      val scheduler = idle(h)
      val service = new RoundService(Round, scheduler, h)
      // a creation distributed after its fill, cancelled; reinstated by "Distribute new files", cancelled again
      val r = service.submit(newRound(contest), jurors.map(_.getId), None, Some(admin.getId), review = false).round.getId
      RoundService.latestJob(round(r)).foreach(j => scheduler.cancel(j.id, Some(admin.getId)))
      val again = service.distributeNewFiles(r, Some(admin.getId))
      val job = again match { case s: RoundService.Started => s.job; case o => throw new IllegalStateException(s"$o") }
      scheduler.cancel(job.id, Some(other.getId))
      val logged = entries(r, contest.getId)
      (logged.map(path) === Seq(RoundChanges.Path.Create, RoundChanges.Path.Cancel, RoundChanges.Path.Reinstate,
        RoundChanges.Path.NewFiles, RoundChanges.Path.Cancel)) and (logged.last.actorId === other.getId)
    }
  }

  private def outcome(c: ContestChange, default: String): String =
    (c.detail \ "ended" \ "outcome").asOpt[String].getOrElse(default)
}
