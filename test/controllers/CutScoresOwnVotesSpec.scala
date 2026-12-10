package controllers

import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, Image}
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.libs.json.{JsNumber, Json}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._

import scala.concurrent.Future

/** A cut's scores are figures of its previous round's votes (the maintainer's "votes stay their own", the review of
  * #372): an admin or root who judges that previous round while it is open, and so sees only their own votes there
  * (`GalleryService.othersVotesVisible`, as the user in that round's contest), gets its cuts by N only (no score, no
  * vote filter's counts), with why, and no score in a change-log entry of how a cut was chosen; an admin who does
  * not judge it gets both, as before. Judged by the previous round, whatever round's page it is.
  */
class CutScoresOwnVotesSpec extends PlaySpecification with PlayTestDb {

  sequential

  /** A contest with files 1–8; a rated 1–10 previous round of three jurors whose averages are 9, 8, 8, 8, 7, 6, 6, 5
    * (CutPickerFormSpec's: the valid cuts 1, 4, 5, 7 and 8), stopped; an admin, and an admin who becomes one of its
    * jurors once it is open again ([[judging]]); root.
    */
  private def setUp(): (ContestJury, Round) = {
    val contest = contestDao.create(None, "WLM", 2026, "Ukraine")
    TestDb.setSource(contest.getId, Some("Category:WLM images"))
    val imgs = (1L to 8L).map(i => Image(i, s"File:Image$i.jpg", None, None, 3000, 2000, Some(s"80-361-000$i")))
    imageDao.batchInsert(imgs)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, imgs)
    def member(email: String, role: String) =
      User.create(User(email, email, None, Set(role), Some(services.PasswordHasher.default.hash("secret")), contest.id))
    val jurors = Seq("juror1", "juror2", "juror3").map(j => member(s"$j@example.com", "jury"))
    member("admin@example.com", "admin")
    member("judge@example.com", "admin")
    User.create(User("root@example.com", "root@example.com", None, Set(User.ROOT_ROLE), Some("hash"), isRoot = true))
    val prev = roundDao.create(Round(None, 1, Some("Rated"), contest.getId, rates = Round.ratesById(10), active = false))
    prev.addUsers(jurors.map(u => RoundUser(prev.getId, u.getId, "jury", active = true)))
    for ((page, rate) <- Seq(1L -> 9, 2L -> 8, 3L -> 8, 4L -> 8, 5L -> 7, 6L -> 6, 7L -> 6, 8L -> 5); j <- jurors)
      VoteJdbc.create(page, rate, j.getId, prev.getId)
    (contestDao.findById(contest.getId).get, roundDao.findById(prev.getId).get)
  }

  /** The previous round open again, the judging admin and root among its jurors (root with a juror's membership): both
    * see only their own votes there.
    */
  private def judging(contest: ContestJury, prev: Round): Unit = {
    Round.setActive(prev.getId, active = true)
    val judge = User.findByEmail("judge@example.com").head
    val root = User.findByEmail("root@example.com").head
    UserContestJdbc.createMembership(root.getId, contest.getId, User.JURY_ROLE)
    prev.addUsers(Seq(judge, root).map(u => RoundUser(prev.getId, u.getId, "jury", active = true)))
  }

  private def request(method: String, email: String, path: String, body: Seq[(String, String)], contest: ContestJury,
      headers: (String, String)*) =
    FakeRequest(method, path).withFormUrlEncodedBody(body: _*).withHeaders(headers: _*)
      .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contest.getId.toString).withCSRFToken

  /** The cut list, as cut-list.js asks for it (a script request). */
  private def cutList(app: Application, email: String, contest: ContestJury, body: Seq[(String, String)]): Future[Result] =
    route(app, request(POST, email, "/admin/rounds/cut-list", body, contest, "X-Requested-With" -> "XMLHttpRequest")).get

  private def post(app: Application, email: String, path: String, body: Seq[(String, String)], contest: ContestJury) =
    route(app, request(POST, email, path, body, contest)).get

  private def get(app: Application, email: String, path: String, contest: ContestJury): Future[Result] =
    route(app, request(GET, email, path, Nil, contest)).get

  private def newRound(contest: ContestJury, prev: Round, extra: (String, String)*): Seq[(String, String)] = {
    val base = Seq("number" -> "0", "name" -> "Final", "contest" -> contest.getId.toString, "roles" -> "jury",
      "rates" -> "1", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all",
      "submitToken" -> java.util.UUID.randomUUID().toString, "previousRound[0]" -> prev.getId.toString)
    RoundFormSource.withSource(base.filterNot(f => extra.exists(_._1 == f._1)) ++ extra)
  }

  private def doc(result: Future[Result]): Document = Jsoup.parse(contentAsString(result))

  /** A score of the previous round's files as a cut names it ("score ≥ 8"), or a vote filter's count of files. */
  private def scores(d: Document): Int =
    d.select("select#topImages option").eachText().toArray.count(_.toString.contains("score ≥")) +
      d.select("template[data-vote-filter]").size

  private val Unshown = "The cuts are listed without their scores: round 1 is open and you are one of its jurors, so " +
    "you see only your own votes there."

  /** The cuts by N only, with why, tied to the control. */
  private def byNOnly(d: Document) =
    (scores(d) === 0) and (d.select("#topImages_field").text must not(contain("≥"))) and
      (d.select("#topImages_own_votes").text === Unshown) and
      (d.select("select#topImages").attr("aria-describedby").split(" ").toSeq must contain("topImages_own_votes"))

  "the cut list of a round whose previous round is open" should {

    "list the cuts with their scores to an admin who does not judge it, by N only to an admin who does (with why) [review of #372]" in {
      testDbApp { implicit app =>
        val (contest, prev) = setUp()
        judging(contest, prev)
        val body = newRound(contest, prev, "topImages" -> "4")
        val admin = doc(cutList(app, "admin@example.com", contest, body))
        val judge = doc(cutList(app, "judge@example.com", contest, body))
        (scores(admin) must be_>(0)) and (admin.select("#topImages_own_votes").size === 0) and byNOnly(judge) and
          // the same cuts to choose from, the one held preselected
          (judge.select("select#topImages option").eachText().toArray.toSeq ===
            Seq("No top N: all matching files", "top 1", "top 4", "top 5", "top 7", "top 8")) and
          (judge.select("select#topImages option[selected]").attr("value") === "4")
      }
    }
  }

  "a save refused for its top N" should {

    "show the picker with its scores to an admin who does not judge the open previous round, not to one who does [review of #372]" in {
      testDbApp { implicit app =>
        val (contest, prev) = setUp()
        judging(contest, prev)
        val body = newRound(contest, prev, "topImages" -> "3")
        val admin = post(app, "admin@example.com", "/admin/rounds/save", body, contest)
        val judge = post(app, "judge@example.com", "/admin/rounds/save", body, contest)
        (status(admin) === BAD_REQUEST) and (status(judge) === BAD_REQUEST) and
          (scores(doc(admin)) must be_>(0)) and byNOnly(doc(judge)) and
          (doc(judge).select("#topImages_field").text must contain("N = 3 is inside a tie"))
      }
    }

    "show no score of the open previous round in a source preview's refusal of a round given out, to an admin who judges it [review of #372]" in {
      testDbApp { implicit app =>
        val (contest, prev) = setUp()
        val juror = User.findByEmail("juror1@example.com").head
        val next = services.TestRoundServices.roundService().createNewRound(Round(None, 0, Some("Next"), contest.getId,
          active = true, previous = Some(prev.getId.toString), topImages = Some(1)), Seq(juror.getId))
        judging(contest, prev)
        val body = Seq("sourceMode" -> "previous", "sourceControlsShown" -> "true", "previousRound[0]" -> prev.getId.toString,
          "topImages" -> "3", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> MediaType.All, "sourcePreview" -> "true")
        val path = s"/admin/rounds/${next.getId}/source/preview"
        val admin = post(app, "admin@example.com", path, body, contest)
        val judge = post(app, "judge@example.com", path, body, contest)
        (status(admin) === BAD_REQUEST) and (status(judge) === BAD_REQUEST) and
          (scores(doc(admin)) must be_>(0)) and byNOnly(doc(judge)) and
          (doc(judge).select("#topImages_field").text must contain("N = 3 is inside a tie"))
      }
    }
  }

  "a change-log entry of how a cut was chosen" should {

    "keep its scores from an admin and from root who judge the open previous round, on Statistics and on the contest's change log, the entry itself shown [review of #372]" in {
      testDbApp { implicit app =>
        val (contest, prev) = setUp()
        val admin = User.findByEmail("admin@example.com").head
        val juror = User.findByEmail("juror1@example.com").head
        val next = services.TestRoundServices.roundService().createNewRound(Round(None, 0, Some("Next"), contest.getId,
          active = true, previous = Some(prev.getId.toString), topImages = Some(1)), Seq(juror.getId))
        // its top N changed to 4, chosen from the candidate cuts: the reasons name scores of the previous round
        val basis = Json.obj("chosen" -> 4, "candidates" -> Seq(1, 4), "how" -> services.CutPicker.HowCandidate,
          "reasons" -> Seq(Json.obj("key" -> "top.n.reason.drop", "args" -> Seq(8.25, 7.5))), "files" -> 8)
        DB.localTx { implicit s =>
          ContestChangeJdbc.create(Some(contest.getId), None, admin.getId, ContestChangeJdbc.RoundChanged,
            detail = RoundChanges.detail(next, RoundChanges.Path.Edit, Seq(("topImages", JsNumber(1), JsNumber(4))),
              Some(basis)))
        }
        def log(email: String) = doc(get(app, email, s"/roundstat/${next.getId}", contest))
          .select("#round-setting-changes li[data-kind=round_changed]").text
        def series(email: String) = doc(get(app, email, s"/admin/contests/${contest.getId}/series", contest))
          .select("tr.contest-change[data-kind=round_changed]").text
        val rootClosed = series("root@example.com")
        judging(contest, prev)
        val (seen, judge, root) = (log("admin@example.com"), log("judge@example.com"), log("root@example.com"))
        val rootOpen = series("root@example.com")
        val Scores = "chosen from the candidate cuts: scores drop 8.25 → 7.5"
        (seen must contain(Scores)) and (rootClosed must contain(Scores)) and
          (Seq(judge, root, rootOpen) must contain(contain("chosen from the candidate cuts") and contain("4") and
            not(contain("8.25")) and not(contain("7.5"))).forall)
      }
    }
  }
}
