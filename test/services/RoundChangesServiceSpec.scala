package services

import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, Image}
import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAll, BeforeEach}
import play.api.libs.json.{JsBoolean, JsNull, JsNumber, JsObject, JsString, JsValue, Json}
import scalikejdbc._

import scala.util.Try

/** The round's settings log (RoundChanges, V114) on each write path besides the round form's edit
  * (controllers.RoundChangesSpec): a new round, "Re-apply filters", the jurors form's jurors per
  * file, a start or stop by an account that doesn't judge the round. Each writes its entry in the
  * transaction of its save, with the old and new values of only what changed, none when nothing
  * changed or no account did it, and none when the save rolls back. Jobs run inline; truncation.
  */
class RoundChangesServiceSpec extends Specification with TestDb with BeforeAll with BeforeEach {

  sequential

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()

  /** Files 1-4 small (0.8 Mpx), 5-8 large (6 Mpx), in the contest's category; three jurors, an admin. */
  private def setUp(): (ContestJury, Seq[User], User) = {
    implicit val contest: ContestJury = createContests(10).head
    val imgs = (1L to 8L).map(i =>
      if (i <= 4) Image(i, s"File:Image$i.jpg", None, None, 1000, 800, Some(s"14-101-$i"))
      else Image(i, s"File:Image$i.jpg", None, None, 3000, 2000, Some(s"14-101-$i")))
    imageDao.batchInsert(imgs)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, imgs)
    (contest, createUsers("jury", 1, 2, 3).sortBy(_.getId), createUsers("admin", 9).head)
  }

  private def newRound(contest: ContestJury, name: String) =
    Round(None, 0, Some(name), contest.getId, distribution = 0, active = true)

  private def round(id: Long): Round = roundDao.findById(id).get

  private def entries(r: Round): Seq[ContestChange] =
    ContestChangeJdbc.findByRound(r.contestId, r.getId, 50)
      .filter(c => ContestChangeJdbc.RoundSettingKinds.contains(c.kind)).reverse

  private def changed(c: ContestChange): Map[String, (JsValue, JsValue)] =
    (c.detail \ "changed").as[JsObject].fields.map { case (f, v) => f -> ((v \ "from").get, (v \ "to").get) }.toMap

  private def path(c: ContestChange): String = (c.detail \ "path").as[String]

  /** The jurors form's distribution in the entry (its jurors, jurors per file, whether at the round's setup). */
  private def distributed(c: ContestChange): Option[JsObject] = (c.detail \ "distributed").asOpt[JsObject]

  /** No message files: a label or a value reads as its key, which these checks compare. */
  private implicit val messages: play.api.i18n.Messages =
    play.api.test.Helpers.stubMessagesApi().preferred(Seq(play.api.i18n.Lang("en")))

  "a new round" should {

    "log its settings once, from none, by who created it; none without an account or for a resubmission" in {
      val (contest, _, admin) = setUp()
      val service = TestRoundServices.roundService()
      val r = service.submit(newRound(contest, "R").copy(minMpx = Some(1)), Nil, Some("token-1"), Some(admin.getId),
        review = true).round
      val again = service.submit(newRound(contest, "R").copy(minMpx = Some(1)), Nil, Some("token-1"), Some(admin.getId),
        review = true)
      val anonymous = service.submit(newRound(contest, "Q"), Nil, None, None, review = true).round
      val logged = entries(r)
      (again must beAnInstanceOf[RoundService.Resubmitted]) and
        (logged.map(e => (e.kind, e.actorId, path(e))) === Seq((ContestChangeJdbc.RoundCreated, admin.getId, "create"))) and
        ((logged.head.detail \ "number").as[Long] === round(r.getId).number) and
        (changed(logged.head) === Map("name" -> (JsNull, JsString("R")), "rates" -> (JsNull, JsString("Yes/No")),
          "minMpx" -> (JsNull, JsNumber(1)))) and
        (entries(anonymous) must beEmpty)
    }

    "be rolled back with its round" in {
      val (contest, _, admin) = setUp()
      val failed = Try(DB.localTx { implicit s =>
        val r = Round.create(Round(None, 1, Some("Gone"), contest.getId))
        RoundChanges.recordCreated(r.getId, Some(admin.getId))
        throw new IllegalStateException("rolled back")
      })
      (failed.isFailure must beTrue) and (Round.findByContest(contest.getId) must beEmpty) and
        (ContestChangeJdbc.findByContest(contest.getId, 10) must beEmpty)
    }
  }

  "re-applying filters" should {

    "log the filters and the form's other settings it changed in one entry; none for the same ones; none rolled back" in {
      val (contest, jurors, admin) = setUp()
      val service = TestRoundServices.roundService()
      val r = service.submit(newRound(contest, "R"), jurors.map(_.getId), None, review = true).round.getId
      val stored = round(r)
      val started = service.reapplyFilters(stored.copy(minMpx = Some(1)), Some(admin.getId),
        alsoWrite = s => Round.updateRound(r, stored.copy(name = Some("R2")))(s))
      val same = service.reapplyFilters(round(r), Some(admin.getId))
      val failed = Try(service.reapplyFilters(round(r).copy(minMpx = Some(2)), Some(admin.getId),
        alsoWrite = _ => throw new IllegalStateException("refused")))
      val logged = entries(round(r))
      (started must beAnInstanceOf[RoundService.ReviewDistribution.Started]) and
        (same must beAnInstanceOf[RoundService.ReviewDistribution.Started]) and
        (failed.isFailure must beTrue) and (round(r).minMpx === Some(1)) and
        (logged.map(e => (e.kind, e.actorId, path(e))) ===
          Seq((ContestChangeJdbc.RoundFiltersReapplied, admin.getId, "reapply"))) and
        (changed(logged.head) === Map("name" -> (JsString("R"), JsString("R2")), "minMpx" -> (JsNull, JsNumber(1))))
    }
  }

  "the jurors form of a round in review" should {

    "log the jurors per file it sets; nothing when refused" in {
      val (contest, jurors, admin) = setUp()
      val service = TestRoundServices.roundService()
      val r = service.submit(newRound(contest, "R"), Nil, None, review = true).round.getId
      val refused = service.distributeReviewed(r, Some(admin.getId), jurors = Some(Seq(jurors.head.getId)), distribution = Some(2))
      val started = service.distributeReviewed(r, Some(admin.getId), jurors = Some(jurors.map(_.getId)), distribution = Some(2))
      val logged = entries(round(r))
      (refused must beAnInstanceOf[RoundService.ReviewDistribution.Refused]) and
        (started must beAnInstanceOf[RoundService.ReviewDistribution.Started]) and
        // and its job's end (inline: finished), RoundJobChangesSpec
        (logged.map(e => (e.kind, path(e))) === Seq((ContestChangeJdbc.RoundChanged, "jurors"),
          (ContestChangeJdbc.RoundChanged, "distribution_end"))) and
        (changed(logged.head) === Map("distribution" -> (JsNumber(0), JsNumber(2)))) and
        (distributed(logged.head) === Some(Json.obj("jurors" -> 3, "perFile" -> 2, "atSetup" -> true,
          "settings" -> Json.obj("rates" -> Json.obj("to" -> "Yes/No")))))
    }

    "log the distribution once, by who pressed Distribute, with the jurors and the jurors per file, no setting changed" in {
      val (contest, jurors, admin) = setUp()
      val service = TestRoundServices.roundService()
      val r = service.submit(newRound(contest, "R"), jurors.map(_.getId), None, review = true).round.getId
      val started = service.distributeReviewed(r, Some(admin.getId))
      val logged = entries(round(r))
      (started must beAnInstanceOf[RoundService.ReviewDistribution.Started]) and
        (logged.map(e => (e.kind, e.actorId, path(e))) === Seq((ContestChangeJdbc.RoundChanged, admin.getId, "jurors"),
          (ContestChangeJdbc.RoundChanged, admin.getId, "distribution_end"))) and
        (changed(logged.head) must beEmpty) and
        (distributed(logged.head) === Some(Json.obj("jurors" -> 3, "perFile" -> 0, "atSetup" -> true,
          "settings" -> Json.obj("rates" -> Json.obj("to" -> "Yes/No"))))) and
        (views.RoundChangeText.headKey(logged.head) === "round.change.distributed") and
        // the rating kept is stated as chosen
        (views.RoundChangeText.items(logged.head).map(i => (i.field, i.from, i.to)) ===
          Seq(("jurors", None, "3"), ("distribution", None, "each.file.to.all.jurors"), ("rates", None, "rating.yes.no")))
    }

    "log the rating chosen at setup in that one entry, read as chosen (no placeholder → rating)" in {
      val (contest, jurors, admin) = setUp()
      val service = TestRoundServices.roundService()
      val r = service.submit(newRound(contest, "R"), Nil, None, review = true).round.getId
      val started = service.distributeReviewed(r, Some(admin.getId), jurors = Some(jurors.map(_.getId)),
        rates = Some(Round.ratesById(20)))
      val logged = entries(round(r))
      (started must beAnInstanceOf[RoundService.ReviewDistribution.Started]) and (round(r).rates.id === 20) and
        (logged.map(e => (e.kind, path(e))) === Seq((ContestChangeJdbc.RoundChanged, "jurors"),
          (ContestChangeJdbc.RoundChanged, "distribution_end"))) and
        // stored whole, from and to, for the record
        (changed(logged.head) === Map("rates" -> (JsString("Yes/No"), JsString("1-20 rating")))) and
        // a rating's settings stated too, kept ones included: its file score and, without criteria, its worst mark
        (views.RoundChangeText.items(logged.head).map(i => (i.field, i.from, i.to)) ===
          Seq(("jurors", None, "3"), ("distribution", None, "each.file.to.all.jurors"), ("rates", None, "1-x.rating"),
            ("averageRule", None, "rated"), ("worstMark", None, "no")))
    }

    "state the rating kept at the first Distribute; pressed again after its job was cancelled, read a change from it" in {
      val (contest, jurors, admin) = setUp()
      // its jobs queued, never run (a scheduler not started): the first distribute is cancelled as the job page does
      val handler = TestRoundServices.handler()
      val scheduler = new services.jobs.JobScheduler(Seq(handler),
        services.jobs.JobScheduler.Settings(mode = services.jobs.JobScheduler.Mode.Background))
      val service = new RoundService(Round, scheduler, handler)
      val r = TestRoundServices.roundService().submit(newRound(contest, "R"), jurors.map(_.getId), None, review = true).round.getId
      val first = service.distributeReviewed(r, Some(admin.getId))
      val firstJob = first match { case RoundService.ReviewDistribution.Started(job) => Some(job.id); case _ => None }
      val cancelled = firstJob.flatMap(id => scheduler.cancel(id, Some(admin.getId)))
      val second = service.distributeReviewed(r, Some(admin.getId), rates = Some(Round.ratesById(20)), distribution = Some(2))
      val logged = entries(round(r))
      def line(c: ContestChange) = views.RoundChangeText.items(c).map(i => (i.field, i.from, i.to))
      (cancelled.map(_.status) must beSome(services.jobs.JobStatus.Cancelled)) and
        (second must beAnInstanceOf[RoundService.ReviewDistribution.Started]) and
        // the first distribute's cancel between them (its end, by who pressed Cancel)
        (logged.map(path) === Seq("jurors", "distribution_end", "jurors")) and
        // first: the kept Yes/No stated as chosen
        (line(logged.head) === Seq(("jurors", None, "3"), ("distribution", None, "each.file.to.all.jurors"),
          ("rates", None, "rating.yes.no"))) and
        // then: a change from it, after the line that stated it
        (distributed(logged(2)) === Some(Json.obj("jurors" -> 3, "perFile" -> 2, "atSetup" -> false))) and
        (line(logged(2)) === Seq(("jurors", None, "3"), ("distribution", Some("each.file.to.all.jurors"), "2"),
          ("rates", Some("rating.yes.no"), "1-x.rating")))
    }

    "write nothing and change nothing when refused: the jury changed since the page was shown, the rating changed" in {
      val (contest, jurors, admin) = setUp()
      val service = TestRoundServices.roundService()
      val r = service.submit(newRound(contest, "R"), jurors.map(_.getId), None, review = true).round.getId
      val juryChanged = service.distributeReviewed(r, Some(admin.getId), jurors = Some(jurors.take(2).map(_.getId)),
        shownJury = Some("stale"), rates = Some(Round.ratesById(5)), distribution = Some(1))
      val ratingChanged = service.distributeReviewed(r, Some(admin.getId), shownRating = Some("stale"),
        rates = Some(Round.ratesById(5)), distribution = Some(1))
      val after = round(r)
      (juryChanged must beLike { case RoundService.ReviewDistribution.Refused(key, _) => key === "round.review.distribute.jurors.changed" }) and
        (ratingChanged must beLike { case RoundService.ReviewDistribution.Refused(key, _) => key === "round.review.rating.changed" }) and
        (entries(after) must beEmpty) and (after.inReview must beTrue) and (after.rates.id === 1) and
        (after.distribution === 0) and (User.distributionJurors(r).size === 3) and
        (services.jobs.JobJdbc.latestBySubjects(services.distribution.RoundDistributionHandler.Kind,
          services.distribution.RoundDistributionHandler.SubjectType, Seq(r)).get(r)
          .exists(j => services.distribution.RoundDistributionHandler.distributeMode(j)) must beFalse)
    }
  }

  "the contest's change log" should {

    "take the latest of its own entries and of its rounds' each up to the limit, merged newest first, once each" in {
      val (contest, _, admin) = setUp()
      val ids = DB.localTx { implicit s =>
        (1 to 60).flatMap { i =>
          Seq(ContestChangeJdbc.create(Some(contest.getId), None, admin.getId, ContestChangeJdbc.Identity) -> false,
            ContestChangeJdbc.create(Some(contest.getId), None, admin.getId, ContestChangeJdbc.RoundChanged,
              detail = play.api.libs.json.Json.obj("round" -> 1, "number" -> 1)) -> true)
        } ++ (1 to 5).map(_ => ContestChangeJdbc.create(Some(contest.getId), None, admin.getId,
          ContestChangeJdbc.RoundChanged, detail = play.api.libs.json.Json.obj("round" -> 1, "number" -> 1)) -> true)
      }
      val log = ContestChangeJdbc.changeLog(contest.getId, 50)
      val (rounds, own) = ids.partition(_._2)
      (log.map(_.id) === log.map(_.id).distinct) and
        (log.map(_.id) === log.map(_.id).sorted.reverse) and
        (log.map(_.id).toSet === (own.map(_._1).sorted.takeRight(50) ++ rounds.map(_._1).sorted.takeRight(50)).toSet) and
        (log.count(_.kind == ContestChangeJdbc.Identity) === 50)
    }
  }

  "the cut picker's basis" should {

    "be found however many entries of the jury's changes followed it (no window of the latest entries)" in {
      val (contest, jurors, admin) = setUp()
      val r = roundDao.create(Round(None, 1, Some("R"), contest.getId))
      val basis = Json.obj("how" -> "list", "chosen" -> 5)
      DB.localTx { implicit s =>
        ContestChangeJdbc.create(Some(contest.getId), None, admin.getId, ContestChangeJdbc.RoundChanged,
          detail = RoundChanges.detail(r, RoundChanges.Path.Edit, Seq(("topImages", JsNull, JsNumber(5)))) ++
            Json.obj(RoundChanges.TopImagesBasis -> basis))
        (1 to 60).foreach { i =>
          RoundChanges.event(r, Some(admin.getId), if (i % 2 == 0) RoundChanges.Path.JurorPause else RoundChanges.Path.JurorResume,
            RoundChanges.jury(jurors.head.getId))
        }
        // another round's basis, later: not this round's
        val other = Round.create(Round(None, 2, Some("Q"), contest.getId))
        ContestChangeJdbc.create(Some(contest.getId), None, admin.getId, ContestChangeJdbc.RoundChanged,
          detail = RoundChanges.detail(other, RoundChanges.Path.Edit, Nil) ++
            Json.obj(RoundChanges.TopImagesBasis -> Json.obj("how" -> "list", "chosen" -> 9)))
      }
      (ContestChangeJdbc.findByRound(contest.getId, r.getId, 50)
        .exists(c => (c.detail \ RoundChanges.TopImagesBasis).isDefined) must beFalse) and
        (ContestChangeJdbc.latestTopImagesBasis(contest.getId, r.getId) must beSome(basis))
    }
  }

  "a long text value" should {

    "be compared whole: a change past the stored length is logged, its lengths and hashes telling the two apart" in {
      val (contest, _, admin) = setUp()
      val r = roundDao.create(Round(None, 1, Some("R"), contest.getId))
      val long = (1 to 80).map(i => s"14-101-$i").mkString(",") // over 200 code points
      def setMonuments(value: String, by: Option[Long]): Unit = DB.localTx { implicit s =>
        Round.lock(Seq(r.getId))
        RoundChanges.logged(r.getId, by, ContestChangeJdbc.RoundChanged, RoundChanges.Path.Edit) {
          sql"UPDATE round SET monuments = $value WHERE id = ${r.getId}".update(): Unit
        }
      }
      setMonuments(long, None)
      setMonuments(long.dropRight(1) + "9", Some(admin.getId))
      val logged = entries(r)
      val monuments = logged.headOption.map(e => (e.detail \ "changed" \ "monuments").as[JsObject])
      def text(key: String) = monuments.flatMap(m => (m \ key).asOpt[String])
      (long.length must beGreaterThan(RoundChanges.MaxValueLength)) and (logged.size === 1) and
        (text("from") === text("to")) and (text("from").map(t => t.codePointCount(0, t.length)) ===
          Some(RoundChanges.MaxValueLength)) and
        (monuments.flatMap(m => (m \ "fromLength").asOpt[Int]) === Some(long.length)) and
        (text("fromHash") must not(beEqualTo(text("toHash")))) and (text("fromHash").map(_.length) === Some(8))
    }

    "be cut at a code point, never inside an emoji" in {
      val emoji = new String(Character.toChars(0x1F600))
      val text = "a" * 198 + emoji * 3
      (RoundChanges.cut(text, RoundChanges.MaxValueLength) === "a" * 198 + emoji + "…") and
        (RoundChanges.cut("short", RoundChanges.MaxValueLength) === "short")
    }
  }

  "a start or a stop" should {

    "be logged for an account that doesn't judge the round, once per change; a juror's stays a juror's entry" in {
      val (contest, jurors, admin) = setUp()
      val r = roundDao.create(Round(None, 1, Some("R"), contest.getId, active = true))
      r.addUsers(Seq(RoundUser(r.getId, jurors.head.getId, "jury", active = true)))
      Round.setActiveGuarded(r.getId, active = false, Some(admin.getId))
      Round.setActiveGuarded(r.getId, active = false, Some(admin.getId))
      Round.setActiveGuarded(r.getId, active = true, None)
      Round.setActiveGuarded(r.getId, active = false, Some(jurors.head.getId))
      Round.setActiveGuarded(r.getId, active = true, Some(admin.getId))
      val logged = entries(r)
      val all = ContestChangeJdbc.findByRound(r.contestId, r.getId, 50).reverse.map(_.kind)
      (logged.map(e => (e.actorId, path(e))) === Seq(admin.getId -> "stop", admin.getId -> "start")) and
        (changed(logged.head).get("active") === Some(JsBoolean(true) -> JsBoolean(false))) and
        (changed(logged.head).keySet === Set("active", "status")) and
        (changed(logged(1)).get("active") === Some(JsBoolean(false) -> JsBoolean(true))) and
        (all === Seq(ContestChangeJdbc.RoundChanged, ContestChangeJdbc.RoundJurorStopped, ContestChangeJdbc.RoundChanged))
    }
  }
}
