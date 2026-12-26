package controllers
package gallery

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.{AnyContentAsEmpty, Cookie, Result}
import play.api.test.FakeRequest
import scalikejdbc._
import services.CutPicker
import testkit.SignIn._
import testkit.{RoundPhaseFixtures, ScopedAppDbSpec, TestData, Unique}
import views.TileChunk

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** Continuous loading of a round's gallery and list by rate (the own-gallery plan §3.6, G-5 (b)): for an account that
  * loads continuously ([[TileLoading.Continuous]]) a page is a batch of `n` files ([[TileBatch]]) ending in the link
  * to the next batch, whose tiles alone `/…/page/:page/tiles` answers ([[GalleryController.listTiles]],
  * [[GalleryController.byRateTiles]]): marked (`X-Wlx-Chunk`), never cached, a juror's list going on from the place
  * its cursor names, so that a vote between batches skips no file; by the page's rules, each refusal JSON; it sets no
  * cookie and switches no contest. An account that loads by pages sees its pages as before.
  */
class GalleryChunkSpec extends ScopedAppDbSpec with RoundPhaseFixtures {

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

  private def ids(
      doc: Document): Seq[Long] = doc.select(".wlx-tile[data-page-id]").asScala.toSeq.map(_.attr("data-page-id").toLong)

  /** A batch's answer: its status, its tiles' page ids, and its next batch's chunk URL. */
  private def chunk(app: Application, user: User, contestId: Long, path: String): (Seq[Long], Option[String]) = {
    val result = get(app, path, Some(user), contestId)
    status(result) aka path must_=== OK
    header(TileChunk.Header, result) must beSome("1")
    header(CACHE_CONTROL, result).exists(_.contains("no-store")) must beTrue
    val doc = Jsoup.parseBodyFragment(contentAsString(result))
    doc.body.children.size must_=== 1
    val section = doc.body.child(0)
    section.hasClass("wlx-tile-batch") must beTrue
    (ids(doc), Option(section.attr("data-next-chunk")).filter(_.nonEmpty))
  }

  /** A batch's section: its tiles' page ids and the page its next files' link opens (`data-next-url`, where the
    * script leaves the link: the cap, a failed load).
    */
  private def chunkPage(app: Application, user: User, contestId: Long, path: String): (Seq[Long], Option[String]) = {
    val result = get(app, path, Some(user), contestId)
    status(result) aka path must_=== OK
    val section = Jsoup.parseBodyFragment(contentAsString(result)).body.child(0)
    (section.select(".wlx-tile[data-page-id]").asScala.toSeq.map(_.attr("data-page-id").toLong),
      Option(section.attr("data-next-url")).filter(_.nonEmpty))
  }

  private def nextChunk(doc: Document): Option[String] =
    Option(doc.selectFirst("a.wlx-tile-next")).map(_.attr("data-chunk"))

  /** "Show earlier files" on a page: its batch's URL. */
  private def earlierChunk(doc: Document): Option[String] =
    Option(doc.selectFirst(".wlx-tile-earlier a.wlx-tile-prev")).map(_.attr("data-chunk"))

  /** An earlier batch's answer: its tiles' page ids and the URL of the batch before it. */
  private def earlier(app: Application, user: User, contestId: Long, path: String): (Seq[Long], Option[String]) = {
    val result = get(app, path, Some(user), contestId)
    status(result) aka path must_=== OK
    header(TileChunk.Header, result) must beSome("1")
    val section = Jsoup.parseBodyFragment(contentAsString(result)).body.child(0)
    section.hasClass("wlx-tile-batch") must beTrue
    (section.select(".wlx-tile[data-page-id]").asScala.toSeq.map(_.attr("data-page-id").toLong),
      Option(section.attr("data-earlier-chunk")).filter(_.nonEmpty))
  }

  /** The list at `path` (no `n`, no page) in the order its pages show it, by pages: one page of all its files, read
    * before the account loads continuously.
    */
  private def inOrder(app: Application, user: User, contestId: Long, path: String): Seq[Long] = {
    val all = ids(page(app, user, contestId, s"$path${if (path.contains('?')) "&" else "?"}n=${TileBatch.Max}"))
    all.size must_=== Files
    all
  }

  private def continuous(user: User): Unit = User.updateTileLoading(user.getId, TileLoading.Continuous)

  /** The contest's root, loading continuously with the trial "Show earlier files" on ([[FeatureFlag.ShowEarlier]],
    * a root account's only): the viewer of the examples of the control, who sees any juror's list.
    */
  private def trial(c: PhaseContest): User = {
    continuous(c.root)
    require(User.setFeatureFlag(c.root.getId, FeatureFlag.ShowEarlier, on = true), "the trial on")
    c.root
  }

  /** The flag set in `user`'s row by hand, as only a root account can set it itself: for accounts that are not. */
  private def flagByHand(user: User): Unit = {
    sql"UPDATE users SET feature_flags = 'show_earlier' WHERE id = ${user.getId}".update.apply()
    ()
  }

  "a gallery loading continuously" should {

    "be a batch of n with the next batch's link, its batches the juror's other files, each once, to the list's end" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val round = roundIn(c, Phase.Open)
        val juror = c.jurors.head
        continuous(juror)
        forall(Seq("gallery", "byrate")) { view =>
          val doc = page(app, juror, c.id, s"/$view/round/${round.getId}/user/${juror.getId}/page/1?n=10")
          val first = ids(doc)
          val (second, afterSecond) = chunk(app, juror, c.id, nextChunk(doc).get)
          val (third, afterThird) = chunk(app, juror, c.id, afterSecond.get)
          val all = first ++ second ++ third
          (first.size === 10) and (second.size === 10) and (third.size === Files - 20) and
            (all.distinct.size === Files) and (afterThird must beNone) and
            (nextChunk(doc).get must contain(
              s"/$view/round/${round.getId}/user/${juror.getId}/region/all/page/2/tiles")) and
            (nextChunk(doc).get must contain("n=10")) and (nextChunk(doc).get must contain("after=")) and
            (doc.select(".wlx-tile-more a.wlx-tile-next").attr("href") must contain("/page/2?")) and
            (doc.select("a.wlx-tile-skip[href=#tile-list-end]").size === 1)
        }
      }
    }

    "go on from the cursor's place, so that the files a vote took out of a filtered list skip no other" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val round = roundIn(c, Phase.Open)
        val juror = c.jurors.head
        continuous(juror)
        val doc = page(app, juror, c.id, s"/gallery/round/${round.getId}/user/${juror.getId}/page/1?n=10&filter=unrated")
        val first = ids(doc)
        // the juror selects the batch's files: no longer unrated
        first.foreach(id => VoteJdbc.rate(id, juror.getId, round.getId, 1))
        val (second, _) = chunk(app, juror, c.id, nextChunk(doc).get)
        val byOffset = page(app, juror, c.id,
          s"/gallery/round/${round.getId}/user/${juror.getId}/page/2?n=10&filter=unrated")
        // the batch after the cursor: the next ten unrated files; page 2 by offset now skips them
        (second.size === 10) and (second.intersect(first) must beEmpty) and
          (ids(byOffset).intersect(second) must beEmpty)
      }
    }

    "leave a next files' link that goes on from the cursor too, skipping no file the votes took out of the list" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val round = roundIn(c, Phase.Open)
        val juror = c.jurors.head
        continuous(juror)
        val doc = page(app, juror, c.id, s"/gallery/round/${round.getId}/user/${juror.getId}/page/1?n=10&filter=unrated")
        val first = ids(doc)
        first.foreach(id => VoteJdbc.rate(id, juror.getId, round.getId, 1))
        val (second, continueAt) = chunkPage(app, juror, c.id, nextChunk(doc).get)
        second.foreach(id => VoteJdbc.rate(id, juror.getId, round.getId, -1))
        // the link the script leaves at the cap, followed after the votes: the five files still unrated, from 1
        val continued = page(app, juror, c.id, continueAt.get)
        val rest = continued.select(".wlx-tile[data-page-id]").asScala.toSeq.map(_.attr("data-page-id").toLong)
        val all = (1L to Files.toLong).map(1000L * c.id + _)
        // the same cursor on another list (not the unrated ones it names): ignored, the page by its offset
        val other = page(app, juror, c.id, continueAt.get.replace("filter=unrated", "filter=all"))
        (other.select(".wlx-tile-more").attr("data-first") === "21") and
          (continueAt.get must contain("filter=unrated")) and
          (continueAt.get must contain("/page/3?")) and (continueAt.get must contain("after=")) and
          (doc.select("a.wlx-tile-next").attr("href") must contain("after=")) and
          (rest.toSet === (all.toSet -- first -- second)) and (rest.size === Files - 20) and
          (continued.select(".wlx-tile-more").attr("data-first") === "1") and (nextChunk(continued) must beNone)
      }
    }

    "show no file, not an error, on a page or a batch past any list's end" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val round = roundIn(c, Phase.Open)
        val juror = c.jurors.head
        val far = 200000000
        val pages = page(app, juror, c.id, s"/gallery/round/${round.getId}/user/${juror.getId}/page/$far?n=15")
        continuous(juror)
        val continuousPage =
          page(app, juror, c.id, s"/byrate/round/${round.getId}/user/${juror.getId}/page/$far?n=15")
        val (tiles, next) = chunk(app, juror, c.id,
          s"/gallery/round/${round.getId}/user/${juror.getId}/region/all/page/$far/tiles?n=15")
        val (allTiles, _) =
          chunk(app, c.admin, c.id, s"/byrate/round/${round.getId}/user/0/region/all/page/$far/tiles?n=15")
        (ids(pages) must beEmpty) and (ids(continuousPage) must beEmpty) and (nextChunk(continuousPage) must beNone) and
          (tiles must beEmpty) and (next must beNone) and (allTiles must beEmpty)
      }
    }

    "open the list at a file at #file-<pageId>, and at #top-<pageId> for the file at the top the address follows" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val round = roundIn(c, Phase.Open)
        val juror = c.jurors.head
        continuous(juror)
        val file = 1000L * c.id + 12
        def at(query: String) = redirectLocation(
          get(app, s"/gallery/round/${round.getId}/user/${juror.getId}/region/all/pageid/$file?n=10$query", Some(juror),
            c.id, script = false)
        )
        (at("") must beSome(beMatching(s".*/page/1\\?[^#]*n=10[^#]*#file-$file"))) and
          (at("&top=1") must beSome(beMatching(s".*/page/1\\?[^#]*#top-$file"))) and
          (at("&top=yes") must beSome(endWith(s"#file-$file"))) and
          // the round form's cut kept, as the pager keeps it, for the address the script follows on a cut's page
          (at("&top=1&cut=7") must beSome(beMatching(s".*/page/1\\?[^#]*&cut=7#top-$file"))) and
          (at("&cut=x") must beSome(not(contain("cut="))))
      }
    }

    "end without a link where one batch holds the list, and say where the page before is" in {
      testDbApp { app =>
        val c = phaseContest(files = 8)
        val round = roundIn(c, Phase.Open)
        val juror = c.jurors.head
        continuous(juror)
        val one = page(app, juror, c.id, s"/gallery/round/${round.getId}/user/${juror.getId}/page/1")
        val big = phaseContest(name = "WLE", files = Files)
        val bigRound = roundIn(big, Phase.Open)
        continuous(big.jurors.head)
        val second = page(app, big.jurors.head, big.id,
          s"/gallery/round/${bigRound.getId}/user/${big.jurors.head.getId}/page/2?n=10")
        (one.select(".wlx-tile-more").size === 1) and (nextChunk(one) must beNone) and
          (one.select(".wlx-tile-earlier").size === 0) and
          (second.select(".wlx-tile-earlier a").attr("href") must contain("/page/1?")) and
          (ids(second).size === 10)
      }
    }

    "show earlier files on a juror's page after the first: the batches before it from its first file's cursor" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val round = roundIn(c, Phase.Open)
        val juror = c.jurors.head
        val all = inOrder(app, juror, c.id, s"/gallery/round/${round.getId}/user/${juror.getId}/page/1?sort=file")
        val viewer = trial(c)
        val third = page(app, viewer, c.id, s"/gallery/round/${round.getId}/user/${juror.getId}/page/3?n=10&sort=file")
        val control = third.select(".wlx-tile-earlier a.wlx-tile-prev")
        val (second, beforeSecond) = earlier(app, viewer, c.id, earlierChunk(third).get)
        val (firstFiles, beforeFirst) = earlier(app, viewer, c.id, beforeSecond.get)
        (ids(third) === all.slice(20, 25)) and (second === all.slice(10, 20)) and (firstFiles === all.take(10)) and
          (beforeFirst must beNone) and
          (earlierChunk(third).get must contain(
            s"/gallery/round/${round.getId}/user/${juror.getId}/region/all/page/2/tiles")) and
          (earlierChunk(third).get must contain("before=")) and (earlierChunk(third).get must contain("n=10")) and
          (beforeSecond.get must contain("/page/1/tiles")) and
          // without script, the page before
          (control.attr("href") must contain("/page/2?")) and (control.text === "Show earlier files") and
          // the page's number, whose neighbours the pager's links follow, and those links named for the script
          (third.select(".wlx-tile-more").attr("data-page") === "3") and
          (third.select("#pagenav [data-pager=prev] a[rel=prev]").size === 1) and
          (third.select("#pagenav [data-pager=next]").size === 1)
      }
    }

    "show earlier files on a page that goes on from a cursor (Continue after the cap): those before its first file" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val round = roundIn(c, Phase.Open)
        val juror = c.jurors.head
        val all = inOrder(app, juror, c.id, s"/byrate/round/${round.getId}/user/${juror.getId}/page/1?sort=file")
        val viewer = trial(c)
        val doc = page(app, viewer, c.id, s"/byrate/round/${round.getId}/user/${juror.getId}/page/1?n=10&sort=file")
        val (_, continueAt) = chunkPage(app, viewer, c.id, nextChunk(doc).get)
        // the page the link left at the cap opens: the last five files, from the cursor
        val continued = page(app, viewer, c.id, continueAt.get)
        val (before, beforeThat) = earlier(app, viewer, c.id, earlierChunk(continued).get)
        (ids(continued) === all.slice(20, 25)) and (before === all.slice(10, 20)) and (beforeThat must beSome) and
          (earlierChunk(continued).get must contain("/byrate/")) and
          (earlierChunk(continued).get must contain("before="))
      }
    }

    "read the earlier files a vote has left in a filtered list, from the first file's place when it was shown" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val round = roundIn(c, Phase.Open)
        val juror = c.jurors.head
        val all = inOrder(app, juror, c.id,
          s"/gallery/round/${round.getId}/user/${juror.getId}/page/1?filter=unrated&sort=file")
        val viewer = trial(c)
        val second =
          page(app, viewer, c.id,
            s"/gallery/round/${round.getId}/user/${juror.getId}/page/2?n=10&filter=unrated&sort=file")
        // the juror selects the list's third and twelfth files meanwhile: no longer unrated; the twelfth is the page's
        // own (its first file is the eleventh)
        Seq(all(2), all(11)).foreach(id => VoteJdbc.rate(id, juror.getId, round.getId, 1))
        val (before, beforeThat) = earlier(app, viewer, c.id, earlierChunk(second).get)
        (ids(second) === all.slice(10, 20)) and (before === all.take(10).filterNot(_ == all(2))) and
          (beforeThat must beNone)
      }
    }

    "leave out of the earlier files the first file shown, where a vote has moved it among them since (by rate)" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val round = roundIn(c, Phase.Open)
        val juror = c.jurors.head
        val path = s"/byrate/round/${round.getId}/user/${juror.getId}/page/1?sort=rate"
        val all = inOrder(app, juror, c.id, path)
        val viewer = trial(c)
        val third =
          page(app, viewer, c.id, s"/byrate/round/${round.getId}/user/${juror.getId}/page/3?n=10&sort=rate")
        // the juror selects the list's first 21 files, the page's first file (the twenty-first) the last of them: now
        // the nearest file before its place when it was shown, as the selected come before the unrated by rate
        all.take(21).foreach(id => VoteJdbc.rate(id, juror.getId, round.getId, 1))
        val (before, beforeThat) = earlier(app, viewer, c.id, earlierChunk(third).get)
        val (firstFiles, _) = earlier(app, viewer, c.id, beforeThat.get)
        // the order by pages after the votes: the same files in the same order
        (inOrder(app, juror, c.id, path) === all) and (ids(third).head === all(20)) and
          (before === all.slice(10, 20)) and (firstFiles === all.take(10))
      }
    }

    "show no earlier files on the list's first page, nor on a page loaded by pages" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val round = roundIn(c, Phase.Open)
        val juror = c.jurors.head
        val viewer = trial(c)
        User.updateTileLoading(viewer.getId, TileLoading.Pages)
        val byPages = page(app, viewer, c.id, s"/gallery/round/${round.getId}/user/${juror.getId}/page/2?n=10")
        continuous(viewer)
        val first = page(app, viewer, c.id, s"/byrate/round/${round.getId}/user/${juror.getId}/page/1?n=10")
        (first.select(".wlx-tile-earlier, a.wlx-tile-prev").size === 0) and (ids(first).size === 10) and
          (byPages.select(".wlx-tile-earlier, a.wlx-tile-prev").size === 0) and (ids(byPages).size === 10)
      }
    }

    "show all the jurors' earlier files by the page before's offset" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val round = roundIn(c, Phase.Open)
        val all = inOrder(app, c.admin, c.id, s"/byrate/round/${round.getId}/user/0/page/1?sort=file")
        val viewer = trial(c)
        val third = page(app, viewer, c.id, s"/byrate/round/${round.getId}/user/0/page/3?n=10&sort=file")
        val (second, beforeSecond) = earlier(app, viewer, c.id, earlierChunk(third).get)
        val (firstFiles, beforeFirst) = earlier(app, viewer, c.id, beforeSecond.get)
        (earlierChunk(third).get must contain(s"/byrate/round/${round.getId}/user/0/region/all/page/2/tiles")) and
          (earlierChunk(third).get must not(contain("before="))) and
          (second === all.slice(10, 20)) and (firstFiles === all.take(10)) and (beforeFirst must beNone)
      }
    }

    "show anyone without the trial the page before's plain link, as before it: root with it off, an admin and a juror, and those two with the flag set in their rows by hand" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val round = roundIn(c, Phase.Open)
        val juror = c.jurors.head
        val path = s"/byrate/round/${round.getId}/user/${juror.getId}/page/3?n=10"
        Seq(c.root, c.admin, juror).foreach(continuous)
        // a page and its next batch's section: the control, the page's number, the earlier texts, the batch before
        def trialOf(user: User) = {
          val doc = page(app, user, c.id, path)
          val second = page(app, user, c.id, s"/byrate/round/${round.getId}/user/${juror.getId}/page/2?n=10")
          val section = Jsoup.parseBodyFragment(contentAsString(get(app, nextChunk(second).get, Some(user), c.id)))
          (doc.select("a.wlx-tile-prev, [data-chunk*=before=]").size, doc.select(".wlx-tile-more[data-page]").size,
            doc.select("[data-text-earlier-loaded]").size,
            section.select("[data-earlier-chunk], [data-earlier-url]").size,
            doc.select(".wlx-tile-earlier a").attr("href").contains("/page/2?"), doc.select(".wlx-tile-earlier a").text)
        }
        val plain = (0, 0, 0, 0, true, "Earlier files")
        val without = Seq(c.root, c.admin, juror).map(trialOf)
        Seq(c.admin, juror).foreach(flagByHand)
        val byHand = Seq(c.admin, juror).map(trialOf)
        val on = trialOf(trial(c))
        (without === Seq(plain, plain, plain)) and (byHand === Seq(plain, plain)) and
          (on === ((1, 1, 1, 1, true, "Show earlier files")))
      }
    }

    "window the list only for root with the windowing trial on, in continuous loading, beside Show earlier files or not: none for root with it off or on pages, nor an admin or a juror with it set in their rows by hand" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val round = roundIn(c, Phase.Open)
        val juror = c.jurors.head
        val paths = Seq(s"/gallery/round/${round.getId}/user/${juror.getId}/page/2?n=10",
          s"/byrate/round/${round.getId}/user/${juror.getId}/page/2?n=10")
        // each page's windowing: data-window on its list's end, tile-window.js loaded, and "Show earlier files"
        def windowingOf(user: User) = paths.map { path =>
          val doc = page(app, user, c.id, path)
          (doc.select(".wlx-tile-more[data-window=true]").size,
            doc.select("script[src*=tile-window]").size, doc.select("a.wlx-tile-prev").size)
        }
        Seq(c.root, c.admin, juror).foreach(continuous)
        val none = Seq((0, 0, 0), (0, 0, 0))
        val without = Seq(c.root, c.admin, juror).map(windowingOf)
        sql"UPDATE users SET feature_flags = 'windowing' WHERE id IN (${c.admin.getId}, ${juror.getId})".update.apply()
        val byHand = Seq(c.admin, juror).map(windowingOf)
        require(User.setFeatureFlag(c.root.getId, FeatureFlag.Windowing, on = true), "the trial on")
        val alone = windowingOf(c.root)
        require(User.setFeatureFlag(c.root.getId, FeatureFlag.ShowEarlier, on = true), "both trials on")
        val both = windowingOf(c.root)
        User.updateTileLoading(c.root.getId, TileLoading.Pages)
        val pages = windowingOf(c.root)
        (without === Seq(none, none, none)) and (byHand === Seq(none, none)) and
          (alone === Seq((1, 1, 0), (1, 1, 0))) and (both === Seq((1, 1, 1), (1, 1, 1))) and (pages === none)
      }
    }

    "take the window's batch from the cookie, else the client hints, capped, and ask for the hints" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val round = roundIn(c, Phase.Open)
        val juror = c.jurors.head
        continuous(juror)
        val path = s"/gallery/round/${round.getId}/user/${juror.getId}/page/1"
        def shown(request: FakeRequest[AnyContentAsEmpty.type]): (Int, Option[String]) = {
          val result = route(app, request.signedInAs(juror, Some(c.id))).get
          (Jsoup.parse(contentAsString(result)).select(".wlx-tile[data-page-id]").size, header("Accept-CH", result))
        }
        val (byCookie, asks) = shown(FakeRequest(GET, path).withCookies(Cookie(TileBatch.CookieName, "12")))
        val (byHints, _) = shown(FakeRequest(GET, path).withHeaders("Sec-CH-Viewport-Width" -> "1440",
          "Sec-CH-Viewport-Height" -> "460"))
        val (capped, _) = shown(FakeRequest(GET, path).withCookies(Cookie(TileBatch.CookieName, "3")))
        val (byDefault, _) = shown(FakeRequest(GET, path).withCookies(Cookie(TileBatch.CookieName, "x")))
        (byCookie === 12) and (asks must beSome(TileBatch.AcceptHints)) and (byHints === 15) and
          (capped === TileBatch.Min) and (byDefault === TileBatch.Default)
      }
    }
  }

  "a gallery loading by pages" should {

    "keep its pages, without the next files' link or the window's batch; a URL's n still sizes them" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val round = roundIn(c, Phase.Open)
        val juror = c.jurors.head
        val path = s"/gallery/round/${round.getId}/user/${juror.getId}/page/1"
        val result = route(app,
          FakeRequest(GET, path).withCookies(Cookie(TileBatch.CookieName, "40"))
            .signedInAs(juror,
              Some(c.id)))
          .get
        val doc = Jsoup.parse(contentAsString(result))
        val sized = page(app, juror, c.id, path + "?n=10")
        (ids(doc).size === Pager.pageSize) and (doc.select(".wlx-tile-more, a.wlx-tile-skip").size === 0) and
          (header("Accept-CH", result) must beNone) and
          (ids(sized).size === 10) and
          (sized.select("#pagenav a[rel=next]").attr("href") must contain("n=10"))
      }
    }
  }

  "a batch's request" should {

    "be answered by the page's rules, every refusal JSON, unmarked, whatever asks for it" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val round = roundIn(c, Phase.Open)
        val v = viewers(c, series = false)
        val (juror, other) = (c.jurors.head, c.jurors(1))
        def tiles(asUser: Long, view: String = "gallery") =
          s"/$view/round/${round.getId}/user/$asUser/region/all/page/2/tiles?n=10"
        def answer(path: String, who: Option[User], in: Long, script: Boolean = true) = {
          val r = get(app, path, who, in, script)
          (status(r), contentType(r), header(TileChunk.Header, r))
        }
        val json = Some("application/json")
        // allowed: the juror's own, the organisers' of any juror's and of all of them
        val allowed = Seq(
          answer(tiles(juror.getId), Some(juror), c.id), answer(tiles(juror.getId, "byrate"), Some(juror), c.id),
          answer(tiles(juror.getId), Some(c.admin), c.id), answer(tiles(0), Some(c.organizer), c.id),
          answer(tiles(0, "byrate"), Some(c.root), c.id))
        // a juror of the contest who isn't one of the round's; an organizer who judges the open round (a conflict of
        // interest: their own votes only, as a juror's)
        val outsider = TestData.createAccount(User("outsider", Unique.email("outsider"), None, Set("jury"),
          Some("hash"), c.contest.id))
        val judgingEmail = Unique.email("judging-organizer")
        val judging = TestData.createAccount(User(judgingEmail, judgingEmail, None, Set("organizer"), Some("hash"),
          c.contest.id))
        TestData.addRoundUsers(round, Seq(RoundUser(round.getId, judging.getId, "jury", active = true)))
        // refused: signed out, another contest's admin, an inactive membership, another juror's or all the jurors'
        // votes for a juror, a juror of the contest not of the round (on their own list and on another juror's), an
        // organizer who judges the round on another juror's and all the jurors' votes, not a juror of the round, a
        // round or a cursor that isn't
        val refused = Seq(
          answer(tiles(outsider.getId), Some(outsider), c.id) -> FORBIDDEN,
          answer(tiles(juror.getId), Some(outsider), c.id) -> FORBIDDEN,
          answer(tiles(juror.getId), Some(judging), c.id) -> FORBIDDEN,
          answer(tiles(0), Some(judging), c.id) -> FORBIDDEN,
          answer(tiles(juror.getId), None, c.id) -> UNAUTHORIZED,
          answer(tiles(juror.getId), v.otherAdmin.user, v.other.id) -> FORBIDDEN,
          answer(tiles(juror.getId), v.inactive.user, c.id) -> FORBIDDEN,
          answer(tiles(other.getId), Some(juror), c.id) -> FORBIDDEN,
          answer(tiles(0), Some(juror), c.id) -> FORBIDDEN,
          answer(tiles(0, "byrate"), Some(juror), c.id) -> FORBIDDEN,
          answer(tiles(c.organizer.getId), Some(c.admin), c.id) -> NOT_FOUND,
          answer(s"/gallery/round/987654321/user/${juror.getId}/region/all/page/2/tiles", Some(juror), c.id) ->
            NOT_FOUND,
          answer(tiles(juror.getId) + "&after=not-a-cursor", Some(juror), c.id) -> BAD_REQUEST,
          answer(tiles(juror.getId) + "&before=not-a-cursor", Some(juror), c.id) -> BAD_REQUEST,
          // a navigation to a batch's URL: still JSON, a batch is never a page
          answer(tiles(other.getId), Some(juror), c.id, script = false) -> FORBIDDEN
        )
        forall(allowed)(a => a === ((OK, Some("text/html"), Some("1")))) and
          forall(refused) { case (a, expected) => a === ((expected, json, None)) }
      }
    }

    "show a juror only their own votes: another juror's cursor goes nowhere in their list" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val round = roundIn(c, Phase.Open)
        val (juror, other) = (c.jurors.head, c.jurors(1))
        continuous(other)
        val doc = page(app, other, c.id, s"/gallery/round/${round.getId}/user/${other.getId}/page/1?n=10")
        // the other juror's batch URL, with their cursor, asked by the juror: refused; on the juror's own list the
        // cursor (of another juror) isn't one of it
        val othersChunk = nextChunk(doc).get
        val cursor = othersChunk.substring(othersChunk.indexOf("after=") + "after=".length).takeWhile(_ != '&')
        val asked = get(app, othersChunk, Some(juror), c.id)
        val own =
          get(app, s"/gallery/round/${round.getId}/user/${juror.getId}/region/all/page/2/tiles?n=10&after=$cursor",
            Some(juror), c.id)
        (status(asked) === FORBIDDEN) and (status(own) === BAD_REQUEST)
      }
    }

    "show a juror only their own votes: another juror's earlier files' cursor goes nowhere in their list" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val round = roundIn(c, Phase.Open)
        val (juror, other) = (c.jurors.head, c.jurors(1))
        // the cursors from root's view of each juror's list, the trial on (the control's only viewer)
        val viewer = trial(c)
        val doc = page(app, viewer, c.id, s"/gallery/round/${round.getId}/user/${other.getId}/page/2?n=10")
        val othersEarlier = earlierChunk(doc).get
        val cursor = othersEarlier.substring(othersEarlier.indexOf("before=") + "before=".length).takeWhile(_ != '&')
        val asked = get(app, othersEarlier, Some(juror), c.id)
        val own = get(app,
          s"/gallery/round/${round.getId}/user/${juror.getId}/region/all/page/1/tiles?n=10&before=$cursor", Some(juror),
          c.id)
        // the juror's own cursor, both ways at once: refused, one place only
        continuous(juror)
        val jurors = page(app, viewer, c.id, s"/gallery/round/${round.getId}/user/${juror.getId}/page/2?n=10")
        val mine = earlierChunk(jurors).get
        val both = get(app, mine + "&after=" + mine.substring(mine.indexOf("before=") + "before=".length), Some(juror),
          c.id)
        (status(asked) === FORBIDDEN) and (contentType(asked) must beSome("application/json")) and
          (status(own) === BAD_REQUEST) and (status(both) === BAD_REQUEST) and
          (status(get(app, mine, Some(juror), c.id)) === OK)
      }
    }

    "set no cookie and switch no contest" in {
      testDbApp { app =>
        val c = phaseContest(files = Files)
        val round = roundIn(c, Phase.Open)
        val elsewhere = phaseContest(name = "WLE")
        val path = s"/byrate/round/${round.getId}/user/0/region/all/page/2/tiles?n=10&sort=file"
        // root, whose session is in another contest
        val result = get(app, path, Some(c.root), elsewhere.id)
        (status(result) === OK) and (cookies(result).toSeq must beEmpty) and
          (header(SET_COOKIE, result) must beNone) and
          // a session's cookie (the contest switched) is the result's new session until the server bakes it in
          (await(result).newSession must beNone)
      }
    }
  }

  "TileBatch" should {

    "take a URL's or the window's size of up to four digits, capped, and none for pages" in {
      (TileBatch.parse("24") === Some(24)) and (TileBatch.parse("5") === Some(TileBatch.Min)) and
        (TileBatch.parse("9999") === Some(TileBatch.Max)) and (TileBatch.parse("12345") must beNone) and
        (TileBatch.parse("-3") must beNone) and (TileBatch.parse("1e3") must beNone) and
        (TileBatch.parse("") must beNone) and
        (TileBatch.ofViewport(1440, 900) === 25) and (TileBatch.ofViewport(390, 844) === TileBatch.Min) and
        (TileBatch.ofViewport(3840, 2160) === TileBatch.Max) and
        (TileBatch.of(FakeRequest(GET, "/?n=30"), continuous = false) === Some(30)) and
        (TileBatch.of(FakeRequest(GET, "/"), continuous = false) must beNone) and
        (TileBatch.of(FakeRequest(GET, "/"), continuous = true) === Some(TileBatch.Default)) and
        (TileBatch.of(FakeRequest(GET, "/?n=30").withCookies(Cookie(TileBatch.CookieName, "12")),
          continuous = true) === Some(30))
    }

    "size the round form's cut link's page by the viewer's batch, and carry it" in {
      (CutPicker.viewUrl(7, None, 25, Some(10)) ===
        "/byrate/round/7/user/0/page/3?sort=rate&n=10&cut=25#cut") and
        (CutPicker.viewUrl(7, None, 25) === "/byrate/round/7/user/0/page/2?sort=rate&cut=25#cut")
    }
  }
}
