package controllers

import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, Image, Vote}
import play.api.Application
import play.api.mvc.{Cookie, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** A juror's own gallery: where it starts, its order (file order unless the juror chose by
  * rate, remembered in a cookie) and its tabs by vote. Through the router, as the browser opens
  * it.
  */
class GalleryOrderSpec extends PlaySpecification with PlayTestDb {

  sequential

  private case class Fixture(contest: ContestJury, juror: User, round: Round, pageIds: Seq[Long])

  /** A round of `rates` with 20 of the juror's files, unrated, page ids 1..20 in file order. */
  private def fixture(rates: Rates = Round.ratesById(5)): Fixture = {
    val contest = contestDao.create(None, "Wiki Loves Monuments", 2026, "Ukraine")
    val juror = userDao.create(User("Juror", "juror@example.com", None, Set("jury"), contestId = contest.id))
    val round = roundDao.create(Round(None, 1, None, contest.getId, rates = rates, active = true))
    round.addUsers(Seq(RoundUser(round.getId, juror.getId, "jury", active = true)))
    val images = (1 to 20).map(i => Image(i.toLong, s"File:Image$i.jpg", None, None, 640, 480, Some(f"80-361-$i%04d")))
    imageDao.batchInsert(images)
    selectionDao.batchInsert(images.map(image => Vote(image, juror, round, 0)))
    Fixture(contest, juror, round, images.map(_.pageId))
  }

  private def get(path: String, f: Fixture, cookies: Cookie*)(implicit app: Application): Future[Result] =
    route(app, FakeRequest(GET, path).withSession(Secured.UserName -> f.juror.email)
      .withCookies(cookies: _*).withHeaders(ACCEPT -> "text/html").withCSRFToken).get

  private def page(path: String, f: Fixture, cookies: Cookie*)(implicit app: Application): String = {
    val result = get(path, f, cookies: _*)
    status(result) === OK
    contentAsString(result)
  }

  private def tiles(page: String): List[Long] =
    """(?:data-pageId|class="gallerybox" id)="(\d+)"""".r.findAllMatchIn(page).map(_.group(1).toLong).toList

  /** A Votes menu item's link and count, by its name (the icons before it aside). */
  private def votesItem(page: String, name: String): Option[(String, Int)] =
    NavMenus.votes(org.jsoup.Jsoup.parse(page)).find(_.name == name).flatMap(i => i.href.zip(i.count))

  private def gallery(f: Fixture, query: String = "") = s"/gallery/round/${f.round.getId}/user/${f.juror.getId}/page/1$query"

  "a juror [J-12, J-13, J-15]" should {

    "start on all their files, in file order" in {
      testDbApp { implicit app =>
        val f = fixture()
        val start = route(app, FakeRequest(GET, "/").withSession(Secured.UserName -> f.juror.email)).get
        redirectLocation(start) === Some(gallery(f, "?sort=file"))
      }
    }

    "page through their files by previous and next, with the files shown of how many" in {
      testDbApp { implicit app =>
        val f = fixture()
        VoteJdbc.rate(f.pageIds(0), f.juror.getId, f.round.getId, 5)
        val first = page(gallery(f), f)
        first must contain("1–15 of 20")
        first must contain(s"""href="/gallery/round/${f.round.getId}/user/${f.juror.getId}/page/2?sort=file" rel="next"""")
        first must not contain "rel=\"prev\""
        val second = page(gallery(f).replace("/page/1", "/page/2"), f)
        second must contain("16–20 of 20")
        second must contain("rel=\"prev\"")
        second must not contain "rel=\"next\""
        // the first and the last page, and a page by its number (pager-jump.js)
        val pages = s"/gallery/round/${f.round.getId}/user/${f.juror.getId}/page"
        first must contain(s"""href="$pages/2?sort=file" rel="last"""")
        first must not contain "rel=\"first\""
        first must contain(s"""data-page-url="$pages/{page}?sort=file"""")
        first must contain("""max="2"""")
        first must contain("""style="width: calc(2ch + 14px)"""") // the last page's one digit, and one more
        second must contain(s"""href="$pages/1?sort=file" rel="first"""")
        second must not contain "rel=\"last\""
        // the Rated tab's list: the files the filter lists, not all the juror's
        page(gallery(f, "?filter=rated"), f) must not contain "id=\"pagenav\""
        page(gallery(f, "?filter=unrated"), f) must contain("1–15 of 19")
      }
    }

    "see a file they rate keep its place, which by rate moved to the top" in {
      testDbApp { implicit app =>
        val f = fixture()
        VoteJdbc.rate(f.pageIds(9), f.juror.getId, f.round.getId, 5)

        tiles(page(gallery(f), f)) === f.pageIds.take(15).toList
        tiles(page(gallery(f, "?sort=rate"), f)).head === f.pageIds(9)
      }
    }

    "have their chosen order remembered, and kept when the URL names none" in {
      testDbApp { implicit app =>
        val f = fixture()
        VoteJdbc.rate(f.pageIds(9), f.juror.getId, f.round.getId, 5)

        val chosen = get(gallery(f, "?sort=rate"), f)
        val cookie = cookies(chosen).get(RoundList.SortCookie)
        cookie.map(_.value) === Some("rate")
        cookie.flatMap(_.maxAge) must beSome(be_>(0))
        cookie.map(_.secure) === Some(false) // as the session cookie in the tests

        tiles(page(gallery(f), f, cookie.get)).head === f.pageIds(9)
        // the URL's order wins, and becomes the remembered one
        cookies(get(gallery(f, "?sort=file"), f, cookie.get)).get(RoundList.SortCookie).map(_.value) === Some("file")
        // nothing to remember without a chosen order, or the same one
        cookies(get(gallery(f), f)).get(RoundList.SortCookie) must beNone
        cookies(get(gallery(f, "?sort=rate"), f, cookie.get)).get(RoundList.SortCookie) must beNone
      }
    }

    "have their order remembered in a Secure cookie when the session cookie is (production)" in {
      implicit val cfg: Map[String, String] = Map("play.http.session.secure" -> "true")
      testDbApp { implicit app =>
        // a fresh app with this config: the shared one's truncation doesn't run
        SharedTestDb.truncateAll()
        val f = fixture()
        val cookie = cookies(get(gallery(f, "?sort=rate"), f)).get(RoundList.SortCookie)
        cookie.map(_.value) === Some("rate")
        cookie.map(_.secure) === Some(true)
      }
    }

    "have Votes choices for all, unrated and rated files, and a choice of order, keeping the order" in {
      testDbApp { implicit app =>
        val f = fixture()
        VoteJdbc.rate(f.pageIds(9), f.juror.getId, f.round.getId, 5)
        val html = page(gallery(f, "?filter=unrated"), f).replace("&amp;", "&")
        val base = s"/gallery/round/${f.round.getId}/user/${f.juror.getId}/page/1"

        votesItem(html, "All") === Some((s"$base?sort=file", 20))
        votesItem(html, "Unrated") === Some((s"$base?filter=unrated&sort=file", 19))
        votesItem(html, "Rated") === Some((s"$base?filter=rated&sort=file", 1))
        // the unrated choice is the page's, on the Votes button without the unrated suffix (D1)
        NavMenus.current(org.jsoup.Jsoup.parse(html), "votes-menu").flatMap(_.href) === Some(s"$base?filter=unrated&sort=file")
        NavMenus.button(org.jsoup.Jsoup.parse(html), "votes-menu") === Some("Votes: Unrated 19")
        // on all files the button adds how many are left to rate in this list
        NavMenus.button(org.jsoup.Jsoup.parse(page(gallery(f), f)), "votes-menu") === Some("Votes: All 20 · 19 unrated")
        NavMenus.button(org.jsoup.Jsoup.parse(page(gallery(f, "?filter=rated"), f)), "votes-menu") === Some("Votes: Rated 1")
        // a rated round's icons: the unrated's circle, the rated's star, both on All, on the
        // button as on its items
        def icons(h: String, at: String) =
          org.jsoup.Jsoup.parse(h).select(s"#votes-menu $at > span[aria-hidden=true] > i").asScala.map(_.className).toSeq
        icons(html, "> button") === Seq("bi bi-circle wlx-vote-icon-unrated")
        icons(page(gallery(f), f), "> button") === Seq("bi bi-circle wlx-vote-icon-unrated", "bi bi-star-fill")
        // All's two squeezed into one icon's box on a diagonal (main.css wlx-vote-icons-rated)
        org.jsoup.Jsoup.parse(page(gallery(f), f)).select("#votes-menu > button > span").first.className ===
          "wlx-vote-icons wlx-vote-icons-rated wlx-lead-icon"
        icons(html, ".dropdown-item") ===
          Seq("bi bi-circle wlx-vote-icon-unrated", "bi bi-star-fill", "bi bi-circle wlx-vote-icon-unrated", "bi bi-star-fill")
        // no choice of order on the unrated tab, where every file has the same (no) rate; the
        // all files tab has it
        html must not(contain(s"""href="$base?filter=unrated&sort=rate""""))
        page(gallery(f), f).replace("&amp;", "&") must contain(s"""href="$base?sort=rate"""")
      }
    }

    "have no By my rating on tabs of one rate, In file order shown (as text on the unrated tab), and keep it for the other tabs" in {
      testDbApp { implicit app =>
        val f = fixture(Round.binaryRound)
        // selected: 5, 2 and 12 (file order 2, 5, 12); rejected: 3
        Seq(4, 1, 11).foreach(i => VoteJdbc.rate(f.pageIds(i), f.juror.getId, f.round.getId, 1))
        VoteJdbc.rate(f.pageIds(2), f.juror.getId, f.round.getId, -1)
        def html(query: String) = page(gallery(f, query), f).replace("&amp;", "&")
        def hasRateOrder(h: String) = h.contains("By my rating")
        // the plain "In file order" in the menu's place, not a menu: the unrated tab's (the
        // selected and rejected have a menu of file order and by vote time, VoteTimeOrderSpec)
        def fixedOrder(h: String) = {
          val label = org.jsoup.Jsoup.parse(h).select("nav span.gallery-order-fixed")
          label.size == 1 && label.text == "In file order" &&
            !label.parents.eachAttr("class").toString.contains("dropdown") &&
            (0 until label.parents.size).forall(i => !Set("a", "button").contains(label.parents.get(i).tagName))
        }
        val base = s"/gallery/round/${f.round.getId}/user/${f.juror.getId}/page/1"

        // all files by rate: the selected first, the option shown and current
        val all = html("?sort=rate")
        val selectedFirst = Seq(1, 4, 11).map(f.pageIds)
        // the selected tab from there: its link keeps the order; no option, file order
        val selectedLink = s"$base?filter=selected&sort=rate"
        val selected = html("?filter=selected&sort=rate")
        // the all files tab from the selected one: by rate again, the option current
        val allLink = s"$base?sort=rate"
        val back = html("?sort=rate")

        (hasRateOrder(all) must beTrue) and
          (tiles(all).take(3) === selectedFirst.toList) and
          (NavMenus.votes(org.jsoup.Jsoup.parse(all)).find(_.name == "Selected").map(i => (i.href, i.count)) ===
            Some((Some(selectedLink), Some(3)))) and
          // the selected tinted on the button, no unrated suffix there
          (org.jsoup.Jsoup.parse(selected).select("#votes-menu.vote-selected").size === 1) and
          (NavMenus.button(org.jsoup.Jsoup.parse(selected), "votes-menu") === Some("Votes: Selected 3")) and
          (hasRateOrder(selected) must beFalse) and
          (fixedOrder(selected) must beFalse) and (fixedOrder(all) must beFalse) and
          // the Votes menu's current item keeps the order chosen for the other tabs; the order
          // menu's current item is file order (a tab of one rate has no by rate)
          (NavMenus.current(org.jsoup.Jsoup.parse(selected), "votes-menu").flatMap(_.href) === Some(selectedLink)) and
          (selected must contain("""<a class="dropdown-item active" aria-current="page" href="""" + base + "?filter=selected&sort=file\">")) and
          (fixedOrder(html("?filter=rejected&sort=rate")) must beFalse) and
          (fixedOrder(html("?filter=unrated")) must beTrue) and
          (tiles(selected) === selectedFirst.toList) and
          (votesItem(selected, "All") === Some((s"$allLink", 20))) and
          (hasRateOrder(html("?filter=rejected&sort=rate")) must beFalse) and
          (hasRateOrder(html("?filter=unrated")) must beFalse) and
          (back must contain(s"""<a class="dropdown-item active" aria-current="page" href="$base?sort=rate">""")) and
          (tiles(back).take(3) === selectedFirst.toList) and
          // the remembered order stays by rate: visiting a tab of one rate doesn't change it
          (cookies(get(gallery(f, "?filter=selected&sort=rate"), f, Cookie(RoundList.SortCookie, "rate")))
            .get(RoundList.SortCookie) must beNone)
      }
    }

    "keep By my rating on a rated round's all and rated files, not its unrated ones, and carry it" in {
      testDbApp { implicit app =>
        val f = fixture()
        VoteJdbc.rate(f.pageIds(9), f.juror.getId, f.round.getId, 5)
        val base = s"/gallery/round/${f.round.getId}/user/${f.juror.getId}/page/1"
        val unrated = page(gallery(f, "?filter=unrated&sort=rate"), f).replace("&amp;", "&")
        val back = page(gallery(f, "?sort=rate"), f).replace("&amp;", "&")
        (page(gallery(f), f) must contain("By my rating")) and
          (page(gallery(f, "?filter=rated"), f) must contain("By my rating")) and
          (unrated must not(contain("By my rating"))) and
          (unrated must contain("""<span class="navbar-text d-block px-2 gallery-order-fixed">In file order</span>""")) and
          (page(gallery(f, "?filter=rated"), f) must not(contain("gallery-order-fixed"))) and
          (back must not(contain("gallery-order-fixed"))) and
          // file order there (the rated file is not in it), the order kept for the other tabs
          (tiles(unrated).take(3) === f.pageIds.filterNot(_ == f.pageIds(9)).take(3).toList) and
          (votesItem(unrated, "All") === Some((s"$base?sort=rate", 20))) and
          (votesItem(unrated, "Rated") === Some((s"$base?filter=rated&sort=rate", 1))) and
          (back must contain(s"""<a class="dropdown-item active" aria-current="page" href="$base?sort=rate">""")) and
          (tiles(back).head === f.pageIds(9))
      }
    }

    "have a binary round's Votes choices: all, unrated, selected and rejected, the two tinted" in {
      testDbApp { implicit app =>
        val f = fixture(Round.binaryRound)
        VoteJdbc.rate(f.pageIds(0), f.juror.getId, f.round.getId, 1)
        VoteJdbc.rate(f.pageIds(1), f.juror.getId, f.round.getId, -1)
        val html = page(gallery(f), f).replace("&amp;", "&")
        val base = s"/gallery/round/${f.round.getId}/user/${f.juror.getId}/page/1"

        votesItem(html, "All") === Some((s"$base?sort=file", 20))
        votesItem(html, "Unrated") === Some((s"$base?filter=unrated&sort=file", 18))
        NavMenus.votes(org.jsoup.Jsoup.parse(html)).flatMap(_.href).drop(2) ===
          Seq(s"$base?filter=selected&sort=file", s"$base?filter=rejected&sort=file")
        NavMenus.votes(org.jsoup.Jsoup.parse(html)).map(i => (i.name, i.count)) ===
          Seq("All" -> Some(20), "Unrated" -> Some(18), "Selected" -> Some(1), "Rejected" -> Some(1))
        // each item's icon (✓ selected, ✗ rejected, an empty circle unrated, all three on All)
        // carries the tint, the text keeps its colour; hidden from screen readers
        val items = org.jsoup.Jsoup.parse(html).select("#votes-menu .dropdown-item").asScala.toSeq
        items.map(_.select("> span[aria-hidden=true] > i").asScala.map(_.className).toSeq) === Seq(
          Seq("bi bi-circle wlx-vote-icon-unrated", "bi bi-check-lg wlx-vote-icon-selected", "bi bi-x-lg wlx-vote-icon-rejected"),
          Seq("bi bi-circle wlx-vote-icon-unrated"),
          Seq("bi bi-check-lg wlx-vote-icon-selected"),
          Seq("bi bi-x-lg wlx-vote-icon-rejected"))
        org.jsoup.Jsoup.parse(html).select("#votes-menu [class*=thumbs]").size === 0
      }
    }

    "switch rounds of the other kind with one of the round's Votes choices current, all files for the other kind's filter" in {
      testDbApp { implicit app =>
        val f = fixture()
        val binary = roundDao.create(Round(None, 2, None, f.contest.getId, rates = Round.binaryRound, active = true))
        binary.addUsers(Seq(RoundUser(binary.getId, f.juror.getId, "jury", active = true)))
        selectionDao.batchInsert(f.pageIds.map(id => Vote(id, f.juror.getId, binary.getId)))
        VoteJdbc.rate(f.pageIds(0), f.juror.getId, binary.getId, 1)
        VoteJdbc.rate(f.pageIds(0), f.juror.getId, f.round.getId, 5)
        def base(r: Round) = s"/gallery/round/${r.getId}/user/${f.juror.getId}/page/1"
        // the Votes menu's current choice: its name
        def activeTabs(html: String) = NavMenus.current(org.jsoup.Jsoup.parse(html), "votes-menu").map(_.name).toList
        // the round menu's link to the round
        def menuLink(html: String, r: Round) =
          s"""href="(${base(r)}[^"]*)"""".r.findAllMatchIn(html).map(_.group(1)).toList

        val fromBinary = page(base(binary) + "?filter=selected", f).replace("&amp;", "&")
        activeTabs(fromBinary) === List("Selected")
        menuLink(fromBinary, f.round) === List(base(f.round) + "?sort=file")
        activeTabs(page(base(f.round) + "?sort=file", f)) === List("All")

        val fromRated = page(base(f.round) + "?filter=rated", f).replace("&amp;", "&")
        activeTabs(fromRated) === List("Rated")
        menuLink(fromRated, binary) === List(base(binary) + "?sort=file")
        activeTabs(page(base(binary) + "?sort=file", f)) === List("All")

        // a URL with the other kind's filter
        activeTabs(page(base(f.round) + "?filter=selected", f)) === List("All")
        activeTabs(page(base(binary) + "?filter=rated", f)) === List("All")
      }
    }
  }

  "an organiser who has no files in the round" should {
    "see a juror's gallery without tabs of their own, ordered by the juror's votes (VoteTimeOrderSpec)" in {
      testDbApp { implicit app =>
        val f = fixture()
        val organizer = userDao.create(User("Organizer", "org@example.com", None, Set("organizer"), contestId = f.contest.id))
        val result = route(app, FakeRequest(GET, gallery(f)).withSession(Secured.UserName -> organizer.email)
          .withHeaders(ACCEPT -> "text/html").withCSRFToken).get
        status(result) === OK
        val html = contentAsString(result)
        html must not(contain("""All <span class="wlx-menu-count">0</span>"""))
        // no own menu: the viewed juror's, by rating, not "my" rating
        html must not(contain("By my rating"))
        html must contain("By rating")
      }
    }
  }

  "a juror's vote in the large view [J-20]" should {

    // the vote form, its field naming the page's rating, the round's (every vote names it)
    def vote(f: Fixture, pageId: Long, rate: Int, query: String)(implicit app: Application): Future[Result] =
      route(app, FakeRequest(POST, s"/large/round/${f.round.getId}/pageid/$pageId/select/$rate$query")
        .withSession(Secured.UserName -> f.juror.email)
        .withFormUrlEncodedBody(LargeViewController.RatesField -> f.round.rates.id.toString).withCSRFToken).get

    "say nothing in file order, where it moves nothing" in {
      testDbApp { implicit app =>
        val f = fixture()
        val result = vote(f, f.pageIds(9), 4, "?sort=file")
        redirectLocation(result) === Some(s"/large/round/${f.round.getId}/user/${f.juror.getId}/pageid/${f.pageIds(10)}?sort=file")
        flash(result).get(MovedVote.Key) must beNone
      }
    }

    "say by rate that the file moved, the next large view linking it, not as a dialog" in {
      testDbApp { implicit app =>
        val f = fixture()
        val result = vote(f, f.pageIds(9), 4, "?sort=rate")
        val next = redirectLocation(result).get
        next === s"/large/round/${f.round.getId}/user/${f.juror.getId}/pageid/${f.pageIds(10)}?sort=rate"
        val moved = flash(result).get(MovedVote.Key)
        moved === Some(s"${f.pageIds(9)}:moved:4")

        val html = contentAsString(route(app, FakeRequest(GET, next).withSession(Secured.UserName -> f.juror.email)
          .withFlash(MovedVote.Key -> moved.get).withHeaders(ACCEPT -> "text/html").withCSRFToken).get)
        html must contain("id=\"vote-moved\"")
        html must contain("The image you rated (★ 4) moved to its place by rating.")
        html.replace("&amp;", "&") must contain(
          s"""href="/large/round/${f.round.getId}/user/${f.juror.getId}/pageid/${f.pageIds(9)}?sort=rate">View it</a>""")
        html must not(contain("modal"))
      }
    }
  }

  "the pages with a juror's votes [J-24]" should {
    // Back after a vote loads them again instead of showing the old votes from a cache
    "never be cached: the galleries, the file list and the large view" in {
      testDbApp { implicit app =>
        val f = fixture()
        val (r, u, p) = (f.round.getId, f.juror.getId, f.pageIds.head)
        val binary = {
          val round = roundDao.create(Round(None, 2, None, f.contest.getId, rates = Round.binaryRound, active = true))
          round.addUsers(Seq(RoundUser(round.getId, u, "jury", active = true)))
          selectionDao.batchInsert(Seq(Vote(p, u, round.getId, 0)))
          round.getId
        }
        Seq(
          s"/gallery/round/$binary/user/$u/page/1",
          s"/gallery/round/$r/user/$u/page/1",
          s"/byrate/round/$r/user/$u/page/1",
          s"/query?module=byrate&round=$r&user=$u",
          s"/filelist/round/$r/user/$u/page/1",
          s"/large/round/$r/user/$u/pageid/$p",
          s"/large/round/$binary/user/$u/pageid/$p"
        ).map { path =>
          val result = get(path, f)
          (path, status(result), header(CACHE_CONTROL, result)) === ((path, OK, Some("no-store")))
        }.reduce(_ and _)
      }
    }
  }
}
