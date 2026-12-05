package services.distribution

import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, Image}
import org.specs2.mutable.Specification
import org.specs2.specification.{AfterEach, BeforeAll, BeforeEach}
import play.api.libs.json.{JsObject, Json}
import services.jobs._
import services.{RoundService, TestRoundServices}

import scala.collection.mutable
import scala.concurrent.duration._

/** The jury's changes in the round's settings log (RoundChanges): a juror added (its job's first "stop", or a round
  * held in review at once), a juror's files reassigned (its job's first "stop"), a juror paused or resumed, each one
  * line by the admin with the juror's account id (never a name or an email); an add's or a reassign's job writes one
  * more when it ends. A refused change writes none. Jobs run inline unless a spec queues them on a scheduler it starts
  * later; truncation.
  */
class RoundJuryChangesSpec extends Specification with TestDb with BeforeAll with BeforeEach with AfterEach {

  sequential

  private implicit val autoSession: scalikejdbc.DBSession = scalikejdbc.AutoSession

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()

  private val schedulers = mutable.Buffer.empty[JobScheduler]
  override protected def after: Any = { schedulers.foreach(_.stop()); schedulers.clear() }

  private val roundService: RoundService = TestRoundServices.roundService()

  private def inline(): RoundRebalanceService =
    new RoundRebalanceService(TestRoundServices.inlineScheduler(new RoundRebalanceHandler(play.api.Configuration())))

  /** A contest of `n` files, `jurors` jurors in a round given out (open) with `perFile` jurors per file, one more
    * contest juror (`y`) outside it, and its admin.
    */
  private def setUp(n: Int = 6, perFile: Int = 0, jurors: Int = 3): (ContestJury, Round, Seq[User], User, User) = {
    implicit val contest: ContestJury = createContests(10).head
    val imgs = (1 to n).map(i => Image(i.toLong, s"File:Image$i.jpg", None, None, 640, 480, monumentId = Some(s"12-345-$i")))
    imageDao.batchInsert(imgs)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, imgs)
    val js = createUsers("jury", 1 to jurors).sortBy(_.getId)
    val y = createUsers("jury", 100).head
    val admin = createUsers("admin", 200).head
    val round = roundService.createNewRound(
      Round(None, 0, Some("R"), contest.getId, distribution = perFile, active = true), js.map(_.getId))
    (contest, Round.findById(round.getId).get, js, y, admin)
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
    case other                            => throw new IllegalStateException(s"not queued: $other")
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
      val (_, round, js, y, admin) = setUp()
      val service = inline()
      val job = queued(service.add(round, y.getId, admin, signature(service, round)))
      val logged = entries(round)
      (JobJdbc.findById(job.id).map(_.status) must beSome(JobStatus.Done)) and
        (logged.map(e => (path(e), e.actorId)) === Seq(RoundChanges.Path.JurorAdd -> admin.getId,
          RoundChanges.Path.JurorAddEnd -> admin.getId)) and
        (jury(logged.head) === Json.obj("juror" -> y.getId)) and
        ((logged.head.detail \ "job").asOpt[Long] must beSome(job.id)) and
        (ended(logged(1)) === Json.obj("outcome" -> "finished", "juror" -> y.getId, "files" -> 6)) and
        (views.RoundChangeText.headKey(logged.head) === "round.change.juror.add") and
        (views.RoundChangeText.headKey(logged(1)) === "round.change.juror.add.finished") and
        noPersonalData(js :+ y :+ admin, logged)
    }

    "write its line once its job starts and its end once it finishes (queued)" in {
      val (_, round, _, y, admin) = setUp(perFile = 1)
      val h = new RoundRebalanceHandler(play.api.Configuration())
      val s = new JobScheduler(Seq(h), JobScheduler.Settings(workers = 1, pollInterval = 20.millis,
        heartbeatInterval = 200.millis, lease = 60.seconds))
      schedulers += s
      val service = new RoundRebalanceService(s)
      val donors = User.findRoundJurors(round.getId).map(_.getId).sorted.take(2)
      val job = queued(service.add(round, y.getId, admin, signature(service, round), donors))
      val whileQueued = entries(round)
      s.start()
      val done = s.await(job.id, 60.seconds)
      val logged = entries(round)
      (job.isDone must beFalse) and (whileQueued must beEmpty) and (done.status === JobStatus.Done) and
        (logged.map(e => (path(e), e.actorId)) === Seq(RoundChanges.Path.JurorAdd -> admin.getId,
          RoundChanges.Path.JurorAddEnd -> admin.getId)) and
        (jury(logged.head) === Json.obj("juror" -> y.getId, "donors" -> donors)) and
        ((ended(logged(1)) \ "outcome").as[String] === "finished")
    }

    "write the variant \"Resume and give a fair share\" as such" in {
      val (_, round, js, _, admin) = setUp()
      val service = inline()
      RoundRebalanceService.setJurorActive(round.getId, js.head.getId, active = false) must beTrue
      queued(service.add(fresh(round), js.head.getId, admin, signature(service, fresh(round)), restart = true))
      val logged = entries(round)
      (logged.map(path) === Seq(RoundChanges.Path.JurorAdd, RoundChanges.Path.JurorAddEnd)) and
        (jury(logged.head) === Json.obj("juror" -> js.head.getId, "restart" -> true)) and
        (views.RoundChangeText.headKey(logged.head) === "round.change.juror.restart")
    }

    "write one line for a round held in review (no job, no end)" in {
      val (contest, _, js, y, admin) = setUp()
      val r = roundService.submit(Round(None, 0, Some("Q"), contest.getId, distribution = 0, active = true),
        js.map(_.getId), None, review = true).round
      val service = inline()
      val outcome = service.add(fresh(r), y.getId, admin, signature(service, fresh(r)))
      val logged = entries(r)
      (outcome === RoundRebalanceService.AddedToReview) and
        (logged.map(e => (path(e), e.actorId)) === Seq(RoundChanges.Path.JurorAdd -> admin.getId)) and
        (jury(logged.head) === Json.obj("juror" -> y.getId))
    }

    "write nothing when refused: an active juror of the round, the jury changed since the page" in {
      val (_, round, js, y, admin) = setUp()
      val service = inline()
      val already = service.add(round, js.head.getId, admin, signature(service, round))
      val changed = service.add(round, y.getId, admin, "stale")
      (already must beAnInstanceOf[RoundRebalanceService.Refused]) and
        (changed === RoundRebalanceService.JuryChanged) and (entries(round) must beEmpty)
    }

    "write its end when its job is cancelled, by who pressed Cancel" in {
      val (contest, round, _, y, admin) = setUp()
      val other = createUsers("admin", 201)(contest, autoSession).head
      // a handler whose first "give" fails: the job stops failed after its "stop", then Cancel
      val h = new RoundRebalanceHandler(play.api.Configuration("jobs.roundRebalance.chunkRows" -> 2)) {
        @volatile var failed = false
        override protected def beforeGive(roundId: Long, pageIds: Seq[Long])(implicit session: scalikejdbc.DBSession): Unit =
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

  "a juror's files reassigned" should {

    "write one line by the admin with the juror and the receivers, and its job's end" in {
      val (_, round, js, y, admin) = setUp(n = 6, perFile = 1)
      val service = inline()
      queued(service.reassign(round, js.head.getId, admin, signature(service, round), Seq(js(1).getId)))
      val logged = entries(round)
      (logged.map(e => (path(e), e.actorId)) === Seq(RoundChanges.Path.JurorReassign -> admin.getId,
        RoundChanges.Path.JurorReassignEnd -> admin.getId)) and
        (jury(logged.head) === Json.obj("juror" -> js.head.getId, "receivers" -> Seq(js(1).getId))) and
        ((ended(logged(1)) \ "outcome").as[String] === "finished") and
        ((ended(logged(1)) \ "juror").as[Long] === js.head.getId) and
        (views.RoundChangeText.headKey(logged.head) === "round.change.juror.reassign") and
        noPersonalData(js :+ y :+ admin, logged)
    }

    "say \"to all\" where every juror has every file" in {
      val (_, round, js, _, admin) = setUp(n = 4, perFile = 0)
      val service = inline()
      queued(service.reassign(round, js.head.getId, admin, signature(service, round), Nil))
      val logged = entries(round)
      (logged.map(path) === Seq(RoundChanges.Path.JurorReassign, RoundChanges.Path.JurorReassignEnd)) and
        (jury(logged.head) === Json.obj("juror" -> js.head.getId, "toAll" -> true))
    }

    "write nothing when refused (the jury changed since the page)" in {
      val (_, round, js, _, admin) = setUp(n = 6, perFile = 1)
      val service = inline()
      (service.reassign(round, js.head.getId, admin, "stale", Seq(js(1).getId)) === RoundRebalanceService.JuryChanged) and
        (entries(round) must beEmpty)
    }
  }

  "a juror paused or resumed" should {

    "write one line each by the admin with the juror's id; none for no change, none without an account" in {
      val (_, round, js, y, admin) = setUp()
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
        (logged.map(views.RoundChangeText.headKey) === Seq("round.change.juror.pause", "round.change.juror.resume")) and
        noPersonalData(js :+ y :+ admin, logged)
    }

    "write nothing when refused (a job holds the round)" in {
      val (_, round, js, y, admin) = setUp()
      // an add queued on a scheduler that doesn't run it: its job holds the round's key
      val idle = new RoundRebalanceService(new JobScheduler(Seq(new RoundRebalanceHandler(play.api.Configuration())),
        JobScheduler.Settings(mode = JobScheduler.Mode.Background)))
      queued(idle.add(round, y.getId, admin, signature(idle, round)))
      val refused = RoundRebalanceService.setJurorActive(round.getId, js.head.getId, active = false, by = Some(admin.getId))
      (refused must beFalse) and (entries(round) must beEmpty)
    }
  }
}
