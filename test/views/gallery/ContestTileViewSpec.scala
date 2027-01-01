package views
package gallery

import controllers.ContestFilesView
import db.scalikejdbc.{CoiMembers, ImageJdbc, User}
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}
import org.specs2.mutable.Specification
import play.api.i18n.Messages
import play.twirl.api.HtmlFormat
import testkit.ExamplesAtOnce
import ua.org.wikimedia.wlx.jury.{Image, ThumbSizes}

import java.time.ZonedDateTime
import scala.jdk.CollectionConverters._

/** The shared tile of the contest's files and a round's Matching files (snippets/galleryTile with
  * [[TileFile.ofContest]]; the own-gallery plan's G-2, §3.1 and §3.4): no votes, no tally, no caption; a file deleted on
  * Commons framed, its badge linking its page there by its encoded title and "Request undeletion" linking
  * Commons:Undeletion requests, both outside the image's link, in a new tab without the opener; its image at its
  * widths on disk only; a conflict of interest's person and role as the link's title and its hidden text, as text.
  */
class ContestTileViewSpec extends Specification with ExamplesAtOnce {

  override protected def parallelReason: String =
    "renders templates of fixed values: no app, no database; its examples share nothing"

  // the English texts, which the badge, the undeletion link and the conflict's text are read by
  private implicit val messages: Messages = LargeViewRenders.realMessages

  private val view = ContestFilesView(LargeViewRenders.contest, deletedOnly = false, round = None)

  private def image(pageId: Long, name: String = "", width: Int = 4000, height: Int = 3000) = {
    val title = if (name.nonEmpty) name else s"Image $pageId.jpg"
    Image(pageId = pageId, title = s"File:$title",
      url = Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/${title.replace(' ', '_')}"), width = width,
      height = height)
  }

  private val deletedAt = Some(ZonedDateTime.parse("2026-11-01T10:00:00Z"))

  /** The tile of `file` as the contest files page draws it, in `in`'s view. */
  private def render(file: ImageJdbc.StoredFile, in: ContestFilesView = view, index: Int = 0): Element = {
    val html = views.html.snippets.galleryTile(TileFile.ofContest(file, in), index)(HtmlFormat.empty).body
    Jsoup.parseBodyFragment(html).selectFirst("div.wlx-tile")
  }

  private def srcset(tile: Element): Seq[String] =
    tile.selectFirst("img").attr("srcset").split(", ").filter(_.nonEmpty).toSeq

  "a contest file's tile" should {
    "link its large view in the page's list, with no votes, tally or caption" in {
      val tile = render(ImageJdbc.StoredFile(image(401), None))
      (tile.selectFirst("> a.wlx-tile-link").attr("href") === view.largeUrl(401)) and
        (tile.children.asScala.map(_.className).toSeq === Seq("wlx-tile-link")) and
        (tile.select("button, [data-rate], .rank-line, .wlx-tile-marks").size === 0) and
        (tile.hasClass("wlx-tile-deleted") must beFalse) and (tile.attr("data-page-id") === "401")
    }

    "take the contest's scheme" in {
      val tile = render(ImageJdbc.StoredFile(image(401), None), view.copy(thumbSizes = ThumbSizes.Standard))
      srcset(tile).map(_.split(' ')(1)) === Seq("250w", "330w", "500w", "960w")
    }
  }

  "a file deleted on Commons" should {
    val gone = ImageJdbc.StoredFile(image(402, "Gone & back? #1 \"x\".jpg"), deletedAt)

    "be framed, its badge and the undeletion link beside the image's link, never in it, each on a background of its own" in {
      val tile = render(gone)
      val marks = tile.select("> .wlx-tile-marks > a").asScala.toSeq
      // each mark lies on the image: a Bootstrap background and its text colour (text-bg-*), whatever the image's
      def background(a: Element) = a.classNames.asScala.filter(_.startsWith("text-bg-")).toSeq
      (tile.hasClass("wlx-tile-deleted") must beTrue) and (tile.select(".wlx-tile-link a").size === 0) and
        (marks.map(a => a.hasClass("badge")) === Seq(true, true)) and
        (marks.map(a => a.hasClass("wlx-deleted-label") -> a.hasClass("wlx-undelete-link")) ===
          Seq(true -> false, false -> true)) and
        (marks.map(background) === Seq(Seq("text-bg-danger"), Seq("text-bg-secondary")))
    }

    "link its page on Commons by its encoded title, and Commons:Undeletion requests, in a new tab" in {
      val marks = render(gone).select("> .wlx-tile-marks > a").asScala.toSeq
      (marks.map(_.attr("href")) === Seq(
        "https://commons.wikimedia.org/wiki/File%3AGone_%26_back%3F_%231_%22x%22.jpg",
        "https://commons.wikimedia.org/wiki/Commons:Undeletion_requests")) and
        (marks.map(m => m.attr("target") -> m.attr("rel")).distinct === Seq("_blank" -> "noopener")) and
        (marks.head.text must startWith("Deleted on Commons 2026-11-01")) and
        (marks(1).text must startWith("Request undeletion")) and
        (marks.map(_.select(".wlx-ext-tail .wlx-ext-mark[data-site=commons]").size) === Seq(1, 1))
    }

    "ask only for its widths on disk, through this server, never the file nor Wikimedia" in {
      // in a standard contest, at widths of neither scheme's set for it: those on disk
      val onDisk = view.copy(onDisk = Map(407L -> Seq(250, 333, 500)), thumbSizes = ThumbSizes.Standard)
      val tile = render(ImageJdbc.StoredFile(image(407), deletedAt), onDisk)
      val img = tile.selectFirst("img")
      // the narrowest at least as wide as it is shown (329 px) its src
      (srcset(tile).map(_.split(' ')(1)) === Seq("250w", "333w", "500w")) and
        (img.attr("src") === "/wikipedia/commons/thumb/a/ab/Image_407.jpg/333px-Image_407.jpg") and
        ((srcset(tile).map(_.split(' ')(0)) :+ img.attr("src")).filterNot(_.startsWith("/wikipedia/commons/thumb/"))
          must beEmpty) and (img.attr("sizes") === "329px")
    }

    "with none on disk, have no srcset, its box kept" in {
      val img = render(gone).selectFirst("img")
      (img.hasAttr("srcset") must beFalse) and (img.hasAttr("sizes") must beFalse) and
        (img.attr("width") === "267") and (img.attr("height") === "200")
    }
  }

  "a conflict of interest" should {
    val member = CoiMembers.Member(7L, """Board <i>x</i> & "y" 'z'""", User.BOARD_ROLE)
    val coi = view.copy(coiFiles = Some(Map(403L -> member)))

    "name its person and role, as text: hidden in the link's name, and seen under the image, hidden from screen readers" in {
      val tile = render(ImageJdbc.StoredFile(image(403), None), coi)
      val link = tile.selectFirst("> a.wlx-tile-link")
      val who = s"""Board <i>x</i> & "y" 'z' — ${messages("role." + User.BOARD_ROLE)}"""
      val seen = tile.select("> .wlx-tile-coi")
      // said once: in the name, with no title to say it again as the link's description
      (link.select("> .visually-hidden").text === s", A conflict of interest: $who") and (link.hasAttr("title") must
        beFalse) and (seen.text === who) and (seen.attr("aria-hidden") === "true") and (tile.select("i").size === 0)
    }

    "not be named on another file's tile, nor where the view has no conflicts" in {
      val other = render(ImageJdbc.StoredFile(image(404), None), coi)
      val without = render(ImageJdbc.StoredFile(image(403), None))
      (other.select(".visually-hidden, .wlx-tile-coi").size === 0) and
        (without.select(".visually-hidden, .wlx-tile-coi").size === 0)
    }
  }

  "the tiles" should {
    "have no style attribute and no id equal to a page id" in {
      val doc: Document = Jsoup.parseBodyFragment(
        Seq(ImageJdbc.StoredFile(image(405), None), ImageJdbc.StoredFile(image(406), deletedAt))
          .map(f => views.html.snippets.galleryTile(TileFile.ofContest(f, view), 0)(HtmlFormat.empty).body).mkString
      )
      (doc.select("[style]").size === 0) and
        (doc.select("[id]").asScala.map(_.id).toSet.intersect(Set("405", "406")) must beEmpty)
    }
  }
}
