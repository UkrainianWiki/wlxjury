package views
package gallery

import controllers.Pager
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.i18n.Messages
import testkit.AppSpec

import scala.jdk.CollectionConverters._

/** The pager as the navbar shows it (pagerNav.scala.html, its links pageLinks.scala.html),
  * rendered from [[Pager]] values: the items shown ("16–30 of 40"), the first, previous, next
  * and last page links (disabled where there is no page to go to), the page box (its URL with
  * `{page}`, its `max` and its width by the last page's digits, a class), and nothing for a list of one
  * page. The model's arithmetic is [[controllers.gallery.PagerSpec]]'s; a page that uses the pager checks
  * only that it passes its own count, page and URLs (GalleryOrderSpec, ContestFilesPageSpec).
  * No database or Play app.
  */
class PagerNavViewSpec extends AppSpec {

  // the English texts of conf/messages.en: "{0}–{1} of {2}", "First page", ...
  private implicit val messages: Messages = LargeViewRenders.realMessages

  /** A juror's gallery's page URLs: the order in the query string. */
  private def gallery(p: Int) = s"/gallery/round/7/user/3/page/$p?sort=file"

  /** The contest files page's: page 1 without the parameter, other filters after it. */
  private def contestFiles(p: Int) =
    if (p == 1) "/contest/7/files?region=07" else s"/contest/7/files?page=$p&region=07"

  private def nav(pager: Pager, pageUrl: Int => String = gallery): Document =
    Jsoup.parseBodyFragment(views.html.pagerNav(pager, pageUrl).body)

  /** The page links by their rel: first, prev, next, last -> href. */
  private def links(doc: Document): Map[String, String] =
    doc.select("#pagenav a[rel]").asScala.map(a => a.attr("rel") -> a.attr("href")).toMap

  /** The titles of the links shown disabled: no page to go to. */
  private def disabled(doc: Document): Seq[String] =
    doc.select("#pagenav [aria-disabled=true]").asScala.map(_.attr("title")).toSeq

  private def range(doc: Document): String = doc.selectFirst("#pagenav button[data-bs-toggle=dropdown]").text

  private def box(doc: Document) = doc.selectFirst("#pagenav form[data-page-url]")

  private def pageInput(doc: Document) = box(doc).selectFirst("input[name=page]")

  "the pager" should {

    "on the first page: the items shown, the next and the last page, the first and the previous disabled" in {
      val doc = nav(Pager(page = 1, count = 20))
      (range(doc) === "1–15 of 20") and
        (links(doc) === Map("next" -> gallery(2), "last" -> gallery(2))) and
        (disabled(doc) === Seq("First page", "Previous page"))
    }

    "on a middle page: all four links" in {
      val doc = nav(Pager(page = 2, count = 40))
      (range(doc) === "16–30 of 40") and
        (links(doc) === Map("first" -> gallery(1), "prev" -> gallery(1), "next" -> gallery(3),
          "last" -> gallery(3))) and
        (disabled(doc) must beEmpty)
    }

    "on the last page, part full: its items, the first and the previous page, the next and the last disabled" in {
      val doc = nav(Pager(page = 2, count = 20))
      (range(doc) === "16–20 of 20") and
        (links(doc) === Map("first" -> gallery(1), "prev" -> gallery(1))) and
        (disabled(doc) === Seq("Next page", "Last page"))
    }

    "have a page box that goes to a page by its number (pager-jump.js)" in {
      val doc = nav(Pager(page = 1, count = 20))
      val input = pageInput(doc)
      (box(doc).attr("data-page-url") === "/gallery/round/7/user/3/page/{page}?sort=file") and
        (box(doc).attr("action") === gallery(1)) and
        (input.attr("min") === "1") and (input.attr("max") === "2") and (input.attr("value") === "1") and
        // as wide as the last page's one digit (main.css's pager-digits-1), by a class, never a style attribute
        (input.hasClass("pager-digits-1") must beTrue) and (doc.select("[style]").size === 0) and
        (doc.select("#pagenav form label").text must contain("of 2"))
    }

    "size the page box by the last page's digits: 381 pages, three" in {
      val doc = nav(Pager(page = 4, count = 5712))
      (range(doc) === "46–60 of 5712") and
        (pageInput(doc).attr("max") === "381") and (pageInput(doc).attr("value") === "4") and
        (pageInput(doc).hasClass("pager-digits-3") must beTrue) and (doc.select("[style]").size === 0)
    }

    "size the page box for seven digits at most: 10,000,000 pages, eight digits" in {
      val doc = nav(Pager(page = 1, count = 150000000))
      (pageInput(doc).attr("max") === "10000000") and (pageInput(doc).hasClass("pager-digits-7") must beTrue)
    }

    "keep a list's query string in its links and its page box, page 1 as the list names it" in {
      val doc = nav(Pager(page = 2, count = 40), contestFiles)
      (links(doc) === Map("first" -> "/contest/7/files?region=07", "prev" -> "/contest/7/files?region=07",
        "next" -> "/contest/7/files?page=3&region=07", "last" -> "/contest/7/files?page=3&region=07")) and
        (box(doc).attr("data-page-url") === "/contest/7/files?page={page}&region=07") and
        (box(doc).attr("action") === "/contest/7/files?page=2&region=07")
    }

    "show nothing for one page, an empty list, or a list shown whole (page 0)" in {
      def empty(pager: Pager) = nav(pager).body.children.size === 0
      empty(Pager(page = 1, count = 15)) and empty(Pager(page = 1, count = 0)) and empty(Pager(page = 0, count = 40))
    }

    "be in the navbar as an item of its own, the links of a list beside its table under their own id" in {
      val own = Jsoup.parseBodyFragment(
        views.html.pageLinks(Pager(page = 1, count = 20), gallery, id = "disqualified-pager").body
      )
      (nav(Pager(page = 1, count = 20)).select("li.nav-item > ul#pagenav").size === 1) and
        (own.select("ul#disqualified-pager a[rel=next]").attr("href") === gallery(2)) and
        (own.select("#pagenav").size === 0)
    }
  }
}
