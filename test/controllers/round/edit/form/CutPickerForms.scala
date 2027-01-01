package controllers
package round.edit.form

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import play.api.test.Helpers._
import scalikejdbc.{AutoSession, DBSession}
import testkit.AppRequests
import testkit.AppRequests.route
import testkit.TestData
import testkit.{RoundFormSource, RoundPhaseFixtures}
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

import java.util.UUID
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The contest, the requests and the page readers of [[CutPickerFormSpec]] and [[CutPickerFormReadSpec]]. */
private[form] object CutPickerForms extends TestDb with RoundPhaseFixtures {

  // the fixture's reads, as the specs' bases' session (testkit.DbSpec)
  private implicit val s: DBSession = AutoSession

  /** What [[setUp]] built: the contest, its rated round `prev`, and the phase contest's accounts. */
  final case class Cut(contest: ContestJury, prev: Round, accounts: PhaseContest) {
    def admin: String = accounts.admin.email
    def organizer: String = accounts.organizer.email
    def juror1: String = accounts.jurors.head.email
    def otherAdmin: String = accounts.otherAdmin.email
  }

  /** The page id of the contest's file `n`, as [[RoundPhaseFixtures.phaseContest]] numbers them. */
  def pageId(contest: ContestJury, n: Long): Long = 1000L * contest.getId + n

  /** A contest with files 1–8, a stopped rated 1–10 round of three jurors whose averages are 9, 8,
    * 8, 8, 7, 6, 6, 5 (ties at places 2–4 and 6–7), an organizer, an admin, and another contest's
    * admin. The valid values are 1, 4, 5, 7 and 8.
    */
  def setUp(): Cut = {
    val c = phaseContest(smallFiles = 0, jurors = 3, adminJuror = false, root = false,
      other = Some("WLE" -> "Ukraine"))
    val (contest, jurors) = (c.contest, c.jurors)
    val prev =
      TestData.insertRound(Round(None, 1, Some("Rated"), contest.getId, rates = Round.ratesById(10), active = false))
    TestData.addRoundUsers(prev, jurors.map(u => RoundUser(prev.getId, u.getId, "jury", active = true)))
    for ((n, rate) <- Seq(1L -> 9, 2L -> 8, 3L -> 8, 4L -> 8, 5L -> 7, 6L -> 6, 7L -> 6, 8L -> 5); j <- jurors)
      TestData.insertVote(pageId(contest, n), rate, j.getId, prev.getId)
    Cut(contestDao.findById(contest.getId).get, roundDao.findById(prev.getId).get, c)
  }

  val Valid = Seq("1", "4", "5", "7", "8")

  def request(method: String, email: String, path: String, body: Seq[(String, String)]) =
    FakeRequest(method, path).withFormUrlEncodedBody(RoundFormSource.withSource(body): _*).withSession(
      Secured.UserName -> email).withCSRFToken

  def post(app: Application, email: String, path: String, body: (String, String)*)(
      implicit requests: AppRequests): Future[Result] =
    route(app, request(POST, email, path, body)).get

  /** The cut list, as cut-list.js asks for it (a script request). */
  def preview(app: Application, email: String, body: (String, String)*)(
      implicit requests: AppRequests): Future[Result] =
    route(app,
      FakeRequest(POST, CutList).withFormUrlEncodedBody(RoundFormSource.withSource(body): _*).withSession(
        Secured.UserName -> email)
        .withHeaders("X-Requested-With" -> "XMLHttpRequest").withCSRFToken)
      .get

  val CutList = "/admin/rounds/cut-list"

  def save(app: Application, email: String, body: (String, String)*)(implicit requests: AppRequests): Future[Result] =
    post(app, email, "/admin/rounds/save", body: _*)

  def newRound(contest: ContestJury, prev: Round, extra: (String, String)*): Seq[(String, String)] = {
    val base = Seq("number" -> "0", "name" -> "Final", "contest" -> contest.getId.toString, "roles" -> "jury",
      "rates" -> "1", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all",
      "submitToken" -> UUID.randomUUID().toString, "previousRound[0]" -> prev.getId.toString)
    base.filterNot(f => extra.exists(_._1 == f._1)) ++ extra
  }

  def doc(result: Future[Result]): Document = Jsoup.parse(contentAsString(result))

  def options(page: Document): Seq[String] =
    page.select("select#topImages option").asScala.toSeq.map(_.attr("value"))

  def selected(page: Document): Seq[String] =
    page.select("select#topImages option[selected]").asScala.toSeq.map(_.attr("value"))

  /** The control's cuts (its options with a value), by N. */
  def cuts(page: Document): Seq[String] = options(page).filter(_.nonEmpty).sortBy(_.toInt)

  def saved(contest: ContestJury, prev: Round): Round =
    Round.findByContest(contest.getId).find(_.id != prev.id).get

  /** [[CutPickerFormReadSpec]]'s fixture: [[setUp]]'s contest and its rated round `prev`, with what its examples
    * read besides.
    */
  final case class ReadFixture(cut: Cut, binary: Round, elsewhere: Round, stored: Round, both: Round) {
    def contest: ContestJury = cut.contest
    def prev: Round = cut.prev
  }

  /** [[setUp]], and: a yes/no round 2 without votes (`binary`); another contest's round after `prev` (`elsewhere`);
    * two started rounds 2 "Old" after `prev`, one with a stored N of 3 (inside a tie, `stored`), one with an N of 5
    * and a threshold of 7.5 (`both`); and 20 files more in `prev`, each juror's 4 for 9 to 18 and 2 for 19 to 28
    * (places 9 to 28).
    */
  def buildRead(): ReadFixture = {
    val cut = setUp()
    val (contest, prev) = (cut.contest, cut.prev)
    val binary =
      TestData.insertRound(Round(None, 2, Some("Yes/no"), contest.getId, rates = Round.binaryRound, active = false))
    val third = TestData.insertContest("WLM", 2027, "Ukraine")
    val elsewhere = TestData.insertRound(Round(None, 1, Some("Elsewhere"), third.getId, rates = Round.ratesById(10),
      previous = Some(prev.getId.toString)))
    val stored = TestData.insertRound(Round(None, 2, Some("Old"), contest.getId, rates = Round.ratesById(10),
      active = true, previous = Some(prev.getId.toString), topImages = Some(3)))
    val both = TestData.insertRound(Round(None, 2, Some("Old"), contest.getId, rates = Round.ratesById(10),
      active = true, previous = Some(prev.getId.toString), topImages = Some(5),
      prevMinAvgRate = Some(BigDecimal("7.5"))))
    val more = (9L to 28L).map(i =>
      i -> Image(pageId(contest, i), s"File:More$i.jpg", None, None, 3000, 2000, Some(s"80-361-00$i")))
    TestData.insertImages(more.map(_._2))
    val jurors = User.findByContest(contest.getId).filter(_.roles.contains("jury"))
    for ((i, img) <- more; j <- jurors) TestData.insertVote(img.pageId, if (i <= 18) 4 else 2, j.getId, prev.getId)
    ReadFixture(cut, binary, elsewhere, stored, both)
  }
}
