package views
package gallery

import controllers.{GalleryView, ListOrder, Pager, RateDistribution, RoundList}
import db.scalikejdbc.{Round, User}
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}
import play.api.i18n.Messages
import play.api.mvc.{Flash, Request, RequestHeader}
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.AppSpec
import ua.org.wikimedia.wlx.jury.{ImageWithRating, Vote}

import java.time.ZonedDateTime
import scala.jdk.CollectionConverters._

/** A binary round's gallery on the shared tile (gallery.scala.html, snippets/tileOverlay and tileChips; the own-gallery
  * plan's G-3, §3.1, §3.9): the juror's own ✓ and ✗ only in their own list of an active round, buttons pressed for the
  * file's vote and described by its title; one juror's vote read-only as a chip, or all the jurors' tally; the comments'
  * chip; a vote's time in an order by it; no unitegallery, no stars (Q21), no title as markup; the tile's least width
  * (views.TileOptions.overlayClass). Whose votes a page may show at all is the controller's (`OwnVotesSpec`,
  * `ViewAsSpec`); this is what the page draws of the list it is given.
  */
class BinaryTileViewSpec extends AppSpec {

  private val juror = LargeViewRenders.juror
  private val organizer: User = LargeViewRenders.organizer
  private val round = LargeViewRenders.binaryRound

  private implicit val request: RequestHeader = FakeRequest("GET", "/gallery/round/1/user/1/page/1").withCSRFToken
  private implicit val flash: Flash = Flash()
  private implicit val messages: Messages = LargeViewRenders.messages(request.asInstanceOf[Request[_]])

  private val votedAt = ZonedDateTime.parse("2026-11-12T14:05:00Z")

  /** Four files: selected (with a vote time), rejected (without one), unrated, selected (with one). */
  private val files: Seq[ImageWithRating] =
    LargeViewRenders.files(rated = Map(0 -> 1, 1 -> -1, 3 -> 1)).take(4).zipWithIndex.map { case (f, i) =>
      f.copy(votes = f.votes.map(v => v.copy(votedAt = Option.when(i == 0 || i == 3)(votedAt))))
    }

  private def page(user: User = juror, asUserId: Long = juror.getId, shown: Seq[ImageWithRating] = files,
      r: Round = round, order: ListOrder = ListOrder.FileOrder,
      comments: Map[Long, Int] = Map.empty): (String, Document) = {
    val html = contentAsString(views.html.gallery(user, RoundList(r, asUserId, order = order, view = GalleryView.Gallery),
      shown, Pager(1, shown.size), Nil, None, new RateDistribution(Map.empty), commentCounts = comments))
    (html, Jsoup.parse(html))
  }

  /** The tiles of a binary round's gallery of `asUserId`'s votes as `user` sees them, as the page draws them
    * (gallery.scala.html's loop), without the page around them: a page as an organiser reads the database for its bar.
    */
  private def tilesAs(user: User, asUserId: Long, shown: Seq[ImageWithRating] = files,
      order: ListOrder = ListOrder.FileOrder, comments: Map[Long, Int] = Map.empty): Document = {
    val list = RoundList(round, asUserId, order = order, view = GalleryView.Gallery)
    val options = TileOptions.binary(user, list)
    val html = shown.zipWithIndex.map { case (f, i) =>
      val n = comments.getOrElse(f.pageId, 0)
      views.html.snippets.galleryTile(TileFile.ofBinary(f, list, options, n), i)(
        views.html.snippets.tileOverlay(f, list, options, n)).body
    }.mkString
    Jsoup.parseBodyFragment(s"""<div id="gallery-tiles">$html</div>""")
  }

  private def tiles(doc: Document): Seq[Element] = doc.select("#gallery-tiles > div.wlx-tile").asScala.toSeq

  /** Each tile's vote chip: "✓", "✗", or "" for none; with its time's datetime after a space. */
  private def voteChips(doc: Document): Seq[String] = tiles(doc).map { t =>
    Option(t.selectFirst("> .wlx-tile-foot > .wlx-tile-chips > .wlx-chip-vote")).fold("") { c =>
      val mark = if (c.select("i.bi-check-lg").size == 1) "✓" else if (c.select("i.bi-x-lg").size == 1) "✗" else "?"
      mark + Option(c.selectFirst(".visually-hidden time")).fold("")(" " + _.attr("datetime"))
    }
  }

  "a juror's own gallery of an active binary round" should {
    "give each tile its ✓ and ✗, pressed for the file's vote, beside the image's link" in {
      val (_, doc) = page()
      val groups = tiles(doc).map(_.selectFirst("> .wlx-tile-votes"))
      (groups.map(g => (g.attr("data-round-id"), g.attr("data-page-id"), g.attr("data-rate"))) ===
        Seq(("1", "101", "1"), ("1", "102", "-1"), ("1", "103", "0"), ("1", "104", "1"))) and
        (groups.map(_.select("> button[type=button][data-vote]").asScala.map(b =>
          (b.attr("data-vote"), b.attr("aria-label"), b.attr("aria-pressed"))).toSeq) === Seq(
          Seq(("1", "selected", "true"), ("-1", "rejected", "false")),
          Seq(("1", "selected", "false"), ("-1", "rejected", "true")),
          Seq(("1", "selected", "false"), ("-1", "rejected", "false")),
          Seq(("1", "selected", "true"), ("-1", "rejected", "false")))) and
        (doc.select(".wlx-tile-link button, .wlx-tile-link .wlx-chip").size === 0)
    }

    "describe each button by the file's title, hidden so it is said once" in {
      val (_, doc) = page()
      forall(tiles(doc).zip(files)) { case (tile, file) =>
        val buttons = tile.select("button[data-vote]").asScala
        val target = doc.getElementById(buttons.head.attr("aria-describedby"))
        (buttons.map(_.attr("aria-describedby")).distinct.size === 1) and (target must not(beNull)) and
          (target.hasAttr("hidden") must beTrue) and (target.text === file.title) and
          (target.id must not(be_==(file.pageId.toString)))
      }
    }

    "show the stored vote as its chip, none unrated, and load the votes' script with its texts and template" in {
      val (_, doc) = page()
      val holder = doc.selectFirst(".wlx-gallery[data-csrf-token]")
      (voteChips(doc) === Seq("✓", "✗", "", "✓")) and
        (holder must not(beNull)) and (holder.attr("data-vote-selected") === "selected") and
        (doc.select("template#wlx-chip-vote-template").size === 1) and
        (doc.select("script[src*=tile-votes.js]").size === 1) and
        (doc.select("script[src*=vote-errors.js]").size === 1) and
        (doc.select("#gallery-tiles").first.hasAttr("data-vote-times") must beFalse)
    }

    "show the vote's time in its chip in an order by vote time, and say the time follows a vote" in {
      val (_, doc) = page(order = ListOrder.LatestVote)
      (voteChips(doc) === Seq("✓ 2026-11-12T14:05:00Z", "✗", "", "✓ 2026-11-12T14:05:00Z")) and
        (doc.selectFirst("#gallery-tiles").attr("data-vote-times") === "true")
    }
  }

  "a gallery where the viewer doesn't vote" should {
    "show one juror's votes to an organiser read-only: chips, no buttons" in {
      val doc = tilesAs(organizer, juror.getId)
      (voteChips(doc) === Seq("✓", "✗", "", "✓")) and (doc.select(".wlx-tile-votes, button").size === 0)
    }

    "show the juror's own votes read-only in a round not active, without the votes' script, texts and template" in {
      val (_, doc) = page(r = round.copy(active = false))
      (voteChips(doc) === Seq("✓", "✗", "", "✓")) and (doc.select(".wlx-tile-votes, button[data-vote]").size === 0) and
        (doc.select("template#wlx-chip-vote-template, script[src*=tile-votes.js], .wlx-gallery[data-csrf-token]")
          .size === 0)
    }

    "show one juror's vote times to an organiser in an order by vote time" in {
      val doc = tilesAs(organizer, juror.getId, order = ListOrder.OldestVote)
      voteChips(doc) === Seq("✓ 2026-11-12T14:05:00Z", "✗", "", "✓ 2026-11-12T14:05:00Z")
    }

    "show all the jurors' tally on each tile, and no one juror's vote" in {
      // as the grouped query of all the jurors' votes has them
      val grouped = files.take(2).zipWithIndex.map { case (f, i) =>
        f.copy(votes = Seq(Vote(f.pageId, 0, 1, 0)), approvalsFromDb = Some(3 - i), rejectionsFromDb = Some(i + 1))
      }
      val doc = tilesAs(organizer, 0, shown = grouped)
      val tallies = tiles(doc).map(_.select("> .wlx-tile-foot > .wlx-tile-chips > .wlx-chip-tally"))
      (tallies.map(_.size) === Seq(1, 1)) and
        (tallies.map(t => (t.select(".wlx-tally-approvals").text, t.select(".wlx-tally-rejections").text)) ===
          Seq(("3", "1"), ("2", "2"))) and
        (voteChips(doc) === Seq("", "")) and (doc.select(".wlx-tile-votes").size === 0)
    }
  }

  "a binary tile's comments" should {
    "be its last chip, a link to its large view at the comments, outside the image's link" in {
      val (_, doc) = page(comments = Map(101L -> 2, 103L -> 1))
      val list = RoundList(round, juror.getId, order = ListOrder.FileOrder, view = GalleryView.Gallery)
      val rows = tiles(doc).map(_.select("> .wlx-tile-foot > .wlx-tile-chips > *").asScala.map(_.className).toSeq)
      (rows.map(_.map(_.split(" ").find(_.startsWith("wlx-chip-")).getOrElse(""))) ===
        Seq(Seq("wlx-chip-vote", "wlx-chip-comments"), Seq("wlx-chip-vote"), Seq("wlx-chip-comments"),
          Seq("wlx-chip-vote"))) and
        (doc.select("a.wlx-chip-comments").asScala.map(_.attr("href")) ===
          Seq(list.largeUrl(101) + "#comments", list.largeUrl(103) + "#comments"))
    }
  }

  "a binary round's gallery page" should {
    "draw the shared tiles, without unitegallery and without stars" in {
      val (html, doc) = page()
      (tiles(doc).size === 4) and (doc.select("#gallery").size === 0) and
        (doc.select("script[src*=gallery-tiles.js]").size === 1) and
        (html must not(contain("unitegallery"))) and (html must not(contain("gallery-init.js"))) and
        (html must not(contain("jquery.raty.js"))) and (doc.select(".wlx-tile-stars, .wlx-byrate-stars").size === 0)
    }

    "keep a title with markup characters as text, escaped once" in {
      val title = """File:A & <i>b</i> "c" 'd'.jpg"""
      val (_, doc) = page(shown = files.take(1).map(f => f.copy(image = f.image.copy(title = title))))
      val tile = tiles(doc).head
      (tile.select("img").attr("alt") === title) and (tile.select("span[hidden]").text === title) and
        (tile.select("i").asScala.forall(_.hasClass("bi")) must beTrue)
    }

    "have its tiles' list name the last-viewed mark's label (file-anchor.js)" in {
      val (_, doc) = page()
      doc.selectFirst("#gallery-tiles").attr("data-last-viewed-text") === "last.viewed" // the key: the stub messages
    }

    "have no style attribute and no id equal to a page id" in {
      val (_, doc) = page(comments = Map(101L -> 1))
      (doc.select("#gallery-tiles [style]").size === 0) and
        (files.map(f => doc.getElementById(f.pageId.toString)).forall(_ == null) must beTrue)
    }

    "give each tile its overlay's least width" in {
      val (_, own) = page(comments = Map(101L -> 2))
      val (_, byTime) = page(order = ListOrder.LatestVote, comments = Map(101L -> 2))
      def classes(doc: Document) = tiles(doc).map(_.classNames.asScala.filter(_.startsWith("wlx-")).toSet -- Set(
        "wlx-tile", "wlx-tile-small") -- tiles(doc).flatMap(_.classNames.asScala.filter(_.startsWith("wlx-r-"))))
      (classes(own) === Seq.fill(4)(Set("wlx-tile-over", "wlx-over-5"))) and
        (classes(byTime) === Seq.fill(4)(Set("wlx-tile-over", "wlx-over-11")))
    }
  }

  "a binary tile's least width" should {
    def overlay(options: TileOptions, order: ListOrder = ListOrder.FileOrder, rate: Int = 1, comments: Int = 0,
        asUserId: Long = juror.getId) =
      TileOptions.overlayClass(files.head.copy(votes = Seq(Vote(101, juror.getId, 1, rate))),
        RoundList(round, asUserId, order = order, view = GalleryView.Gallery), options, comments)
    val own = TileOptions(None, tally = false, thumbs = true)
    val readOnly = TileOptions(None, tally = false)
    val tally = TileOptions(None, tally = true)

    // the widths, rem: the row's margins .75, a gap .25, the ✓ and ✗ 4.5, a mark 1.5, a mark and a time 7.5, the tally
    // 4.5, the comments 2.5; a tile 0.30 wide at 200 px is 3.75 rem
    "hold the ✓ and ✗, or a vote's mark and the comments" in {
      (overlay(own, rate = 0) === "wlx-tile-over wlx-over-5") and // 4.5
        (overlay(readOnly, comments = 3) === "wlx-tile-over wlx-over-5") and // .75 + 1.5 + .25 + 2.5 = 5
        (overlay(readOnly) === "wlx-tile-over") and // .75 + 1.5
        (overlay(readOnly, rate = 0) === "wlx-tile-over") and // nothing
        (overlay(readOnly, rate = 0, comments = 3) === "wlx-tile-over") // .75 + 2.5
    }

    "hold the tally, and a vote's time, with the comments" in {
      (overlay(tally, asUserId = 0) === "wlx-tile-over wlx-over-8") and // .75 + 4.5
        (overlay(tally, asUserId = 0, comments = 2) === "wlx-tile-over wlx-over-8") and // .75 + 4.5 + .25 + 2.5 = 8
        (overlay(own, ListOrder.LatestVote, rate = 0) === "wlx-tile-over wlx-over-11") and // 8.25: the juror may vote
        (overlay(readOnly, ListOrder.LatestVote, rate = 0) === "wlx-tile-over") and // no vote, no time
        (overlay(own, ListOrder.LatestVote, comments = 2) === "wlx-tile-over wlx-over-11") and // 11
        (overlay(tally, asUserId = 0, comments = 2).split(" ").toSeq must not(contain(beEqualTo("wlx-over-11"))))
    }
  }
}
