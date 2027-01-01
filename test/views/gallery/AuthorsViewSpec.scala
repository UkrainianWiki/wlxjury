package views
package gallery

import controllers.AuthorsPage
import controllers.AuthorsPage.{Column, Sort}
import controllers.{RoundList, routes}
import db.scalikejdbc.AuthorStats.Row
import db.scalikejdbc.{Round, User}
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.i18n.Messages.{UrlMessageSource, parse}
import play.api.i18n.{DefaultMessagesApi, Lang, Messages, MessagesImpl}
import play.api.mvc.{Flash, Request}
import testkit.AppSpec
import ua.org.wikimedia.wlx.jury.ContestJury

import java.nio.file.Paths
import scala.jdk.CollectionConverters._

/** The authors list's table (authors.scala.html) drawn from an [[AuthorsPage]] value: its heads
  * the page's columns, each sorting by it; its cells' counts with their shares, the approval
  * rate and the average in the language's number format, a dash for none; the summary; the
  * authors' links for values stored as wiki markup. No database or Play app: the page model's
  * rules are [[controllers.contest.AuthorsPageSpec]]'s.
  */
class AuthorsViewSpec extends AppSpec {

  private lazy val api = new DefaultMessagesApi(Seq("en", "uk").map { l =>
    l -> (parse(UrlMessageSource(Paths.get(s"conf/messages.$l").toUri.toURL), s"messages.$l") match {
      case Right(m)    => m
      case Left(error) => throw error
    })
  }.toMap)

  private val Petro = "Петро Грушко"
  private val contest = ContestJury(Some(1), "WLM", 2026, "Ukraine", None)
  private val organizer = User("Org", "org@example.org", id = Some(2), roles = Set("organizer"), contestId = Some(1))
  private val binary = Round(Some(11), 1, Some("Yes-no"), contestId = 1, active = true)
  private val rated = Round(Some(12), 2, Some("Stars"), contestId = 1, rates = Round.ratesById(5), active = true)

  private val contestRows = Seq(Row(Some("Ivan"), 2), Row(Some("ivan"), 1), Row(Some("Iván"), 1),
    Row(Some("O'Brien"), 1), Row(Some(Petro), 1))

  private val binaryRows = Seq(
    Row(Some("Ivan"), 1, approved = 1, yes = 1, no = 2, rated = 1, worst = 1),
    Row(Some("ivan"), 1, rejectedByAll = 1, no = 1, rated = 1, worst = 1),
    Row(Some("Iván"), 1, notVoted = 1)
  )

  private val ratedRows = Seq(
    Row(Some("Ivan"), 1, rated = 1, average = Some(3.0)),
    Row(Some(Petro), 1, rated = 1, worst = 1, average = Some(0.0)),
    Row(Some("ivan"), 1)
  )

  private def page(rows: Seq[Row], round: Option[Round] = None, sort: Sort = Sort.Default, withoutAuthor: Int = 0) =
    AuthorsPage(contest, round, Seq(binary, rated), rows, withoutAuthor, sort)

  private def render(page: AuthorsPage, lang: String = "en"): Document = {
    implicit val request: Request[_] = LargeViewRenders.request("/contest/1/authors")
    implicit val flash: Flash = Flash()
    implicit val messages: Messages = MessagesImpl(Lang(lang), api)
    Jsoup.parse(contentAsString(views.html.authors(organizer, page)))
  }

  private def heads(doc: Document): Seq[String] = doc.select("#authors-table th").asScala.map(_.text).toSeq

  /** The rows: author -> its cells' texts from the files' count on. */
  private def rows(doc: Document): Seq[(String, Seq[String])] =
    doc.select("#authors-table tbody tr").asScala.toSeq.map { tr =>
      val cells = tr.select("td").asScala.toSeq.map { td =>
        val c = td.clone(); c.select("a.author-commons").remove(); c.text.trim
      }
      (cells(1), cells.drop(2))
    }

  /** The authors' links: (name, its files' URL, its Commons URL; "" without one). */
  private def authorLinks(doc: Document): Seq[(String, String, String)] =
    doc.select(".author-links").asScala.toSeq.map { e =>
      val name = e.selectFirst("a.author-round-files, a.author-files")
      (name.text, name.attr("href"), Option(e.selectFirst("a.author-commons")).fold("")(_.attr("href")))
    }

  private def filesUrl(author: String) = routes.GalleryController.contestFiles(1, author = Some(author)).url

  "the authors table" should {

    "head the page's columns, the sorted one marked and each linking its toggle" in {
      val contestPage = page(contestRows, sort = Sort(Column.Name, descending = false))
      val doc = render(contestPage)
      val links = doc.select("#authors-table th a").asScala.toSeq
      (heads(doc) === Seq("N", "Author", "Files")) and
        (links.map(_.attr("data-sort")) === contestPage.columns.map(_.param)) and
        (links.map(_.attr("href")) === contestPage.columns.map(contestPage.sortUrl)) and
        (doc.selectFirst("th[aria-sort]").text === "Author") and
        (doc.selectFirst("th[aria-sort]").attr("aria-sort") === "ascending") and
        (heads(render(page(binaryRows, Some(binary)))) ===
          Seq("N", "Author", "Files", "Approved", "Rejected by all", "Not voted yet", "Approval rate")) and
        (heads(render(page(ratedRows, Some(rated)))) === Seq("N", "Author", "Files", "Rated", "✗ (worst mark)",
          "Average")) and
        (heads(render(page(ratedRows.map(_.copy(worst = 0)), Some(rated)))) ===
          Seq("N", "Author", "Files", "Rated", "Average"))
    }

    "write a yes/no round's outcomes with their shares and the approval rate, a dash without one" in {
      val doc = render(page(binaryRows, Some(binary)))
      (rows(doc) === Seq(
        "Ivan" -> Seq("1", "1 (100.0%)", "0 (0.0%)", "0 (0.0%)", "33.3%"),
        "ivan" -> Seq("1", "0 (0.0%)", "1 (100.0%)", "0 (0.0%)", "0.0%"),
        "Iván" -> Seq("1", "0 (0.0%)", "0 (0.0%)", "1 (100.0%)", "—"))) and
        (doc.selectFirst(
          "#authors-summary").text === "Round “Yes-no”: 3 authors, 3 files; most by one author: 1 (33.3%)") and
        (doc.select("#authors-votes-note").size === 1) and (doc.select("#authors-rated-note").size === 0)
    }

    "write a rated round's rated files and ✗ with their shares and the average in stars, a dash without one" in {
      val doc = render(page(ratedRows, Some(rated)))
      (rows(doc) === Seq(
        "Ivan" -> Seq("1", "1 (100.0%)", "0 (0.0%)", "3.00"),
        Petro -> Seq("1", "1 (100.0%)", "1 (100.0%)", "0.00"),
        "ivan" -> Seq("1", "0 (0.0%)", "0 (0.0%)", "—"))) and
        (doc.select("#authors-rated-note").size === 1) and (doc.select("#authors-votes-note").size === 0)
    }

    "write shares and rates in the language's number format" in {
      val uk = render(page(binaryRows, Some(binary)), "uk")
      (render(page(contestRows, withoutAuthor = 1), "uk").selectFirst("#authors-summary").text must endWith(
        "2 (28,6%)")) and
        (rows(uk).head._2 === Seq("1", "1 (100,0%)", "0 (0,0%)", "0 (0,0%)", "33,3%"))
    }

    "sum up the contest's authors and files, with those without an author" in {
      val doc = render(page(contestRows, withoutAuthor = 1))
      (doc.selectFirst("#authors-summary").text === "Contest: 5 authors, 7 files; most by one author: 2 (28.6%)") and
        (doc.selectFirst("#authors-without").text === "Files without a stored author: 1") and
        (rows(doc).map { case (a, cells) => a -> cells.head } ===
          Seq("Ivan" -> "2", "ivan" -> "1", "Iván" -> "1", "O'Brien" -> "1", Petro -> "1")) and
        (authorLinks(doc) must contain((Petro, filesUrl(Petro), WikiLinks.commonsUserUrl(Petro))))
    }

    "name a value still stored as wiki markup as it shows, linking its files as stored; a credit template without a Commons link" in {
      val doc = render(page(
        Seq(Row(Some("Ivan"), 2), Row(Some("[[User:Ivan|Ivan K]]"), 1),
          Row(Some("{{SergiyBobokPhotos}}"), 1)),
        withoutAuthor = 2))
      val links = authorLinks(doc)
      (doc.selectFirst("#authors-summary").text === "Contest: 2 authors, 6 files; most by one author: 2 (33.3%)") and
        (links must contain(
          ("Ivan", filesUrl("[[User:Ivan|Ivan K]]"), "https://commons.wikimedia.org/wiki/User:Ivan"))) and
        (links must contain(("SergiyBobokPhotos", filesUrl("{{SergiyBobokPhotos}}"), "")))
    }

    "link a round's author to the round's list with them, a round still being distributed to the contest files page" in {
      def nameLinks(
          round: Round) = render(page(binaryRows, Some(round))).select(".author-links").asScala.toSeq.map { e =>
        val name = e.selectFirst("a.author-round-files, a.author-files")
        (name.text, name.className, name.attr("href"))
      }
      val roundList = RoundList(binary, 0).withAuthor(Some("Ivan")).pageUrl(1)
      (nameLinks(binary).head === (("Ivan", "author-round-files", roundList))) and
        (nameLinks(binary.copy(distributing = true)).head === (("Ivan", "author-files", filesUrl("Ivan")))) and
        (nameLinks(binary.copy(distributing = true)).size === 3)
    }

    "say there are no authors, with no table" in {
      val doc = render(page(Nil, withoutAuthor = 2))
      (doc.select("#authors-none").size === 1) and (doc.select("#authors-table").size === 0) and
        (doc.selectFirst("#authors-without").text === "Files without a stored author: 2")
    }
  }
}
