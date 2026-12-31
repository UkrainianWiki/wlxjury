package views
package gallery

import controllers.{GalleryView, RoundList}
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.specs2.mutable.Specification
import play.api.i18n.Messages
import play.api.mvc.Request
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.ExamplesAtOnce
import ua.org.wikimedia.wlx.jury.{CriteriaResults, Image, ImageWithRating, ThumbSizes, Vote}

import scala.jdk.CollectionConverters._

/** The shared tile (snippets/galleryTile, galleryTiles; the own-gallery plan §3.1–§3.4, §6 "GalleryTileViewSpec"): a
  * link to the file's large view holding its image, its ratio class and box, a `srcset` of proxy URLs (a wide file),
  * lazy past the first rows; the by-rate caption beside the link with the options' stars and tally; the cut divider after its
  * file; no style attribute and no id equal to a page id; a title stays text.
  */
class GalleryTileViewSpec extends Specification with ExamplesAtOnce {

  override protected def parallelReason: String =
    "renders templates of fixed values: no app, no database; its examples share nothing"

  private val juror = LargeViewRenders.juror
  private val rated = LargeViewRenders.ratedRound
  private implicit val messages: Messages =
    LargeViewRenders.messages(FakeRequest("GET", "/").withCSRFToken.asInstanceOf[Request[_]])

  private def file(pageId: Long, width: Int = 4000, height: Int = 3000, title: String = "", rate: Int = 3) = {
    val name = if (title.nonEmpty) title else s"Image $pageId.jpg"
    ImageWithRating(
      Image(pageId = pageId, title = s"File:$name",
        url = Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/${name.replace(' ', '_')}"),
        width = width, height = height),
      votes = Seq(Vote(pageId, juror.getId, rated.getId, rate)))
  }

  private val list = RoundList(rated, juror.getId, view = GalleryView.ByRate)
  private val own = TileOptions.byRate(juror, list)
  private val readOnly = TileOptions(None, tally = false)

  private def render(files: Seq[ImageWithRating], list: RoundList = list, options: TileOptions = own,
      ranks: Seq[String] = Nil, criteria: CriteriaResults = CriteriaResults.empty,
      counts: Map[Long, Int] = Map.empty, cut: Option[(Int, String)] = None): (String, Document) = {
    val html = views.html.snippets.galleryTiles(files, list, options, ranks, criteria, counts, cut).body
    (html, Jsoup.parseBodyFragment(html))
  }

  "a tile" should {
    "hold its image in a link to the file's large view, its caption beside the link" in {
      val (_, doc) = render(Seq(file(201)))
      val tile = doc.selectFirst("div.wlx-tiles > div.wlx-tile")
      val link = tile.selectFirst("> a.wlx-tile-link")
      (link.attr("href") === list.largeUrl(201)) and (link.select("img").size === 1) and
        (link.select(".rank-line").size === 0) and (tile.select("> .rank-line").size === 1) and
        (tile.attr("data-page-id") === "201") and (tile.attr("data-file-anchor") === "201")
    }

    "have its list name the last-viewed mark's label (file-anchor.js), as text" in {
      val (_, doc) = render(Seq(file(201)))
      doc.selectFirst("div.wlx-tiles").attr("data-last-viewed-text") === "last.viewed" // the key: the stub messages
    }

    "have its ratio class, its row box, sizes and decoding" in {
      val (_, doc) = render(Seq(file(201)))
      val img = doc.selectFirst(".wlx-tile img")
      (doc.selectFirst(".wlx-tile").classNames.asScala must contain("wlx-r-130", "wlx-cap-5")) and
        (img.attr("width") === "267") and (img.attr("height") === "200") and (img.attr("sizes") === "329px") and
        (img.attr("decoding") === "async")
    }

    "list only this server's proxy URLs, at the contest's scheme" in {
      def srcset(sizes: ThumbSizes) =
        render(Seq(file(201)), list.copy(thumbSizes = sizes))._2.selectFirst(".wlx-tile img").attr("srcset")
      (srcset(ThumbSizes.Legacy) must beMatching(raw"(/wikipedia/commons/thumb/[^ ]+ \d+w(, )?)+")) and
        (srcset(ThumbSizes.Legacy).split(", ").map(_.split(' ')(1)).toSeq === Seq("333w", "500w", "666w")) and
        (srcset(ThumbSizes.Standard).split(", ").map(_.split(' ')(1)).toSeq === Seq("250w", "330w", "500w", "960w"))
    }

    "give a file deleted on Commons the legacy widths in a standard contest" in {
      val (_, doc) = render(Seq(file(201)), list.copy(thumbSizes = ThumbSizes.Standard, deleted = Set(201L)))
      doc.selectFirst(".wlx-tile img").attr("srcset").split(", ").map(_.split(' ')(1)).toSeq ===
        Seq("333w", "500w", "666w")
    }

    "load the first 8 tiles at once, the rest lazily" in {
      val (_, doc) = render((201L to 210L).map(file(_)))
      doc.select(".wlx-tile img").asScala.map(_.attr("loading")).toSeq === Seq.fill(8)("") ++ Seq("lazy", "lazy")
    }

    "show a file less than 247 px high at its own size" in {
      val (_, doc) = render(Seq(file(201, 300, 150)))
      val img = doc.selectFirst(".wlx-tile img")
      (doc.selectFirst(".wlx-tile").hasClass("wlx-tile-small") must beTrue) and (img.attr("width") === "300") and
        (img.attr("height") === "150")
    }

    "keep a title with markup characters as text, escaped once" in {
      val title = """A <b>"bold"</b> & 'odd'.jpg"""
      val (html, doc) = render(Seq(file(201, title = title)))
      (doc.selectFirst(".wlx-tile img").attr("alt") === s"File:$title") and (doc.select(
        ".wlx-tile-link b").size === 0) and
        (html must not(contain("&amp;amp;")))
    }

    "say a video is one in its alt, with its mark in the link" in {
      val (_, doc) = render(Seq(file(205, 1920, 1080, title = "Video 205.webm")))
      (doc.selectFirst(".wlx-tile img").attr("alt") === "video: File:Video 205.webm") and
        (doc.select(".wlx-tile-link > .wlx-video-mark").size === 1)
    }

    "have no style attribute and no id equal to a page id" in {
      val files = (201L to 204L).map(file(_))
      val (_, doc) = render(files, ranks = Seq("1", "2", "3", "4"), cut = Some(1 -> "top 2"))
      (doc.select("[style]").size === 0) and
        (doc.select("[id]").asScala.map(_.id).toSet.intersect(files.map(_.pageId.toString).toSet) must beEmpty)
    }
  }

  "the caption" should {
    "carry the viewer's own stars to rate with, as the by-rate list did" in {
      val (_, doc) = render(Seq(file(201, rate = 4)))
      val stars = doc.selectFirst(".wlx-tile > .rank-line .wlx-byrate-stars")
      (stars.attr("data-round-id") === rated.getId.toString) and (stars.attr("data-page-id") === "201") and
        (stars.attr("data-rate") === "4") and (doc.select(".wlx-tile .wlx-rate-text").text === "4")
    }

    "have read-only stars without the option" in {
      val (_, doc) = render(Seq(file(201, rate = 4)), options = readOnly)
      (doc.select(".wlx-byrate-stars").size === 0) and (doc.select(".wlx-tile .rate-stars i.wlx-star").size === 5)
    }

    "show the rank in a ranked list" in {
      render(Seq(file(201), file(202)), ranks = Seq("1", "2-3"))._2.select(".rank-line > b").asScala.map(_.text)
        .toSeq === Seq("1.", "2-3.")
    }

    "show all the jurors' tally on a binary round's list of them" in {
      val binary = LargeViewRenders.binaryRound
      val grouped = ImageWithRating(Image(pageId = 301L, title = "File:Binary.jpg"),
        votes = Seq(Vote(301L, 0, 0, 1)), countFromDb = 3, approvalsFromDb = Some(2), rejectionsFromDb = Some(1))
      val (_, doc) =
        render(Seq(grouped), RoundList(binary, 0, view = GalleryView.ByRate), TileOptions(None, tally = true))
      (doc.select(".wlx-tile > .rank-line .wlx-tile-chips .wlx-approvals").size === 1) and
        (doc.selectFirst(".wlx-tile").hasClass("wlx-cap-0") must beTrue)
    }

    "link the comments' chip to the large view at the comments, outside the image's link" in {
      val (_, doc) = render(Seq(file(201)), counts = Map(201L -> 2))
      val chip = doc.selectFirst(".wlx-tile > .rank-line a.wlx-chip-comments")
      (chip.attr("href") === list.largeUrl(201) + "#comments") and (doc.select(".wlx-tile-link a").size === 0)
    }
  }

  "the cut divider" should {
    "follow the file it is after, a line of its own scrolled to by #cut" in {
      val (_, doc) = render((201L to 204L).map(file(_)), cut = Some(1 -> "top 2"))
      val tiles = doc.selectFirst(".wlx-tiles").children.asScala.toSeq
      (tiles.map(t => if (t.hasClass("wlx-cut-divider")) "cut" else t.attr("data-page-id")) ===
        Seq("201", "202", "cut", "203", "204")) and
        (doc.selectFirst(".wlx-cut-divider").attr("data-file-anchor") === "cut")
    }
  }
}
