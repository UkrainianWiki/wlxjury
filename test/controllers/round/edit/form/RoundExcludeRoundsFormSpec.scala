package controllers
package round.edit.form

import db.scalikejdbc.TestDb
import db.scalikejdbc.{Round, RoundImageJdbc, User, VoteJdbc}
import org.jsoup.Jsoup
import play.api.libs.json.Json
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc.DB
import services.distribution.RoundDistributionHandler
import services.jobs.{JobJdbc, NewJob}
import testkit.TestData
import testkit.TestData.{addToContestCategory, newFiles}
import testkit.{RoundFormSource, ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

import java.util.UUID
import java.util.{List => JList}
import scala.jdk.CollectionConverters._

/** The round form's "Leave out files that are in round(s)" (V95): the contest's other rounds offered,
  * with its help; saved with a new round and filling it without their files; shown, selected and
  * disabled, on the round's form; refused with the form's error for another contest's round, a value
  * that is no round and the round itself.
  */
class RoundExcludeRoundsFormSpec extends ScopedAppDbSpec {

  /** A contest with an admin, two jurors, four images and two rounds: Round 1 of all four, Round 2
    * of the first two; and another contest's round; the four images last.
    */
  private def fixture(): (ContestJury, User, Seq[Long], Round, Round, Round, Seq[Image]) = {
    val contest = TestData.insertContest("WLE", 2024, "Ukraine")
    TestDb.setSource(contest.getId, Some("Category:WLE images"))
    val admin = TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = contest.id))
    val jurors = (1 to 2).map(i =>
      TestData.createAccount(
        User(s"Juror $i", Unique.email(s"juror$i"), None, Set("jury"), contestId = contest.id)).getId)
    val images = newFiles(4)(i => s"12-345-$i")
    addToContestCategory(contest.getId, images)
    val first = TestData.insertRound(Round(None, 1, Some("Round 1"), contest.getId, active = true))
    val second = TestData.insertRound(Round(None, 2, Some("Round 2"), contest.getId, active = true))
    for (img <- images; juror <- jurors) TestData.insertVote(img.pageId, rate = 0, juryId = juror, roundId = first.getId)
    for (img <- images.take(2); juror <- jurors)
      TestData.insertVote(img.pageId, rate = 0, juryId = juror, roundId = second.getId)
    val other =
      TestData.insertRound(Round(None, 1, Some("Elsewhere"), TestData.insertContest("WLM", 2024, "Ukraine").getId))
    (contest, admin, jurors, first, second, other, images)
  }

  private def get(url: String, user: User) =
    FakeRequest(GET, url).withSession(Secured.UserName -> user.email).withCSRFToken

  private def save(contestId: Long, jurors: Seq[Long], user: User, extra: Seq[(String, String)]) =
    FakeRequest(POST, "/admin/rounds/save")
      .withSession(Secured.UserName -> user.email)
      .withFormUrlEncodedBody(RoundFormSource.withSource(
        Seq("number" -> "0", "name" -> "Round 3", "contest" -> contestId.toString, "roles" -> "jury",
          "distributeAfter" -> "true", "distribution" -> "1", "rates" -> "1", "minMpx" -> "", "minSize" -> "",
          "mediaType" -> "all",
          "submitToken" -> UUID.randomUUID().toString).filterNot(f => extra.exists(_._1 == f._1)) ++ extra ++
          jurors.zipWithIndex.map { case (id, i) => s"jurors[$i]" -> id.toString }): _*)
      .withCSRFToken

  /** The select's options (value, text), the selected values, and whether it is disabled. */
  private def select(html: String) = {
    val doc = Jsoup.parse(html)
    val select = doc.selectFirst("select#excludeRounds")
    val options = select.select("option").asScala.toSeq
    (options.map(o => o.attr("value") -> o.text), options.filter(_.hasAttr("selected")).map(_.attr("value")),
      select.hasAttr("disabled"), doc)
  }

  "the round form's rounds to leave out" should {

    "offer the contest's rounds on a new round's form, with the help, none selected" in {
      testDbApp { implicit app =>
        val (contest, admin, _, first, second, _, _) = fixture()
        val (options, selected, disabled, doc) =
          select(contentAsString(route(app, get(s"/admin/rounds/new?contestId=${contest.getId}", admin)).get))
        (options === Seq(first.getId.toString -> "Round 1", second.getId.toString -> "Round 2")) and
          (selected must beEmpty) and (disabled must beFalse) and
          (doc.text must contain("Leave out files that are in round(s)")) and
          (doc.text must contain("whatever its votes there")) and
          (doc.select("select#excludeRounds[name=excludeRounds[]][multiple]").size === 1)
      }
    }

    "save them with a new round, which gets the previous round's files that aren't in them" in {
      testDbApp { implicit app =>
        val (contest, admin, jurors, first, second, _, images) = fixture()
        val result = route(app,
          save(contest.getId, jurors, admin,
            Seq("previousRound[]" -> first.getId.toString, "excludeRounds[]" -> second.getId.toString)))
          .get
        val (saved, error) = (status(result), flash(result).get("error"))
        val created = roundDao.findByContest(contest.getId).find(_.name.contains("Round 3"))
        (saved must_== SEE_OTHER) and (error must beNone) and
          (created.map(_.excludeRounds) must beSome(Seq(second.getId))) and
          // held in review (the new-round form, 2026-11-16): its files chosen, none given out yet
          (created.map(r =>
            RoundImageJdbc.byRound(r.getId).filter(_.status == RoundImageJdbc.Status.In).map(_.pageId).toSet) ===
            Some(images.drop(2).map(_.pageId).toSet))
      }
    }

    "show a round's stored ones selected, disabled, without the round itself" in {
      testDbApp { implicit app =>
        val (contest, admin, jurors, first, second, _, _) = fixture()
        status(route(app,
          save(contest.getId, jurors, admin,
            Seq("previousRound[]" -> first.getId.toString, "excludeRounds[]" -> second.getId.toString)))
          .get)
        val round = roundDao.findByContest(contest.getId).find(_.name.contains("Round 3")).get
        // distributed from its jurors form: a round held in review has its filters editable (re-apply)
        status(route(app,
          FakeRequest(POST, s"/admin/rounds/${round.getId}/distribute")
            .withSession(Secured.UserName -> admin.email)
            .withFormUrlEncodedBody(Seq("jurorsShown" -> "true", "distribution" -> "1") ++
              jurors.zipWithIndex.map { case (id, i) => s"jurors[$i]" -> id.toString }: _*)
            .withCSRFToken)
          .get) must_== SEE_OTHER
        // given out: Which files its own form (task B5), the rounds it leaves out selected, the round itself not offered
        val doc = Jsoup.parse(contentAsString(route(app, get(s"/admin/rounds/${round.getId}/rules", admin)).get))
        val select = doc.select("#round-rules-files form#round-form select#excludeRounds")
        (select.size === 1) and
          (select.select("option[selected]").asScala.map(_.attr("value")).toSeq === Seq(second.getId.toString)) and
          (select.select(s"option[value=${round.getId}]").size === 0)
      }
    }

    "be kept by an edit of the round, which posts none (the select disabled)" in {
      testDbApp { implicit app =>
        val (contest, admin, jurors, first, second, _, _) = fixture()
        status(route(app,
          save(contest.getId, jurors, admin,
            Seq("previousRound[]" -> first.getId.toString, "excludeRounds[]" -> second.getId.toString)))
          .get)
        val round = roundDao.findByContest(contest.getId).find(_.name.contains("Round 3")).get
        val edited = route(app,
          save(contest.getId, User.findRoundJurors(round.getId).map(_.getId), admin,
            Seq("id" -> round.getId.toString, "number" -> round.number.toString, "name" -> "Round 3 renamed")))
          .get
        (status(edited) must_== SEE_OTHER) and
          (roundDao.findById(round.getId).map(r => (r.name, r.excludeRounds)) ===
            Some((Some("Round 3 renamed"), Seq(second.getId))))
      }
    }

    "refuse a previous round of the new round, and a round still being distributed, with their messages" in {
      testDbApp { implicit app =>
        val (contest, admin, jurors, first, second, _, _) = fixture()
        def text(extra: Seq[(String, String)]) = {
          val result = route(app, save(contest.getId, jurors, admin, extra)).get
          (status(result), Jsoup.parse(contentAsString(result)).text)
        }
        val (overlapStatus, overlap) =
          text(Seq("previousRound[]" -> first.getId.toString, "excludeRounds[]" -> first.getId.toString))
        TestData.setRoundColumns(second.getId, "distributing" -> true)
        val (busyStatus, busy) =
          text(Seq("previousRound[]" -> first.getId.toString, "excludeRounds[]" -> second.getId.toString))
        (overlapStatus must_== BAD_REQUEST) and
          (overlap must contain("A round to leave out can't also be a previous round of this round")) and
          (busyStatus must_== BAD_REQUEST) and
          (busy must contain(
            "Round “Round 2”, to leave out, is still being distributed, or its distribution failed")) and
          (roundDao.findByContest(contest.getId).map(_.name.get) === Seq("Round 1", "Round 2"))
      }
    }

    "refuse \"Distribute new files\" of a round while a round leaving out its files is being distributed" in {
      testDbApp { implicit app =>
        val (contest, admin, jurors, first, second, _, _) = fixture()
        status(route(app,
          save(contest.getId, jurors, admin,
            Seq("previousRound[]" -> first.getId.toString, "excludeRounds[]" -> second.getId.toString)))
          .get)
        val round3 = roundDao.findByContest(contest.getId).find(_.name.contains("Round 3")).get
        // Round 3's distribution queued again (a "Distribute new files" another instance runs)
        val key = RoundDistributionHandler.dedupeKey(round3.getId)
        DB.localTx(implicit s =>
          JobJdbc.insert(
            NewJob(
              kind = RoundDistributionHandler.Kind, contestId = contest.id,
              subjectType = Some("round"),
              subjectId = round3.id, dedupeKey = Some(key),
              params = Json.obj("roundId" -> round3.getId)),
            owner = None))
        val before = VoteJdbc.byRound(second.getId).size
        val result = route(app,
          save(contest.getId, jurors, admin,
            Seq("id" -> second.getId.toString, "number" -> second.number.toString, "name" -> "Round 2",
              "newImages" -> "true")))
          .get
        (status(result) must_== BAD_REQUEST) and
          (Jsoup.parse(contentAsString(result)).text must contain(
            "Round “Round 3”, which leaves out this round's files, is still being filled. Distribute again when it has finished.")) and
          (VoteJdbc.byRound(second.getId).size === before) and
          (JobJdbc.activeByDedupeKey(
            RoundDistributionHandler.dedupeKey(second.getId)) must beNone)
      }
    }

    "refuse another contest's round and a value that is no round, keeping the form, creating nothing" in {
      testDbApp { implicit app =>
        val (contest, admin, jurors, first, _, other, _) = fixture()
        def refused(value: String) = {
          val result = route(app,
            save(contest.getId, jurors, admin,
              Seq("previousRound[]" -> first.getId.toString, "excludeRounds[]" -> value)))
            .get
          (status(result) must_== BAD_REQUEST) and
            (Jsoup.parse(contentAsString(result)).text must contain(
              "The rounds to leave out must be other rounds of this contest."))
        }
        // 999999: a round id the database never assigns (generated ids start at 1,000,000, testing practices §2.1a)
        refused(other.getId.toString) and refused("abc") and refused("999999") and
          (roundDao.findByContest(contest.getId).map(_.name.get) === Seq("Round 1", "Round 2"))
      }
    }

    "refuse the round itself on its form: File rules' Which files of a round given out, posted to the preview (task B5)" in {
      testDbApp { implicit app =>
        val (_, admin, _, _, second, _, _) = fixture()
        val result = route(app,
          FakeRequest(POST, s"/admin/rounds/${second.getId}/source/preview")
            .withSession(Secured.UserName -> admin.email)
            .withFormUrlEncodedBody("sourceMode" -> "all", "sourceControlsShown" -> "true", "minMpx" -> "No",
              "minSize" -> "No",
              "mediaType" -> "all", "sourcePreview" -> "true", "excludeRounds[]" -> second.getId.toString)
            .withCSRFToken)
          .get
        val page = Jsoup.parse(contentAsString(result))
        (status(result) must_== BAD_REQUEST) and
          (page.text must contain("A round can't leave out its own files.")) and
          // a form-level error, in Which files' summary linked to the rounds to leave out (RoundFormErrors), on the page
          (page.select("#round-rules-files #round-form-errors li a").eachAttr("href") ===
            JList.of("#excludeRounds_field")) and
          (page.select("#round-rules-files #excludeRounds_field").size === 1) and
          (roundDao.findById(second.getId).map(_.excludeRounds) must beSome(Seq.empty[Long]))
      }
    }

    "round-trip through the form: filled as stored, bound back, each once, in their order" in {
      val round = new Round(id = None, number = 3, name = Some("R"), contestId = 1, excludeRounds = Seq(5L, 2L))
      val filled = EditRound.editRoundForm.fill(EditRound(round, Seq(1L), None))
      (filled.data.filter(_._1.startsWith("excludeRounds")) ===
        Map("excludeRounds[0]" -> "5", "excludeRounds[1]" -> "2")) and
        (EditRound.excludeRoundIdsOf(Seq("5", " 2 ", "5", "", "x")) === Seq(5L, 2L, -1L))
    }
  }
}
