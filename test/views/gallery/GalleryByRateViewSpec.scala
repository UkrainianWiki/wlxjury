package views
package gallery

import controllers.{GalleryView, Pager, RateDistribution, RoundList}
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}
import play.api.i18n.Messages
import play.api.mvc.Request
import play.api.mvc.{Flash, RequestHeader}
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import play.twirl.api.Html
import testkit.AppSpec
import ua.org.wikimedia.wlx.jury.{Image, ImageWithRating, Vote}
import views.AccessibleText.{glyphs, shown, spoken}

import scala.jdk.CollectionConverters._

/** The by-rate gallery of a rated round: each file's rank and rate in its own block inside its
  * tile, every tile inside the tiles' container, and no stray markup text (a mangled tag once left
  * `">` before each rank and closed the list after the first tile); of a binary round, its
  * approvals or a juror's votes, never stars. The juror's own list of an active rated round
  * without criteria gets stars to click (tile-votes.js) where any other has static ones.
  */
class GalleryByRateViewSpec extends AppSpec {

  private val juror = LargeViewRenders.juror
  private val round = LargeViewRenders.ratedRound

  private val files: Seq[ImageWithRating] = (0 until 4).map { i =>
    val pageId = 201L + i
    ImageWithRating(
      Image(pageId = pageId, title = s"File:Image $pageId.jpg",
        url = Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/Image_$pageId.jpg"),
        monumentId = Some(s"07-101-000$i")),
      votes = Seq(Vote(pageId, juror.getId, round.getId, i + 1))
    )
  }

  /** The files' ranks, as RoundList.ranks gives them: the last two tie. */
  private val ranks = Seq("4", "3", "1-2", "1-2")

  private implicit val request: RequestHeader = FakeRequest("GET", "/byrate/round/1/user/1/page/1").withCSRFToken
  private implicit val flash: Flash = Flash()
  private implicit val messages: Messages =
    LargeViewRenders.messages(request.asInstanceOf[Request[_]])

  private val list = RoundList(round, juror.getId, view = GalleryView.ByRate)

  private def checkTiles(html: String, count: Int) = {
    val doc = Jsoup.parse(html)
    val boxes = doc.select(".wlx-tile").asScala
    boxes must haveSize(count)
    forall(boxes) { box =>
      box.parent().hasClass("wlx-tiles") must beTrue
      box.select("div.rank-line").size() === 1
      box.select("div.rank-line b").text() must not(beEmpty[String])
    }
    // each file's rank, a range for files that tie
    doc.select("div.rank-line b").asScala.map(_.text) === Seq("4.", "3.", "1-2.", "1-2.")
    // no markup shown as text, nor control characters
    doc.body().text() must not(contain("\">"))
    html must not(contain("\u0001"))
  }

  "the by-rate gallery" should {
    "keep each tile, with its rank, inside the tiles' container" in {
      val html = contentAsString(views.html.galleryByRate(
        juror, list, files, Pager(1, files.size), Nil, None, new RateDistribution(Map.empty), ranks))
      checkTiles(html, files.size)
    }

    "load gallery-tiles.js, which greys a thumbnail that fails to load" in {
      val doc = Jsoup.parse(contentAsString(views.html.galleryByRate(
        juror, list, files, Pager(1, files.size), Nil, None, new RateDistribution(Map.empty), ranks)))
      doc.select("head script[src*=gallery-tiles.js]").size === 1
    }

    "show no rank without ranks (a rated round's gallery in file order)" in {
      val html = contentAsString(views.html.galleryByRate(
        juror, list.withView(GalleryView.Gallery), files, Pager(1, files.size), Nil, None,
        new RateDistribution(Map.empty)))
      Jsoup.parse(html).select("div.rank-line b").asScala.map(_.text).distinct === Seq("")
    }

    "show a video as its still thumbnail with a play mark, linked as an image is" in {
      val video = ImageWithRating(
        Image(pageId = 205L, title = "File:Video 205.webm",
          url = Some("https://upload.wikimedia.org/wikipedia/commons/c/cd/Video_205.webm"), width = 1920, height = 1080),
        votes = Seq(Vote(205L, juror.getId, round.getId, 5)))
      val doc = Jsoup.parse(contentAsString(views.html.galleryByRate(
        juror, list, files.take(1) :+ video, Pager(1, 2), Nil, None, new RateDistribution(Map.empty))))
      val Seq(image, tile) = doc.select(".wlx-tile > a.wlx-tile-link").asScala.toSeq
      val img = tile.selectFirst("img")
      (doc.select("video").size must_== 0) and
        (image.attr("href") must_== list.largeUrl(201L)) and
        (tile.attr("href") must_== list.largeUrl(205L)) and
        // stub messages: the key "video"
        (img.attr("alt") must_== "video: File:Video 205.webm") and
        (img.attr("src") must beMatching(
          raw"/wikipedia/commons/thumb/c/cd/Video_205\.webm/\d+px--Video_205\.webm\.jpg")) and
        (tile.select(".wlx-video-mark[aria-hidden=true] i.bi-play-fill").size must_== 1) and
        (image.select(".wlx-video-mark").size must_== 0)
    }
  }

  "a binary round's by-rate gallery" should {
    val binary = LargeViewRenders.binaryRound

    /** The by-rate page of the one file, as the juror `asUserId`'s list. */
    def page(file: ImageWithRating, asUserId: Long) =
      Jsoup.parse(contentAsString(views.html.galleryByRate(juror,
        RoundList(binary, asUserId, view = GalleryView.ByRate), Seq(file), Pager(1, 1), Nil, None,
        new RateDistribution(Map.empty))))

    /** The file's chips in its rank line under the thumbnail (the tiles' chips' row), an empty
      * element without them; the line has no stars, the result being in the chips.
      */
    def tile(file: ImageWithRating, asUserId: Long) = {
      val doc = page(file, asUserId)
      doc.select(".wlx-tile .rank-line .rate-stars").size === 0
      Option(doc.selectFirst(".wlx-tile div.rank-line > .wlx-tile-foot > .wlx-tile-chips"))
        .getOrElse(new Element("div"))
    }

    def file(rates: Int*) = ImageWithRating(Image(pageId = 301L, title = "File:Binary.jpg"),
      votes = rates.zipWithIndex.map { case (rate, i) => Vote(301L, i + 1L, binary.getId, rate) })

    "show all the jurors' approvals and rejections as a check and a cross with their numbers, the tiles' tally chip" in {
      // as the query of all the jurors' votes has them: one row per file, their rates' sum
      // (2 approvals and a rejection give 1) and the approvals and rejections counted apart
      val grouped = ImageWithRating(Image(pageId = 301L, title = "File:Binary.jpg"),
        votes = Seq(Vote(301L, 0, 0, 1)), countFromDb = 3, approvalsFromDb = Some(2),
        rejectionsFromDb = Some(1))
      val rate = tile(grouped, asUserId = 0)
      val chips = rate.children.asScala.toSeq
      (chips must haveSize(1)) and
        // a check and a cross with their numbers, no star: the only icons of the chips
        (glyphs(rate) must_== Seq("check-lg", "x-lg")) and
        (shown(rate) must_== "2 1") and
        (rate.select("button").size must_== 0) and
        // screen readers read the text in its place, the tooltip says it too (stub messages: the key)
        (spoken(rate) must_== "binary.tally") and
        (chips.head.attr("title") must_== "binary.tally") and
        (chips.map(_.outerHtml) === Seq(views.html.binaryTally(2, 1, chip = true).body.trim))
    }

    "say the approvals and rejections in words" in {
      val en = LargeViewRenders.realMessages
      (en("binary.tally", 3, 2) must_== "3 approvals, 2 rejections") and
        (en("binary.tally", 1, 0) must_== "1 approval, 0 rejections") and
        (en("binary.tally", 1200, 1) must_== "1,200 approvals, 1 rejection")
    }

    "show a juror's vote as the tiles' vote chip: a check if selected, a cross if rejected, nothing if unrated" in {
      // the tile shown (its thumbnail's link), its chips' icons and what a screen reader reads of them
      def marks(rate: Int) = {
        val r = tile(file(rate), asUserId = 1)
        (page(file(rate), asUserId = 1).select("img[alt$=Binary.jpg]").size, glyphs(r), spoken(r))
      }
      (marks(1) must_== ((1, Seq("check-lg"), "selected"))) and
        (marks(-1) must_== ((1, Seq("x-lg"), "rejected"))) and
        (marks(0) must_== ((1, Nil, ""))) and
        (tile(file(1), asUserId = 1).children.asScala.map(_.outerHtml).toSeq === Seq(
          views.html.snippets.voteChip(1).body.trim))
    }
  }

  /** The chips of each file as the gallery's tiles have them (tile-votes.js chips:
    * snippets.voteChip, binaryTally's chip, snippets.commentChip): one row in its rank line under
    * the thumbnail (the maintainer's note of 2026-11-16), the
    * vote or the tally first, the comments last, a link to the file's large view at its comments
    * in this list (the maintainer's report of 2026-11-16: a click on the plain chip opened the
    * large view at its top); outside the thumbnail's own link, never a link in a link.
    */
  "the by-rate chips" should {
    import controllers.ListOrder
    import ua.org.wikimedia.wlx.jury.BinaryOrder
    import java.time.ZonedDateTime

    val binary = LargeViewRenders.binaryRound
    val en = LargeViewRenders.realMessages
    val votedAt = ZonedDateTime.parse("2026-11-12T14:05:00Z")

    def grouped(pageId: Long, approvals: Int, rejections: Int) = ImageWithRating(
      Image(pageId = pageId, title = s"File:Binary $pageId.jpg"),
      votes = Seq(Vote(pageId, 0, 0, approvals - rejections)), countFromDb = approvals + rejections,
      approvalsFromDb = Some(approvals), rejectionsFromDb = Some(rejections))

    // as on the reported page: all the jurors' list, only the files with comments, by approvals
    val allList = RoundList(binary, 0, order = ListOrder.Binary(BinaryOrder.ApprovalsThenRejections),
      view = GalleryView.ByRate, comments = true)

    def page(list: RoundList, files: Seq[ImageWithRating], counts: Map[Long, Int] = Map.empty) =
      Jsoup.parse(contentAsString(views.html.galleryByRate(juror, list, files, Pager(1, files.size), Nil, None,
        new RateDistribution(Map.empty), commentCounts = counts)(Flash(), en, request)))

    def row(doc: Document, pageId: Long) =
      Option(doc.selectFirst(s".wlx-tile[data-page-id=$pageId] div.rank-line > .wlx-tile-foot > .wlx-tile-chips"))

    def chipsOf(doc: Document, pageId: Long) =
      row(doc, pageId).map(_.children.asScala.map(_.outerHtml).toSeq)

    /** A snippet's chip as jsoup writes it, as [[chipsOf]] reads the page's. */
    def chip(html: Html) = Jsoup.parseBodyFragment(html.body).body.child(0).outerHtml

    "link a file's comment chip to its large view at the comments, keeping the list's filter and order" in {
      val doc = page(allList, Seq(grouped(301L, 2, 1), grouped(302L, 0, 1)), Map(301L -> 3))
      val links = doc.select(".wlx-tile a.wlx-chip-comments").asScala.toSeq
      val href = links.map(_.attr("href"))
      (href === Seq(allList.largeUrl(301L) + "#comments")) and
        (href.head must contain("/large/round/")) and (href.head must contain("/user/0/pageid/301")) and
        (href.head must contain("comments=1")) and (href.head must contain("sort=approvals")) and
        (links.head.parents().asScala.filter(_.tagName == "a") must beEmpty) and
        (links.head.attr("title") === "3 comments: open the comments") and
        (spoken(links.head) === "3 comments: open the comments") and
        (links.head.outerHtml === views.html.snippets.commentChip(3, Some(allList.largeUrl(301L) + "#comments"))(
          en).body.trim) and
        (doc.select(".wlx-tile[data-page-id=302] .wlx-chip-comments").size === 0)
    }

    "show all the jurors' tally first, then the comments, in the thumbnail's chips" in {
      val doc = page(allList, Seq(grouped(301L, 2, 1), grouped(302L, 0, 1)), Map(301L -> 1))
      (row(doc, 301L).map(_.children.asScala.map(spoken).toSeq) ===
        Some(Seq("2 approvals, 1 rejection", "1 comment: open the comments"))) and
        (chipsOf(doc, 302L) === Some(Seq(views.html.binaryTally(0, 1, chip = true)(en).body.trim))) and
        // under the thumbnail with the ranking (the maintainer's note of 2026-11-16), after the
        // rank, never on the thumbnail nor in its link
        (doc.select(".wlx-tile-link .wlx-chip").size === 0) and
        (doc.select(".wlx-tile[data-page-id=301] .rank-line").asScala.map(
          _.children.asScala.map(c => c.tagName + "." + c.className).toSeq) ===
          Seq(Seq("b.", "div.wlx-tile-foot"))) and
        (doc.select(".wlx-tile[data-page-id=301] .rank-line .wlx-chip").asScala.filter(
          _.parents.asScala.exists(_.tagName == "a")) must beEmpty)
    }

    "show one juror's binary vote with its time in an order by vote time, as the tiles' vote chip" in {
      val list =
        RoundList(binary, LargeViewRenders.otherJurorId, order = ListOrder.LatestVote, view = GalleryView.ByRate)
      def voted(pageId: Long, rate: Int, at: Option[ZonedDateTime]) = ImageWithRating(
        Image(pageId = pageId, title = s"File:Binary $pageId.jpg"),
        votes = Seq(Vote(pageId, LargeViewRenders.otherJurorId, binary.getId, rate, votedAt = at)))
      val doc = page(list, Seq(voted(301L, 1, Some(votedAt)), voted(302L, -1, None), voted(303L, 0, None)))
      (chipsOf(doc, 301L) === Some(Seq(chip(views.html.snippets.voteChip(1, Some(Some(votedAt)))(en))))) and
        // a vote from before vote times: its mark alone, as on the tiles
        (chipsOf(doc, 302L) === Some(Seq(chip(views.html.snippets.voteChip(-1)(en))))) and
        (row(doc, 303L) must beNone) and
        (doc.select(".wlx-vote-time-line").size === 0)
    }

    "show the juror's own vote time in a rated round as the tiles' chip, by vote time only" in {
      def voted(order: ListOrder) = {
        val fs = files.zipWithIndex.map { case (f, i) =>
          f.copy(votes = f.votes.map(_.copy(votedAt = Option.when(i == 0)(votedAt))))
        }
        page(RoundList(round, juror.getId, order = order, view = GalleryView.ByRate), fs)
      }
      val byTime = voted(ListOrder.LatestVote)
      (chipsOf(byTime, 201L) === Some(Seq(chip(views.html.snippets.voteChip(0, Some(Some(votedAt)))(en))))) and
        (chipsOf(byTime, 202L) === Some(Seq(chip(views.html.snippets.voteChip(0, Some(None))(en))))) and
        (byTime.select(".wlx-vote-time-line").size === 0) and
        // after the rank and the stars, in their line (the maintainer's note of 2026-11-16)
        (byTime.select(".wlx-tile[data-page-id=201] .rank-line").asScala.map(
          _.children.asScala.map(_.tagName).toSeq) ===
          Seq(Seq("b", "span", "div"))) and
        (byTime.select(".wlx-tile[data-page-id=201] .rank-line > span.rate-stars + div.wlx-tile-foot").size === 1) and
        // the template the juror's stars draw a vote's new time from (tile-votes.js voteChip)
        (byTime.select("template#wlx-chip-vote-template").size === 1) and
        (voted(ListOrder.ByRate).select(".wlx-tile-chips").size === 0) and
        (voted(ListOrder.ByRate).select("template").size === 0)
    }
  }

  "the by-rate stars" should {
    import db.scalikejdbc.Round

    /** The holders of each file's stars that tile-votes.js turns into stars to click: its round, file and vote. */
    val Holders = "[data-round-id][data-page-id][data-rate]"

    def page(round: Round, asUserId: Long = juror.getId) = Jsoup.parse(contentAsString(views.html.galleryByRate(
      juror, RoundList(round, asUserId, view = GalleryView.ByRate), files, Pager(1, files.size), Nil, None,
      new RateDistribution(Map.empty), ranks)))

    "be the juror's to click in their own list of an active rated round" in {
      val doc = page(round)
      val list = doc.selectFirst("[data-stars-number]")
      list.attr("data-stars-number") === "5"
      list.attr("data-stars-half") === "false"
      // the texts by key (stub messages; their values in all four files: MessagesCompletenessSpec)
      list.attr("data-changed-title") === "byrate.changed.title"
      list.attr("data-csrf-token") must not(beEmpty[String])
      list.attr("data-vote-closed") === "vote.error.closed"
      // each file's static stars (shown until the script replaces them) in a holder with its vote
      val holders = doc.select(Holders).asScala
      holders.map(h => (h.attr("data-round-id"), h.attr("data-page-id"), h.attr("data-rate"))) ===
        files.map(f => ("1", f.pageId.toString, f.rate.toString))
      forall(holders)(_.select("i.wlx-star").size === 5)
      doc.select(".wlx-rate-text").asScala.map(_.text) === Seq("1", "2", "3", "4")
      val hint = doc.selectFirst(".wlx-byrate-hint")
      hint.hasAttr("hidden") must beTrue
      hint.text === "byrate.changed.hint"
      doc.select("script[src*=jquery.raty.js]").size === 1
      doc.select("script[src*=tile-votes.js]").size === 1
      checkTiles(doc.outerHtml, files.size)
    }

    "say that a vote's time follows it only in the juror's own list by vote time (tile-votes.js)" in {
      import controllers.ListOrder
      def votesList(order: ListOrder) = Jsoup.parse(contentAsString(views.html.galleryByRate(
        juror, RoundList(round, juror.getId, order = order, view = GalleryView.ByRate), files, Pager(1, files.size), Nil,
        None, new RateDistribution(Map.empty), ranks)))
        .selectFirst("[data-stars-number]")
      (votesList(ListOrder.LatestVote).attr("data-vote-times") === "true") and
        (votesList(ListOrder.OldestVote).attr("data-vote-times") === "true") and
        (votesList(ListOrder.ByRate).hasAttr("data-vote-times") must beFalse) and
        (votesList(ListOrder.FileOrder).hasAttr("data-vote-times") must beFalse)
    }

    "show a rated round's result to an organiser as stars and the rate, without a tally" in {
      // grouped rows as all the jurors' list of a rated round has them: their rates' sum and
      // their rated votes (the rule's denominator), no tally drawn
      val grouped = files.map(f =>
        f.copy(votes = Seq(Vote(f.pageId, 0, 0, f.rate * 3)), countFromDb = 3,
          approvalsFromDb = Some(if (f.rate > 0) 3 else 0)))
      def allJurors(r: Round, rows: Seq[ImageWithRating] = grouped) = Jsoup.parse(
        contentAsString(views.html.galleryByRate(
          juror, RoundList(r, 0, view = GalleryView.ByRate), rows, Pager(1, rows.size), Nil, None,
          new RateDistribution(Map.empty), ranks)(Flash(), LargeViewRenders.realMessages, request)))
      val doc = allJurors(round)
      // the same rows (with their rejections, as a binary round's query has them) in a binary round: the tally that the rated round's page must not show, found
      val binaryDoc = allJurors(LargeViewRenders.binaryRound, grouped.map(_.copy(rejectionsFromDb = Some(0))))
      def tallies(d: Document) = d.select("[title*=approval]").asScala.map(spoken).toSeq
      def marks(d: Document) = glyphs(d.body).filter(Set("check-lg", "x-lg"))
      (tallies(binaryDoc) must haveSize(grouped.size)) and (marks(binaryDoc) must not(beEmpty)) and
        (tallies(doc) must beEmpty) and (doc.text must not(contain("approval"))) and
        (doc.select("[data-tally]").size === 0) and
        (marks(doc) must beEmpty) and
        (doc.select(".rate-stars").asScala.map(_.text) === Seq("1.00 (3 / 3 jurors)", "2.00 (6 / 3 jurors)",
          "3.00 (9 / 3 jurors)", "4.00 (12 / 3 jurors)"))
    }

    "show a rated round's worst marks to an organiser as the icon and their number beside the score, the words for screen readers" in {
      // one file with two worst marks of three votes (its grades' sum 4, one rated vote with stars), one without
      val worst = files.head.copy(votes = Seq(Vote(files.head.pageId, 0, 0, 4)), countFromDb = 3,
        approvalsFromDb = Some(1), rejectionsFromDb = Some(2))
      val clean = files(1).copy(votes = Seq(Vote(files(1).pageId, 0, 0, 6)), countFromDb = 3,
        approvalsFromDb = Some(3), rejectionsFromDb = Some(0))
      val worstRound = round.copy(worstMark = true)
      val doc = Jsoup.parse(contentAsString(views.html.galleryByRate(
        juror, RoundList(worstRound, 0, view = GalleryView.ByRate), Seq(worst, clean), Pager(1, 2), Nil, None,
        new RateDistribution(Map.empty), ranks.take(2))(Flash(), LargeViewRenders.realMessages, request)))
      val marks = doc.select(".wlx-worst-marks").asScala
      (marks.map(_.select("> [aria-hidden]").text) === Seq("2")) and
        (marks.map(glyphs) === Seq(Seq("x-lg"))) and
        // the icon itself hidden from screen readers
        (marks.map(_.select("i[aria-hidden=true]").asScala.toSeq.flatMap(glyphs)) === Seq(Seq("x-lg"))) and
        (marks.map(spoken) === Seq("2 worst marks")) and
        (marks.map(_.attr("title")) === Seq("2 worst marks")) and
        (doc.text must not(contain("✗"))) and
        (doc.select(".rate-stars").asScala.head.text must startWith("1.33 (4 / 3 jurors)"))
    }

    "be in half stars in a half-star round" in {
      val list = page(LargeViewRenders.halfStarRound).selectFirst("[data-stars-number]")
      (list.attr("data-stars-number"), list.attr("data-stars-half")) === (("5", "true"))
    }

    "stay static elsewhere" in {
      val static = Seq(
        page(round, asUserId = LargeViewRenders.otherJurorId), // another juror's votes
        page(round, asUserId = 0), // all the jurors'
        page(round.copy(active = false)), // stopped
        page(LargeViewRenders.binaryRound),
        page(LargeViewRenders.criteriaRound),
        page(round.copy(rates = Round.commentsOnlyRound))
      )
      forall(static) { doc =>
        doc.select("[data-stars-number]").size === 0
        // the tiles are there, with no holder of stars to click
        doc.select("img[alt^=File:Image]").size === files.size
        doc.select(Holders).size === 0
        doc.select(".wlx-rate-text").size === 0
        doc.select(".wlx-byrate-hint").size === 0
        doc.select("script[src*=jquery.raty.js]").size === 0
      }
    }

    "keep the static stars and rate in another juror's list of a rated round" in {
      val doc = page(round, asUserId = LargeViewRenders.otherJurorId)
      doc.select(".wlx-tile .rate-stars i.wlx-star").size === files.size * 5
      doc.select(".wlx-tile .rate-stars").asScala.map(_.text) === Seq("1", "2", "3", "4")
    }
  }
}
