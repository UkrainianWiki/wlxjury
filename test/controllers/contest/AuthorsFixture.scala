package controllers
package contest

import db.scalikejdbc._
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import play.api.test.Helpers._
import scalikejdbc._
import services.imports.DeletedFiles
import testkit.AppRequests
import testkit.AppRequests.route
import testkit.{TestData, Unique}
import ua.org.wikimedia.wlx.jury.{ContestJury, Image, Vote}
import views.WikiLinks

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The fixture and the page helpers of [[AuthorsSpec]] and [[AuthorsReadSpec]]. */
private[contest] object AuthorsFixture {

  final case class Fixture(contest: ContestJury, binary: Round, otherRound: Round, admin: User, organizer: User,
      juror: User, otherOrganizer: User, root: User, pages: Seq[Long], petro: String) {

    /** The page id of file `n` (1 to 7), in the order of [[build]]'s description. */
    def p(n: Int): Long = pages(n - 1)
  }

  /** Contest A's category, files 1-7 at unique page ids in that order: 1 and 5 (deleted on
    * Commons) by "Ivan", 2 by "ivan", 3 by "Iván", 4 by [[Fixture.petro]] (`Петро Грушко <n>`, [[Unique.wikiName]]:
    * the organizer's wiki account `петро_Грушко_<n>`, normalized: a conflict of interest), 6 by nobody, 7 by
    * "O'Brien". Its yes/no
    * round, one juror's: 1 and 4 yes, 2 and 7 no, 3 and 6 a vote yet to come. Contest B has an
    * organizer and a round of its own. Beside other examples' rows: every row is the fixture's own (its
    * contests' ids, its accounts, unique page ids).
    */
  def build(): Fixture = {
    val a = TestData.insertContest("WLM", 2026, "Ukraine")
    val b = TestData.insertContest("WLE", 2026, "Ukraine")
    def user(name: String, role: String, contest: Option[ContestJury], account: Option[String] = None) =
      TestData.createAccount(
        User(name, Unique.email(name.toLowerCase), None, Set(role), contestId = contest.flatMap(_.id),
          wikiAccount = account))
    val admin = user("Admin", "admin", Some(a))
    // the wiki account as an admin may enter it: lowercase first letter, `_` for the space
    val petro = Unique.wikiName("Петро Грушко")
    val organizer = user("Org", "organizer", Some(a), Some("п" + petro.tail.replace(' ', '_')))
    val juror = user("Juror", "jury", Some(a))
    val otherOrganizer = user("OrgB", "organizer", Some(b))
    val root = user("Root", "root", None)
    val pages = Unique.pageIds(7)
    def p(n: Int) = pages(n - 1)
    val authors = Seq(p(1) -> Some("Ivan"), p(2) -> Some("ivan"), p(3) -> Some("Iván"), p(4) -> Some(petro),
      p(5) -> Some("Ivan"), p(6) -> None, p(7) -> Some("O'Brien"))
    val images = authors.map { case (id, author) => Image(id, s"File:F$id.jpg", None, None, 640, 480, author = author) }
    TestData.addContestFiles(a.getId, images)
    DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p(5))))
    val binary = TestData.insertRound(Round(None, 1, Some("Yes-no"), contestId = a.getId, active = true))
    val otherRound = TestData.insertRound(Round(None, 1, Some("B"), contestId = b.getId, active = true))
    TestData.addRoundUsers(binary, Seq(RoundUser(binary.getId, juror.getId, "jury", active = true)))
    TestData.insertVotes(Seq(p(1) -> 1, p(2) -> -1, p(3) -> 0, p(4) -> 1, p(6) -> 0, p(7) -> -1).map {
      case (id, rate) =>
        Vote(images.find(_.pageId == id).get, juror, binary, rate)
    })
    Fixture(a, binary, otherRound, admin, organizer, juror, otherOrganizer, root, pages, petro)
  }

  def request(app: Application, viewer: User, path: String, json: Boolean = false, lang: String = "en")(
      implicit requests: AppRequests)
      : Future[Result] =
    route(app,
      FakeRequest(GET, path)
        .withSession(Secured.UserName -> viewer.email,
          Secured.CurrentContestId -> viewer.contestId.fold("")(_.toString))
        .withHeaders("Accept" -> (if (json) "application/json" else "text/html"), "Accept-Language" -> lang)
        .withCSRFToken)
      .get

  def get(app: Application, viewer: User, path: String, lang: String = "en")(
      implicit requests: AppRequests): (Int, String) = {
    val result = request(app, viewer, path, lang = lang)
    (status(result), contentAsString(result))
  }

  def filesUrl(f: Fixture, author: Option[String] = None, deleted: Boolean = false): String =
    routes.GalleryController.contestFiles(f.contest.getId, deleted = deleted, author = author).url

  def authorsUrl(f: Fixture, round: Option[Round] = None, sort: Option[String] = None): String =
    routes.AuthorsController.list(f.contest.getId, round.flatMap(_.id), sort).url

  /** The ids of the files the page's tiles show, in order. */
  def tiles(page: String): List[Long] =
    """class="wlx-tile [^"]*" data-page-id="(\d+)"""".r.findAllMatchIn(page).map(
      _.group(1).toLong).toList

  /** The authors' links of a page: (name, its files' URL, its Commons URL; "" without one). The
    * name's link: the round's list with the author in a round's pages (`author-round-files`), the
    * contest files page with them elsewhere (`author-files`).
    */
  def authorLinks(page: String): Seq[(String, String, String)] =
    Jsoup.parse(page).select(".author-links").asScala.toSeq.map { e =>
      val name = e.selectFirst("a.author-round-files, a.author-files")
      (name.text, name.attr("href"), Option(e.selectFirst("a.author-commons")).fold("")(_.attr("href")))
    }

  /** The column heads of the authors list. */
  def heads(page: String): Seq[String] =
    Jsoup.parse(page).select("#authors-table th").asScala.map(_.text).toSeq

  def petroLink(f: Fixture): (String, String, String) =
    (f.petro, filesUrl(f, Some(f.petro)), WikiLinks.commonsUserUrl(f.petro))

  /** The authors list's rows: author -> its cells' texts from the files' count on. */
  def rows(page: String): Seq[(String, Seq[String])] =
    Jsoup.parse(page).select("#authors-table tbody tr").asScala.toSeq.map { tr =>
      // the author's name, without the link to their Commons page beside it
      val cells = tr.select("td").asScala.toSeq.map { td =>
        val c = td.clone(); c.select("a.author-commons").remove(); c.text.trim
      }
      (cells(1), cells.drop(2))
    }
}
