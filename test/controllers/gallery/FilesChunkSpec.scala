package controllers
package gallery

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}
import play.api.Application
import play.api.mvc.{Cookie, Result}
import play.api.test.FakeRequest
import scalikejdbc._
import testkit.RoundPhaseFixtures.Who
import testkit.SignIn._
import testkit.{RoundPhaseFixtures, ScopedAppDbSpec, TestData, Unique}
import views.TileChunk

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** Continuous loading of the contest's files and of a round's Matching files, its In and Deleted tabs (the own-gallery
  * plan §3.6, G-5, Q22): for an account that loads continuously ([[TileLoading.Continuous]]) a page is a batch of `n`
  * files ([[TileBatch]]) ending in the link to the next batch, whose tiles alone `/contest/:id/files/tiles` and
  * `/admin/rounds/:id/files/tiles` answer ([[GalleryController.contestFilesTiles]],
  * [[RoundReviewController.filesTiles]]): marked (`X-Wlx-Chunk`), never cached, by the page's offset, its tiles the
  * page's; by the page's permission, each refusal JSON; it sets no cookie and switches no contest. The list at a file
  * (`…/files/at/:pageId`) is a redirect to the page that holds it at the batch's size, as the large view's way back.
  */
class FilesChunkSpec extends ScopedAppDbSpec with RoundPhaseFixtures {

  private val Files = 25

  private def get(app: Application, path: String, user: Option[User], contestId: Long, script: Boolean = true)
      : Future[Result] = {
    val plain = FakeRequest(GET, path)
    val signed = user.fold(plain)(plain.signedInAs(_, Some(contestId)))
    route(app, if (script) signed.withHeaders("X-Requested-With" -> "XMLHttpRequest") else signed).get
  }

  private def page(app: Application, user: User, contestId: Long, path: String): Document = {
    val result = get(app, path, Some(user), contestId, script = false)
    status(result) aka path must_=== OK
    Jsoup.parse(contentAsString(result))
  }

  private def tiles(doc: Element): Seq[Element] = doc.select(".wlx-tile[data-page-id]").asScala.toSeq

  private def ids(doc: Element): Seq[Long] = tiles(doc).map(_.attr("data-page-id").toLong)

  /** A batch's answer: its section (its tiles, its next batch's `data-next-chunk` and `data-next-url`). */
  private def chunk(app: Application, user: User, contestId: Long, path: String): Element = {
    val result = get(app, path, Some(user), contestId)
    status(result) aka path must_=== OK
    header(TileChunk.Header, result) must beSome("1")
    header(CACHE_CONTROL, result).exists(_.contains("no-store")) must beTrue
    val doc = Jsoup.parseBodyFragment(contentAsString(result))
    doc.body.children.size must_=== 1
    val section = doc.body.child(0)
    section.hasClass("wlx-tile-batch") must beTrue
    section
  }

  private def nextOf(section: Element): Option[String] =
    Option(section.attr("data-next-chunk")).filter(_.nonEmpty)

  private def nextChunk(doc: Document): Option[String] =
    Option(doc.selectFirst("a.wlx-tile-next")).map(_.attr("data-chunk"))

  /** "Show earlier files" on a page: its batch's URL. */
  private def earlierChunk(doc: Document): Option[String] =
    Option(doc.selectFirst(".wlx-tile-earlier a.wlx-tile-prev")).map(_.attr("data-chunk"))

  private def earlierOf(section: Element): Option[String] =
    Option(section.attr("data-earlier-chunk")).filter(_.nonEmpty)

  /** The batches from the page's next link to the list's end: each one's tiles. */
  private def batches(app: Application, user: User, contestId: Long, doc: Document): Seq[Seq[Long]] =
    Iterator.iterate(nextChunk(doc).map(chunk(app, user, contestId, _)))(_.flatMap(nextOf).map(
      chunk(app, user, contestId, _)))
      .takeWhile(_.isDefined).flatten.map(ids).toSeq

  private def continuous(user: User): Unit = User.updateTileLoading(user.getId, TileLoading.Continuous)

  /** The contest's root, loading continuously with the trial "Show earlier files" on ([[FeatureFlag.ShowEarlier]],
    * a root account's only): the viewer of the examples of the control.
    */
  private def trial(c: PhaseContest): User = {
    continuous(c.root)
    require(User.setFeatureFlag(c.root.getId, FeatureFlag.ShowEarlier, on = true), "the trial on")
    c.root
  }

  /** The contest's file `n` ([[phaseContest]]'s page ids). */
  private def file(c: PhaseContest, n: Int): Long = 1000L * c.id + n

  /** The files marked deleted on Commons; in the round, on its Deleted tab. */
  private def deleted(pageIds: Seq[Long], round: Option[Round] = None): Unit = {
    sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id IN ($pageIds)".update()
    round.foreach(r =>
      sql"""UPDATE round_image SET status = ${RoundImageJdbc.Status.Deleted}
            WHERE round_id = ${r.getId} AND page_id IN ($pageIds)""".update())
  }

  /** A tile's markup, whatever loads its image at once or lazily (the page's first tiles, TileImage.EagerCount). */
  private def markup(tile: Element): String = tile.outerHtml.replace(" loading=\"lazy\"", "")

  "the contest's files loading continuously" should {

    "be a batch of n with the next batch's link, its batches the other files, each once, to the list's end" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        continuous(c.admin)
        val doc = page(app, c.admin, c.id, s"/contest/${c.id}/files?n=10")
        val rest = batches(app, c.admin, c.id, doc)
        val all = ids(doc) ++ rest.flatten[Long]
        (ids(doc).size === 10) and (rest.map(_.size) === Seq(10, Files - 20)) and
          (all === (1 to Files).map(file(c, _))) and
          (nextChunk(doc).get must startWith(s"/contest/${c.id}/files/tiles?page=2")) and
          (nextChunk(doc).get must contain("n=10")) and
          (doc.select(".wlx-tile-more a.wlx-tile-next").attr("href") must startWith(
            s"/contest/${c.id}/files?page=2")) and
          (doc.select("a.wlx-tile-skip[href=#tile-list-end]").size === 1) and
          (doc.select(".wlx-tile-more").attr("data-at-url") must startWith(s"/contest/${c.id}/files/at/{file}?")) and
          (doc.select(".wlx-tile-more").attr("data-count") === Files.toString)
      }
    }

    "show earlier files on a page after the first: the pages before it by their offsets, none on the first" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val viewer = trial(c)
        val third = page(app, viewer, c.id, s"/contest/${c.id}/files?page=3&n=10")
        val second = chunk(app, viewer, c.id, earlierChunk(third).get)
        val first = chunk(app, viewer, c.id, earlierOf(second).get)
        val firstPage = page(app, viewer, c.id, s"/contest/${c.id}/files?n=10")
        (ids(third) === (21 to Files).map(file(c, _))) and (ids(second) === (11 to 20).map(file(c, _))) and
          (ids(first) === (1 to 10).map(file(c, _))) and (earlierOf(first) must beNone) and
          (earlierChunk(third).get must startWith(s"/contest/${c.id}/files/tiles?page=2")) and
          (earlierChunk(third).get must contain("n=10")) and
          (third.select(".wlx-tile-earlier a.wlx-tile-prev").attr("href") must startWith(
            s"/contest/${c.id}/files?page=2")) and
          (third.select(".wlx-tile-more").attr("data-page") === "3") and
          (earlierChunk(firstPage) must beNone)
      }
    }

    "show anyone without the trial the page before's plain link, as before it: an admin, root with it off" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val r = roundIn(c, Phase.Ready)
        Seq(c.admin, c.root).foreach(continuous)
        val paths = Seq(s"/contest/${c.id}/files?page=3&n=10", s"/admin/rounds/${r.getId}/files?page=3&n=10")
        // a page and its next batch's section: the control, the page's number, the batch before, the plain link
        def trialOf(user: User, path: String) = {
          val doc = page(app, user, c.id, path)
          val second = page(app, user, c.id, path.replace("page=3", "page=2"))
          val section = chunk(app, user, c.id, nextChunk(second).get)
          (doc.select("a.wlx-tile-prev").size, doc.select(".wlx-tile-more[data-page]").size, earlierOf(section),
            doc.select(".wlx-tile-earlier a").attr("href").contains("page=2"))
        }
        val plain = (0, 0, None, true)
        forall(for (user <- Seq(c.admin, c.root); path <- paths) yield trialOf(user, path))(_ === plain) and
          forall(paths)(path => trialOf(trial(c), path) must beLike { case (1, 1, Some(_), true) => ok })
      }
    }

    "window the contest's files and Matching files only for root with the windowing trial on: none for an admin with it set by hand, nor root with it off" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val r = roundIn(c, Phase.Ready)
        Seq(c.admin, c.root).foreach(continuous)
        val paths = Seq(s"/contest/${c.id}/files?page=2&n=10", s"/admin/rounds/${r.getId}/files?page=2&n=10")
        def windowingOf(user: User) = paths.map { path =>
          val doc = page(app, user, c.id, path)
          (doc.select(".wlx-tile-more[data-window=true]").size, doc.select("script[src*=tile-window]").size)
        }
        val rootOff = windowingOf(c.root)
        sql"UPDATE users SET feature_flags = 'windowing' WHERE id = ${c.admin.getId}".update.apply()
        val byHand = windowingOf(c.admin)
        require(User.setFeatureFlag(c.root.getId, FeatureFlag.Windowing, on = true), "the trial on")
        val on = windowingOf(c.root)
        (rootOff === Seq((0, 0), (0, 0))) and (byHand === Seq((0, 0), (0, 0))) and (on === Seq((1, 1), (1, 1)))
      }
    }

    "draw a deleted file's badge and undeletion link and a conflict of interest's person in a batch as on its page" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        deleted(Seq(file(c, 12), file(c, 13)))
        // a board member's file, a conflict of interest, with their wiki account as its author
        val account = Unique.wikiName("Board member")
        TestData.createAccount(User("Board", "", None, Set(User.BOARD_ROLE), None, c.contest.id,
          wikiAccount = Some(account)))
        sql"UPDATE images SET author = $account WHERE page_id IN (${file(c, 14)}, ${file(c, 3)})".update()
        // the page 2 of ten by pages, and the batch after page 1 by continuous loading: the same tiles, drawn alike
        val byPages = page(app, c.admin, c.id, s"/contest/${c.id}/files?page=2&n=10")
        continuous(c.admin)
        val batch = chunk(app, c.admin, c.id, s"/contest/${c.id}/files/tiles?page=2&n=10")
        // the conflicts of interest's tab, a page and the batch of its first page
        val coiPage = page(app, c.admin, c.id, s"/contest/${c.id}/files?coi=true&n=10")
        val coiBatch = chunk(app, c.admin, c.id, s"/contest/${c.id}/files/tiles?coi=true&page=1&n=10")
        (tiles(batch).map(markup) === tiles(byPages).map(markup)) and
          (batch.select(".wlx-tile-deleted").asScala.map(_.attr("data-page-id").toLong).toSeq ===
            Seq(file(c, 12), file(c, 13))) and
          (batch.select(".wlx-tile-deleted a[href*=Undeletion_requests]").size === 2) and
          (ids(coiBatch) === Seq(file(c, 3), file(c, 14))) and
          (tiles(coiBatch).map(markup) === tiles(coiPage).map(markup)) and
          (coiBatch.select(".wlx-tile-coi").asScala.map(_.text).toSeq.forall(_.contains(account)) must beTrue) and
          (coiBatch.select(".wlx-tile-coi").size === 2) and
          (coiPage.select(".wlx-tile-more").attr("data-at-url") must contain("coi=true"))
      }
    }

    "show no file, not an error, on a page or a batch past any list's end" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val far = 200000000
        val pages = page(app, c.admin, c.id, s"/contest/${c.id}/files?page=$far&n=15")
        continuous(c.admin)
        val continuousPage = page(app, c.admin, c.id, s"/contest/${c.id}/files?page=$far&n=15")
        val batch = chunk(app, c.admin, c.id, s"/contest/${c.id}/files/tiles?page=$far&n=80")
        val deletedBatch = chunk(app, c.admin, c.id, s"/contest/${c.id}/files/tiles?page=$far&n=80&deleted=true")
        (ids(pages) must beEmpty) and (ids(continuousPage) must beEmpty) and (ids(batch) must beEmpty) and
          (nextOf(batch) must beNone) and (ids(deletedBatch) must beEmpty)
      }
    }

    "open the list at a file's page by the batch, at #file-, and at #top- for the file at the top" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        continuous(c.admin)
        def at(query: String) = redirectLocation(
          get(app, s"/contest/${c.id}/files/at/${file(c, 12)}?$query", Some(c.admin), c.id, script = false)
        )
        (at("n=10") must beSome(s"/contest/${c.id}/files?page=2&n=10#file-${file(c, 12)}")) and
          (at("n=10&top=1") must beSome(s"/contest/${c.id}/files?page=2&n=10#top-${file(c, 12)}")) and
          (at("n=20") must beSome(s"/contest/${c.id}/files?n=20#file-${file(c, 12)}")) and
          (at("n=11&deleted=true") must beSome(s"/contest/${c.id}/files?deleted=true&n=11#file-${file(c, 12)}"))
      }
    }

    "lead its large view's way back to the page of its file at the list's batch" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        continuous(c.admin)
        val large = page(app, c.admin, c.id, s"/contest/${c.id}/files/${file(c, 12)}?n=10")
        val back = large.select("[data-key-esc]").attr("data-key-esc")
        (back === s"/contest/${c.id}/files?page=2&n=10#file-${file(c, 12)}") and
          (large.select(s"a[href^='/contest/${c.id}/files/${file(c, 13)}?']").attr("href") must contain("n=10"))
      }
    }

    "keep its pages for an account loading by pages, and ask the window's size only in continuous loading" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val path = s"/contest/${c.id}/files"
        val result = route(app,
          FakeRequest(GET, path).withCookies(Cookie(TileBatch.CookieName, "40")).signedInAs(c.admin, Some(c.id))).get
        val doc = Jsoup.parse(contentAsString(result))
        continuous(c.organizer)
        val sized = route(app,
          FakeRequest(GET, path).withCookies(Cookie(TileBatch.CookieName, "12")).signedInAs(c.organizer,
            Some(c.id)))
          .get
        (ids(doc).size === Pager.pageSize) and (doc.select(".wlx-tile-more, a.wlx-tile-skip").size === 0) and
          (header("Accept-CH", result) must beNone) and
          (ids(Jsoup.parse(contentAsString(sized))).size === 12) and
          (header("Accept-CH", sized) must beSome(TileBatch.AcceptHints))
      }
    }
  }

  "Matching files loading continuously" should {

    "load its In and Deleted tabs in batches of n, each file once, to the tab's end" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val r = roundIn(c, Phase.Ready)
        deleted((13 to Files).map(file(c, _)), Some(r))
        continuous(c.admin)
        val in = page(app, c.admin, c.id, s"/admin/rounds/${r.getId}/files?n=10")
        val inRest = batches(app, c.admin, c.id, in)
        val gone = page(app, c.admin, c.id, s"/admin/rounds/${r.getId}/files?tab=deleted&n=10")
        val goneRest = batches(app, c.admin, c.id, gone)
        ((ids(in) ++ inRest.flatten[Long]).sorted === (1 to 12).map(file(c, _))) and (ids(in).size === 10) and
          (inRest.map(_.size) === Seq(2)) and
          (nextChunk(in).get must startWith(s"/admin/rounds/${r.getId}/files/tiles?page=2")) and
          (nextChunk(in).get must contain("n=10")) and
          ((ids(gone) ++ goneRest.flatten[Long]).sorted === (13 to Files).map(file(c, _))) and
          (goneRest.map(_.size) === Seq(3)) and
          (nextChunk(gone).get must startWith(s"/admin/rounds/${r.getId}/files/tiles?tab=deleted&page=2")) and
          (tiles(gone).forall(_.hasClass("wlx-tile-deleted")) must beTrue) and
          (in.select(".wlx-tile-more").attr("data-at-url") must
            startWith(s"/admin/rounds/${r.getId}/files/at/{file}?n=10"))
      }
    }

    "show earlier files on a tab's page after the first, by the page before's offset" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val r = roundIn(c, Phase.Ready)
        val viewer = trial(c)
        val third = page(app, viewer, c.id, s"/admin/rounds/${r.getId}/files?page=3&n=10")
        val second = chunk(app, viewer, c.id, earlierChunk(third).get)
        val first = chunk(app, viewer, c.id, earlierOf(second).get)
        (earlierChunk(third).get must startWith(s"/admin/rounds/${r.getId}/files/tiles?page=2")) and
          // page 1: the route's default, not written
          (earlierOf(second).get must startWith(s"/admin/rounds/${r.getId}/files/tiles?")) and
          (earlierOf(second).get must not(contain("page="))) and
          ((ids(first) ++ ids(second) ++ ids(third)).sorted === (1 to Files).map(file(c, _))) and
          (ids(first).size === 10) and (ids(second).size === 10) and (earlierOf(first) must beNone)
      }
    }

    "carry the Rounds page's filter and the place in its batches' links" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val r = roundIn(c, Phase.Ready)
        continuous(c.admin)
        val doc = page(app, c.admin, c.id, s"/admin/rounds/${r.getId}/files?n=10&status=active&type=rated")
        val next = nextChunk(doc).get
        val batch = chunk(app, c.admin, c.id, next)
        (next must contain("status=active")) and (next must contain("type=rated")) and
          (nextOf(batch).get must contain("status=active")) and (ids(batch).size === 10)
      }
    }

    "draw a deleted file's tile in a batch as on its page" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val r = roundIn(c, Phase.Ready)
        deleted((1 to 14).map(file(c, _)), Some(r))
        val byPages = page(app, c.admin, c.id, s"/admin/rounds/${r.getId}/files?tab=deleted&page=2&n=10")
        continuous(c.admin)
        val batch = chunk(app, c.admin, c.id, s"/admin/rounds/${r.getId}/files/tiles?tab=deleted&page=2&n=10")
        (tiles(batch).size === 4) and (tiles(batch).map(markup) === tiles(byPages).map(markup)) and
          (batch.select(".wlx-tile-deleted a[href*=Undeletion_requests]").size === 4)
      }
    }

    "have no batch on the Disqualified and lines tabs, nor files in one while the round's files are searched" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val r = roundIn(c, Phase.Ready)
        val searched = roundIn(c, Phase.Matching)
        continuous(c.admin)
        def answer(tab: String) = {
          val result = get(app, s"/admin/rounds/${r.getId}/files/tiles?tab=$tab&page=2&n=10", Some(c.admin), c.id)
          (status(result), contentType(result), header(TileChunk.Header, result))
        }
        val whileSearched = chunk(app, c.admin, c.id, s"/admin/rounds/${searched.getId}/files/tiles?page=1&n=10")
        val searchedPage = page(app, c.admin, c.id, s"/admin/rounds/${searched.getId}/files?n=10")
        forall(Seq("dq", "lines", "other"))(tab => answer(tab) === ((NOT_FOUND, Some("application/json"), None))) and
          (answer("in")._1 === OK) and (ids(whileSearched) must beEmpty) and (nextOf(whileSearched) must beNone) and
          (searchedPage.select(".wlx-tile-more").size === 0)
      }
    }

    "show no file, not an error, on a page or a batch past the tab's end" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val r = roundIn(c, Phase.Ready)
        val far = 200000000
        continuous(c.admin)
        val continuousPage = page(app, c.admin, c.id, s"/admin/rounds/${r.getId}/files?page=$far&n=15")
        val batch = chunk(app, c.admin, c.id, s"/admin/rounds/${r.getId}/files/tiles?page=$far&n=80")
        (ids(continuousPage) must beEmpty) and (ids(batch) must beEmpty) and (nextOf(batch) must beNone)
      }
    }

    "open a tab at a file's page by the batch, and lead its large view's way back there" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val r = roundIn(c, Phase.Ready)
        continuous(c.admin)
        val base = s"/admin/rounds/${r.getId}/files"
        def at(query: String) =
          redirectLocation(get(app, s"$base/at/${file(c, 12)}?n=10$query", Some(c.admin), c.id, script = false))
        val large = page(app, c.admin, c.id, s"$base/file/${file(c, 12)}?n=10&status=active")
        val dqAt = get(app, s"$base/at/${file(c, 12)}?tab=dq", Some(c.admin), c.id, script = false)
        (at("") must beSome(s"$base?page=2&n=10#file-${file(c, 12)}")) and
          (at("&top=1&status=active") must beSome(s"$base?page=2&status=active&n=10#top-${file(c, 12)}")) and
          (at("&tab=deleted") must beSome(s"$base?tab=deleted&n=10#file-${file(c, 12)}")) and
          (status(dqAt) === NOT_FOUND) and
          (large.select("[data-key-esc]").attr("data-key-esc") must
            beMatching(s"$base\\?page=2&status=active&n=10#file-${file(c, 12)}"))
      }
    }
  }

  "a batch's request of the contest's files or Matching files" should {

    "be answered by the page's permission, every refusal JSON, unmarked, whatever asks for it" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val r = roundIn(c, Phase.Ready)
        val v = viewers(c, series = false)
        val otherRound = roundIn(v.other, Phase.Ready)
        val contestTiles = s"/contest/${c.id}/files/tiles?page=2&n=10"
        val reviewTiles = s"/admin/rounds/${r.getId}/files/tiles?page=2&n=10"
        def answer(path: String, who: Who, script: Boolean = true) = {
          val result = get(app, path, who.user, who.current.getOrElse(c.id), script)
          (status(result), contentType(result), header(TileChunk.Header, result))
        }
        val json = Some("application/json")
        val allowed = for (who <- Seq(v.admin, v.organizer, v.root, v.adminJuror); path <- Seq(contestTiles, reviewTiles))
          yield (who.name, path) -> answer(path, who)
        // refused: a juror, another contest's admin, an inactive membership, signed out; a round of another contest by
        // its id, another contest's files, a contest or a round that isn't; a navigation to a batch's URL: still JSON
        val refused = Seq(
          ("juror", contestTiles) -> (answer(contestTiles, v.juror) -> FORBIDDEN),
          ("juror", reviewTiles) -> (answer(reviewTiles, v.juror) -> FORBIDDEN),
          ("other-admin", contestTiles) -> (answer(contestTiles, v.otherAdmin) -> FORBIDDEN),
          ("other-admin", reviewTiles) -> (answer(reviewTiles, v.otherAdmin) -> FORBIDDEN),
          ("inactive", contestTiles) -> (answer(contestTiles, v.inactive) -> FORBIDDEN),
          ("inactive", reviewTiles) -> (answer(reviewTiles, v.inactive) -> FORBIDDEN),
          ("signed-out", contestTiles) -> (answer(contestTiles, v.signedOut) -> UNAUTHORIZED),
          ("signed-out", reviewTiles) -> (answer(reviewTiles, v.signedOut) -> UNAUTHORIZED),
          ("admin, another contest's round", "review") ->
            (answer(s"/admin/rounds/${otherRound.getId}/files/tiles?page=2", v.admin) -> FORBIDDEN),
          ("admin, another contest's round", "contest") ->
            (answer(s"/contest/${c.id}/files/tiles?round=${otherRound.getId}", v.admin) -> NOT_FOUND),
          ("admin, another contest's files", "contest") ->
            (answer(s"/contest/${v.other.id}/files/tiles", v.admin) -> FORBIDDEN),
          ("root, no such contest", "contest") -> (answer("/contest/987654321/files/tiles", v.root) -> NOT_FOUND),
          ("admin, no such round", "review") -> (answer("/admin/rounds/987654321/files/tiles", v.admin) -> NOT_FOUND),
          ("juror, a navigation", "contest") -> (answer(contestTiles, v.juror, script = false) -> FORBIDDEN),
          ("juror, a navigation", "review") -> (answer(reviewTiles, v.juror, script = false) -> FORBIDDEN)
        )
        forall(allowed) { case (who, a) => (who, a) === ((who, (OK, Some("text/html"), Some("1")))) } and
          forall(refused) { case (who, (a, expected)) => (who, a) === ((who, (expected, json, None))) }
      }
    }

    "refuse the list at a file as the page refuses it" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val r = roundIn(c, Phase.Ready)
        val v = viewers(c, series = false)
        val paths = Seq(s"/contest/${c.id}/files/at/${file(c, 3)}", s"/admin/rounds/${r.getId}/files/at/${file(c, 3)}")
        def answer(path: String, who: Who) = {
          val result = get(app, path, who.user, who.current.getOrElse(c.id), script = false)
          status(result) match {
            case SEE_OTHER | FOUND if redirectLocation(result).exists(_.startsWith("/auth")) => "sign-in"
            case SEE_OTHER                                                                   => "303"
            case code                                                                        => code.toString
          }
        }
        forall(paths) { path =>
          (Seq(v.admin, v.organizer, v.root).map(answer(path, _)) === Seq("303", "303", "303")) and
            (Seq(v.juror, v.otherAdmin, v.inactive, v.signedOut).map(answer(path, _)) ===
              Seq("403", "403", "403", "sign-in"))
        }
      }
    }

    "change nothing: no cookie, no contest switch, the account as it was" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val r = roundIn(c, Phase.Ready)
        val elsewhere = phaseContest(name = "WLE")
        val before = User.findById(c.root.getId)
        // root, whose session is in another contest
        val results = Seq(s"/contest/${c.id}/files/tiles?page=2&n=10", s"/admin/rounds/${r.getId}/files/tiles?page=2")
          .map(path => get(app, path, Some(c.root), elsewhere.id))
        forall(results)(result =>
          (status(result) === OK) and (cookies(result).toSeq must beEmpty) and
            (header(SET_COOKIE, result) must beNone) and
            // a session's cookie is the result's new session until the server bakes it in
            (await(result).newSession must beNone)) and
          (User.findById(c.root.getId) === before)
      }
    }

    // the review of #640: root has no membership to switch into, so the example above would pass with a switching
    // builder too; an admin of both contests whose session is in the other one, asking as a navigation (no script
    // header), is switched by any page builder (Secured.isPageRequest), never by a batch
    "switch no contest for a member of two contests whose session is in the other one, also asked as a navigation" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val r = roundIn(c, Phase.Ready)
        val elsewhere = phaseContest(name = "WLE")
        UserContestJdbc.createMembership(c.admin.getId, elsewhere.id, User.ADMIN_ROLE)
        val results = Seq(s"/contest/${c.id}/files/tiles?page=2&n=10", s"/admin/rounds/${r.getId}/files/tiles?page=2")
          .map(path => get(app, path, Some(c.admin), elsewhere.id, script = false))
        forall(results)(result =>
          (status(result) === OK) and (header(SET_COOKIE, result) must beNone) and
            (await(result).newSession must beNone))
      }
    }

    // a list at a file is a page: it switches the session into the list's contest, only one its user is a member of
    "switch the session of a list at a file into its contest for a member of it, never into a contest of no membership" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val elsewhere = phaseContest(name = "WLE")
        val stranger = phaseContest(name = "WLM", files = Files)
        val strangers = roundIn(stranger, Phase.Ready)
        UserContestJdbc.createMembership(c.admin.getId, elsewhere.id, User.ADMIN_ROLE)
        def contestOf(result: Future[Result]) = await(result).newSession.flatMap(_.get(Secured.CurrentContestId))
        // a member of the link's contest, the session in the other one: switched into the link's
        val member = get(app, s"/contest/${c.id}/files/at/${file(c, 3)}", Some(c.admin), elsewhere.id, script = false)
        // links to a contest of no membership, and to a round of it by id: refused, the session's contest as it was
        val refused = Seq(s"/contest/${stranger.id}/files/at/${file(stranger, 3)}",
          s"/admin/rounds/${strangers.getId}/files/at/${file(stranger, 3)}")
          .map(path => get(app, path, Some(c.admin), c.id, script = false))
        (status(member) === SEE_OTHER) and (contestOf(member) must beSome(c.id.toString)) and
          forall(refused)(result =>
            (status(result) === FORBIDDEN) and (contestOf(result).forall(_ == c.id.toString) must beTrue))
      }
    }
  }
}
