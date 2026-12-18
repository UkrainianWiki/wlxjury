package controllers
package contest

import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, Image, Vote}
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import play.api.test.Helpers._
import scalikejdbc._
import services.imports.DeletedFiles
import testkit.TestData

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The fixture and the page helpers of [[AuthorsSpec]] and [[AuthorsReadSpec]]. */
private[contest] object AuthorsFixture {

  final case class Fixture(contest: ContestJury, binary: Round, otherRound: Round, admin: User, organizer: User,
      juror: User, otherOrganizer: User, root: User)

  val Petro = "Петро Грушко"

  /** Contest A's category: 1 and 5 (deleted on Commons) by "Ivan", 2 by "ivan", 3 by "Iván",
    * 4 by [[Petro]] (the organizer's wiki account `петро_Грушко`, normalized: a conflict of
    * interest), 6 by nobody, 7 by "O'Brien". Its yes/no round, one juror's: 1 and 4 yes, 2 and 7
    * no, 3 and 6 a vote yet to come. Contest B has an organizer and a round of its own. On empty
    * tables.
    */
  def build(): Fixture = {
    val a = ContestJuryJdbc.create(None, "WLM", 2026, "Ukraine")
    val b = ContestJuryJdbc.create(None, "WLE", 2026, "Ukraine")
    def user(name: String, role: String, contest: Option[ContestJury], account: Option[String] = None) =
      TestData.createAccount(
        User(name, s"${name.toLowerCase}@example.com", None, Set(role), contestId = contest.flatMap(_.id),
          wikiAccount = account))
    val admin = user("Admin", "admin", Some(a))
    // the wiki account as an admin may enter it: lowercase first letter, `_` for the space
    val organizer = user("Org", "organizer", Some(a), Some("петро_Грушко"))
    val juror = user("Juror", "jury", Some(a))
    val otherOrganizer = user("OrgB", "organizer", Some(b))
    val root = user("Root", "root", None)
    val authors = Seq(1L -> Some("Ivan"), 2L -> Some("ivan"), 3L -> Some("Iván"), 4L -> Some(Petro), 5L -> Some("Ivan"),
      6L -> None, 7L -> Some("O'Brien"))
    val images = authors.map { case (id, author) => Image(id, s"File:F$id.jpg", None, None, 640, 480, author = author) }
    ImageJdbc.batchInsert(images)
    DB.localTx { implicit s =>
      val categoryId = sql"INSERT INTO category (title) VALUES ('Category:Authors')".updateAndReturnGeneratedKey()
      sql"UPDATE contest_jury SET category_id = $categoryId WHERE id = ${a.getId}".update()
      images.foreach(i =>
        sql"INSERT INTO category_members (category_id, page_id) VALUES ($categoryId, ${i.pageId})".update())
      DeletedFiles.markDeleted(Seq(5L))
    }
    val binary = Round.create(Round(None, 1, Some("Yes-no"), contestId = a.getId, active = true))
    val otherRound = Round.create(Round(None, 1, Some("B"), contestId = b.getId, active = true))
    TestData.addRoundUsers(binary, Seq(RoundUser(binary.getId, juror.getId, "jury", active = true)))
    VoteJdbc.batchInsert(Seq(1L -> 1, 2L -> -1, 3L -> 0, 4L -> 1, 6L -> 0, 7L -> -1).map { case (id, rate) =>
      Vote(images.find(_.pageId == id).get, juror, binary, rate)
    })
    Fixture(a, binary, otherRound, admin, organizer, juror, otherOrganizer, root)
  }

  def request(app: Application, viewer: User, path: String, json: Boolean = false, lang: String = "en")
      : Future[Result] =
    route(app,
      FakeRequest(GET, path)
        .withSession(Secured.UserName -> viewer.email, Secured.CurrentContestId -> viewer.contestId.fold("")(_.toString))
        .withHeaders("Accept" -> (if (json) "application/json" else "text/html"), "Accept-Language" -> lang)
        .withCSRFToken)
      .get

  def get(app: Application, viewer: User, path: String, lang: String = "en"): (Int, String) = {
    val result = request(app, viewer, path, lang = lang)
    (status(result), contentAsString(result))
  }

  def filesUrl(f: Fixture, author: Option[String] = None, deleted: Boolean = false): String =
    routes.GalleryController.contestFiles(f.contest.getId, deleted = deleted, author = author).url

  def authorsUrl(f: Fixture, round: Option[Round] = None, sort: Option[String] = None): String =
    routes.AuthorsController.list(f.contest.getId, round.flatMap(_.id), sort).url

  /** The ids of the files the page's tiles show, in order. */
  def tiles(page: String): List[Long] =
    """data-pageId="(\d+)"""".r.findAllMatchIn(page).map(_.group(1).toLong).toList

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
    (Petro, filesUrl(f, Some(Petro)), views.WikiLinks.commonsUserUrl(Petro))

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
