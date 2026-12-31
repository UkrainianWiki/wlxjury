package controllers
package contest

import db.scalikejdbc._
import org.jsoup.Jsoup
import play.api.Application
import play.api.libs.json.JsObject
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.imports.{ContestCountries, DeletedFiles}
import services.{FakeWikimedia, LocalImageCacheService}
import testkit.SharedWikimedia
import testkit.SharedWikimedia.Fakes
import testkit.TestData
import testkit.Unique
import testkit.{AppDbSpec, SerialGroup}
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

import java.nio.file.Files
import scala.jdk.CollectionConverters._

/** The contest's files, those deleted on Commons too, and a round's deleted ones; and the
  * round statistics' count of them.
  */
class ContestFilesPageSpec extends AppDbSpec with SerialGroup {
  override protected def serialReason: String =
    "builds and stops a Play app of its own and empties the tables inside an example or a fixture"

  private def image(id: Long, name: String) =
    Image(id, s"File:$name.jpg", Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$name.jpg"), None, 800, 600)

  private case class Fixture(contest: ContestJury, admin: User, organizer: User, juror: User, open: Long, finished: Long,
      pages: Seq[Long]) {

    /** The page id of file `n` (1 to 18): Kept.jpg 1, Gone.jpg 2, the files the examples add from 3 up, in order. */
    def p(n: Int): Long = pages(n - 1)
  }

  /** Kept.jpg and Gone.jpg in the contest's category, voted on in an open and a finished
    * round; Gone.jpg deleted on Commons: its votes of the open round moved aside, those of
    * the finished one kept. Their page ids, and those of the files an example adds, unique (18 in a row).
    */
  private def fixture(): Fixture = {
    implicit val contest: ContestJury = newContest()
    // signed in by email: an address, else it is taken for a wiki account
    def user(role: String) =
      TestData.createAccount(User(role, Unique.email(role), None, Set(role), contestId = contest.id))
    val Seq(admin, organizer, juror) = Seq("admin", "organizer", "jury").map(user)
    val open = TestData.insertRound(Round(None, 1, None, contest.getId, createdAt = now, active = true)).getId
    val finished = TestData.insertRound(Round(None, 2, None, contest.getId, createdAt = now, active = false)).getId
    val pages = Unique.pageIds(18)
    val files = Seq(image(pages(0), "Kept"), image(pages(1), "Gone"))
    TestData.insertImages(files)
    for (pageId <- files.map(_.pageId); round <- Seq(open, finished))
      TestData.insertVote(pageId, rate = 1, juryId = juror.getId, roundId = round)
    TestData.addToContestCategory(contest.getId, files)
    DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(pages(1))))
    Fixture(contest, admin, organizer, juror, open, finished, pages)
  }

  /** A juror of another contest, never of the fixture's. */
  private def otherContestJuror(): User = {
    val other = newContest()
    TestData.createAccount(User("stranger", Unique.email("stranger"), None, Set("jury"), contestId = other.id))
  }

  /** Adds files to the contest's category. */
  private def addFiles(contest: ContestJury, files: Seq[Image]): Unit = {
    TestData.addContestFiles(contest.getId, files)
    RegionCountCache.clear() // written past the cache's invalidation (an import's)
  }

  private def get(path: String, user: User)(implicit app: Application): (Int, String) = {
    // with a CSRF token, for the forms of the round statistics
    val result = route(app, FakeRequest(GET, path).withSession(Secured.UserName -> user.email).withCSRFToken).get
    (status(result), contentAsString(result))
  }

  /** The ids of the files the page's tiles show, in order (snippets/galleryTile). */
  private def tiles(page: String): List[Long] =
    """class="wlx-tile [^"]*" data-page-id="(\d+)"""".r.findAllMatchIn(page).map(_.group(1).toLong).toList

  /** Makes the contest one of monuments, whose files pages have regions, as its galleries do. */
  private def byMonuments(contest: ContestJury): Unit =
    sql"UPDATE contest_jury SET monument_id_template = 'UkrainianMonument' WHERE id = ${contest.getId}".update()

  /** Files 3 to 8 in the contest's category: the odd ones in region 07, the even ones in 14;
    * 5 and 6 deleted on Commons.
    */
  private def addRegionFiles(f: Fixture): Unit = {
    addFiles(f.contest,
      (3 to 8).map(n =>
        image(f.p(n), s"File$n").copy(monumentId = Some(s"${if (n % 2 == 1) "07" else "14"}-101-000$n"))))
    DB.localTx { implicit s => DeletedFiles.markDeleted(Seq(f.p(5), f.p(6))) }
  }

  /** A script request (region-menu.js's), signed in or not. */
  private def script(path: String, user: Option[User])(implicit app: Application) = {
    val r = FakeRequest(GET, path).withHeaders("X-Requested-With" -> "XMLHttpRequest")
    route(app, user.fold(r)(u => r.withSession(Secured.UserName -> u.email))).get
  }

  /** The places of the page's menu of that id, as region-menu.js reads them when it is opened:
    * name, files' count and URL.
    */
  private def menuPlaces(page: String, menuId: String, user: User)(implicit app: Application)
      : Seq[(String, Option[Int], String)] = {
    val url = s"""id="$menuId" data-regions-url="([^"]*)"""".r.findFirstMatchIn(page).get.group(1).replace("&amp;", "&")
    val result = script(url, Some(user))
    status(result) === OK
    (contentAsJson(result) \ "regions").as[Seq[JsObject]]
      .map(r => ((r \ "name").as[String], (r \ "count").asOpt[Int], (r \ "url").as[String]))
  }

  /** The places with files: URL -> count. */
  private def counted(places: Seq[(String, Option[Int], String)]): Map[String, Int] =
    places.collect { case (_, Some(n), url) if n > 0 => url -> n }.toMap

  /** The href of the large view's button of that title. */
  private def button(page: String, title: String): Option[String] =
    s"""href="([^"]*)" title="$title""".r.findFirstMatchIn(page).map(_.group(1).replace("&amp;", "&"))

  "the contest files page [A-12]" should {

    "show all the contest's files, those deleted on Commons marked" in {
      testDbApp { implicit app =>
        val f = fixture()
        val (code, page) = get(s"/contest/${f.contest.getId}/files", f.admin)

        code === OK
        page must contain("All files<span class=\"wlx-count\"> 2</span>")
        page must contain("Deleted on Commons<span class=\"wlx-count\"> 1</span>")
        page must contain("Kept.jpg")
        page must contain("Gone.jpg")
        tiles(page) === List(f.p(1), f.p(2))
        // the deleted file's mark on its tile, and on no other
        val marked = Jsoup.parse(page).select(".wlx-tile:has(.wlx-deleted-label)").asScala.map(_.attr("data-page-id"))
        marked.toList === List(f.p(2).toString)
        Jsoup.parse(page).select(".wlx-deleted-label").text must beMatching(
          """Deleted on Commons \d{4}-\d{2}-\d{2}\b.*""")
        page must contain("/wikipedia/commons/thumb/a/ab/Gone.jpg/") // its cached thumbnail
        // the last-viewed mark's label (file-anchor.js), on the tiles' list
        Jsoup.parse(page).select("#contest-tiles").attr("data-last-viewed-text") === "Last viewed"
      }
    }

    "be laid out as a round's gallery: dark, the pager in the navbar, the shared tiles opening the large view" in {
      testDbApp { implicit app =>
        val f = fixture()
        addFiles(f.contest, (3 to 18).map(n => image(f.p(n), s"File$n")))
        val (_, page) = get(s"/contest/${f.contest.getId}/files", f.admin)

        // the sticky top bar (main.css wlx-topbar-sticky, topbar.js)
        page must contain("""<body class="gallery wlx-topbar-sticky">""")
        page must contain("javascripts/topbar.js")
        // the shared tiles (no unitegallery, no gallery-init.js), gallery-tiles.js for a thumbnail that fails: no votes
        // on them, and no tile-votes.js
        val doc = Jsoup.parse(page)
        doc.select("#contest-tiles.wlx-tiles > .wlx-tile").size === 15
        page must contain("javascripts/gallery-tiles.js")
        page must not contain "javascripts/unitegallery.js"
        page must not contain "javascripts/gallery-init.js"
        page must not contain "javascripts/tile-votes.js"
        page must not contain "id=\"gallery\""
        // the pager in the navbar, above the page's content
        page.indexOf("""id="pagenav"""") must be_>(page.indexOf("<nav class=\"navbar"))
        page.indexOf("""id="pagenav"""") must be_<(page.indexOf("id=\"contest-files-head\""))
        // its group, after the Loading files menu, named for the pager (views.PagerGroup)
        doc.select("nav .wlx-nav-pager > li").asScala.map(_.id).headOption === Some("tile-loading-menu")
        doc.select("nav .wlx-nav-pager").attr("aria-label") === "Pages"
        doc.selectFirst(s".wlx-tile[data-page-id=${f.p(1)}] > a.wlx-tile-link").attr("href") ===
          s"/contest/${f.contest.getId}/files/${f.p(1)}"
        // votes = none: no rate, no vote buttons, no stars, no caption
        (doc.select("[data-rate], .wlx-tile button, .wlx-byrate-stars, .rank-line").size === 0)
      }
    }

    "link a deleted file's page on Commons by its encoded title, and the page to ask for its undeletion" in {
      testDbApp { implicit app =>
        val f = fixture()
        addFiles(f.contest, Seq(image(f.p(3), "Who is this?")))
        DB.localTx { implicit s => DeletedFiles.markDeleted(Seq(f.p(3))) }
        val (_, page) = get(s"/contest/${f.contest.getId}/files", f.admin)

        val doc = Jsoup.parse(page)
        def marks(n: Int) = doc.select(s".wlx-tile[data-page-id=${f.p(n)}] > .wlx-tile-marks a").asScala.toList
          .map(a => a.attr("href") -> a.attr("target"))
        val undelete = "https://commons.wikimedia.org/wiki/Commons:Undeletion_requests" -> "_blank"
        (marks(3) === List("https://commons.wikimedia.org/wiki/File%3AWho_is_this%3F.jpg" -> "_blank", undelete)) and
          (marks(2) === List("https://commons.wikimedia.org/wiki/File%3AGone.jpg" -> "_blank", undelete)) and
          (marks(1) === Nil) // a kept file's tile opens its large view only
      }
    }

    "give a tile's image its title as text, so markup and quotes in it stay text" in {
      testDbApp { implicit app =>
        val f = fixture()
        addFiles(f.contest, Seq(image(f.p(3), "St Andrew's & <i>b</i>")))
        val (_, page) = get(s"/contest/${f.contest.getId}/files", f.admin)

        // escaped once: the alt as the browser decodes it is the title itself
        val tile = Jsoup.parse(page).selectFirst(s".wlx-tile[data-page-id=${f.p(3)}]")
        (tile.selectFirst("img").attr("alt") === "File:St Andrew's & <i>b</i>.jpg") and (tile.select("i").size === 0)
      }
    }

    "name a conflict of interest's person and role on its tile, as text, in its title and for screen readers" in {
      testDbApp { implicit app =>
        val f = fixture()
        addFiles(f.contest, Seq(image(f.p(3), "A & <i>b</i>")))
        // a conflict of interest whose account has markup in it: its "account — role" line
        val account = Unique.wikiName("Board <i>x</i> & y")
        val n = account.split(' ').last
        TestData.createAccount(
          User("Board", "", None, Set(User.BOARD_ROLE), None, f.contest.id, wikiAccount = Some(account)))
        sql"UPDATE images SET author = $account WHERE page_id = ${f.p(3)}".update()
        val (_, page) = get(s"/contest/${f.contest.getId}/files?coi=true", f.admin)

        // the link's visually hidden text and the line under the image: the account and role as text, escaped once
        val tile = Jsoup.parse(page).selectFirst(s".wlx-tile[data-page-id=${f.p(3)}]")
        val link = tile.selectFirst("> a.wlx-tile-link")
        (link.select(".visually-hidden").text === s", A conflict of interest: Board <i>x</i> & y $n — Board") and
          (tile.select("> .wlx-tile-coi").text === s"Board <i>x</i> & y $n — Board") and
          (tile.select("i").size === 0) and (link.selectFirst("img").attr("alt") === "File:A & <i>b</i>.jpg")
      }
    }

    "page the files in page id order" in {
      testDbApp { implicit app =>
        val f = fixture()
        addFiles(f.contest, (3 to 18).map(n => image(f.p(n), s"File$n")))
        val (_, first) = get(s"/contest/${f.contest.getId}/files", f.admin)
        val (_, second) = get(s"/contest/${f.contest.getId}/files?page=2", f.admin)

        first must contain("All files<span class=\"wlx-count\"> 18</span>")
        tiles(first) === (1 to 15).map(f.p).toList
        tiles(second) === List(f.p(16), f.p(17), f.p(18))
        // the page passes the pager its count, its page and its page URLs; how the pager renders
        // them (the page box and its URL with {page}, the other links) is views.gallery.PagerNavViewSpec's
        first must contain(s"""href="/contest/${f.contest.getId}/files?page=2" rel="next"""")
        second must contain(s"""href="/contest/${f.contest.getId}/files" rel="prev"""") // to page 1
        first must contain("1–15 of 18")
        second must contain("16–18 of 18")
      }
    }

    "show only the files deleted on Commons" in {
      testDbApp { implicit app =>
        val f = fixture()
        val (code, page) = get(s"/contest/${f.contest.getId}/files?deleted=true", f.organizer)

        code === OK
        page must contain("Gone.jpg")
        page must not contain "Kept.jpg"
      }
    }

    "show a round's files deleted on Commons, and those still counted in it" in {
      testDbApp { implicit app =>
        val f = fixture()
        val (_, open) = get(s"/contest/${f.contest.getId}/files?round=${f.open}", f.admin)
        open must contain("Gone.jpg")
        open must not contain "Kept.jpg"
        open must not contain "still count"
        open must contain(s"/roundstat/${f.open}")

        val (_, finished) = get(s"/contest/${f.contest.getId}/files?round=${f.finished}", f.admin)
        finished must contain("Gone.jpg")
        finished must contain("1 of them still count in this round")
        finished must not contain "ended before"
      }
    }

    "show the regions with their files' counts, and a region's files" in {
      testDbApp { implicit app =>
        val f = fixture()
        byMonuments(f.contest)
        addRegionFiles(f)
        val base = s"/contest/${f.contest.getId}/files"

        val (_, all) = get(base, f.admin)
        // a menu in the navbar, its regions read when it is opened
        all must contain("""id="regionmenu"""")
        all must not contain "regionnav"
        counted(menuPlaces(all, "regionmenu", f.admin)) === Map(s"$base?region=07" -> 3, s"$base?region=14" -> 3)
        tiles(all) === (1 to 8).map(f.p).toList

        val (_, region) = get(s"$base?region=07", f.admin)
        tiles(region) === List(f.p(3), f.p(5), f.p(7))
        region must contain(s"""class="wlx-tile-link" href="/contest/${f.contest.getId}/files/${f.p(3)}?region=07"""")

        val (_, deleted) = get(s"$base?deleted=true&region=14", f.admin)
        tiles(deleted) === List(f.p(6))
        deleted must contain("""<span class="wlx-nav-label">Region:</span> <b class="wlx-truncate" title="14">14</b>""") // the region shown
        // the deleted files' regions
        counted(menuPlaces(deleted, "regionmenu", f.admin)) ===
          Map(s"$base?deleted=true&region=07" -> 1, s"$base?deleted=true&region=14" -> 1)
      }
    }

    "show the conflicts of interest's regions, counting only them, and a region's" in {
      testDbApp { implicit app =>
        val f = fixture()
        byMonuments(f.contest)
        addRegionFiles(f)
        // 3 and 4 by the board member: region 07 and 14
        val board = Unique.wikiName("Board member")
        TestData.createAccount(
          User("Board", "", None, Set(User.BOARD_ROLE), None, f.contest.id, wikiAccount = Some(board)))
        sql"UPDATE images SET author = $board WHERE page_id IN (${f.p(3)}, ${f.p(4)})".update()
        val base = s"/contest/${f.contest.getId}/files"

        val (_, coi) = get(s"$base?coi=true", f.admin)
        tiles(coi) === List(f.p(3), f.p(4))
        coi must contain("""id="regionmenu"""")
        counted(menuPlaces(coi, "regionmenu", f.admin)) === Map(s"$base?region=07&coi=true" -> 1,
          s"$base?region=14&coi=true" -> 1)

        val (_, region) = get(s"$base?region=14&coi=true", f.admin)
        tiles(region) === List(f.p(4))
      }
    }

    // a WLE contest's regions named as Ukraine's: RegionSchemeSpec's, as values; here the contest's scheme reaches the menu
    "show the regions of a Wiki Loves Earth contest without a template of its own" in {
      testDbApp { implicit app =>
        val f = fixture()
        sql"""UPDATE contest_jury SET name = 'Wiki Loves Earth', country = 'Ukraine', year = 2025,
                monument_id_template = NULL WHERE id = ${f.contest.getId}""".update()
        addFiles(f.contest,
          Seq(
            image(f.p(3), "Lake").copy(monumentId = Some("26-103-0021")),
            image(f.p(4), "Forest").copy(monumentId = Some("61-101-0001"))))
        val (_, page) = get(s"/contest/${f.contest.getId}/files", f.admin)

        menuPlaces(page, "regionmenu", f.admin).collect { case (name, Some(1), _) => name } must contain("Ternopil O.")
      }
    }

    "name a special nomination's region after it, after the regions" in {
      testDbApp { implicit app =>
        val f = fixture()
        sql"""UPDATE contest_jury SET name = 'Wiki Loves Monuments', country = 'Ukraine', year = 2025
                WHERE id = ${f.contest.getId}""".update()
        addFiles(f.contest,
          Seq(
            image(f.p(3), "Synagogue").copy(monumentId = Some("99-141-2306")),
            image(f.p(4), "Church").copy(monumentId = Some("14-101-0001"))))
        val (_, page) = get(s"/contest/${f.contest.getId}/files", f.admin)

        val names = menuPlaces(page, "regionmenu", f.admin).collect { case (name, Some(1), _) => name }
        names === Seq("Donetsk O.", "Єврейська спадщина")
      }
    }

    "list a contest of many countries' countries in its country menu, and a country's files" in {
      testDbApp { implicit app =>
        val f = fixture()
        // a year of the example's own: its country categories' titles are its own (Unique.year)
        sql"""UPDATE contest_jury SET name = 'Wiki Loves Earth', country = 'international', year = ${Unique.year()},
                monument_id_template = NULL WHERE id = ${f.contest.getId}""".update()
        val prefix = ContestCountries.prefixes(ContestJuryJdbc.findById(f.contest.getId).get).head
        CategoryLinkJdbc.addCountries(Seq(f.p(1) -> (prefix + "Armenia"), f.p(2) -> (prefix + "Bénin")))
        val base = s"/contest/${f.contest.getId}/files"

        val (_, page) = get(base, f.admin)
        page must contain("""id="countrymenu"""")
        page must contain(""">All countries</b>""")
        page must not contain "regionmenu" // not a contest of monuments
        val countries = menuPlaces(page, "countrymenu", f.admin)
        countries.map { case (name, n, _) => name -> n } === Seq("Armenia" -> Some(1), "Bénin" -> Some(1))

        val (_, armenia) = get(countries.head._3, f.admin)
        tiles(armenia) === List(f.p(1))
        armenia must contain(""">Armenia</b>""")
        get(countries(1)._3, f.admin)._1 === OK
      }
    }

    "read its menus' regions and countries only for those who may see the page, never as a page" in {
      testDbApp { implicit app =>
        val f = fixture()
        byMonuments(f.contest)
        val regions = s"/contest/${f.contest.getId}/files/regions"
        val countries = s"/contest/${f.contest.getId}/files/countries"
        status(script(regions, Some(f.organizer))) === OK
        status(script(countries, Some(f.admin))) === OK
        // a juror may not see the contest's files, nor their regions (the maintainer's decision of
        // 2026-11-14, reversing D9), nor may a juror of another contest
        status(script(regions, Some(f.juror))) === FORBIDDEN
        status(script(countries, Some(f.juror))) === FORBIDDEN
        val stranger = otherContestJuror()
        status(script(regions, Some(stranger))) === FORBIDDEN
        status(script(countries, Some(stranger))) === FORBIDDEN
        status(script(regions, None)) === UNAUTHORIZED
        // a round id below the database's 1,000,000 (testing practices §2.1a): no round has it
        val gone = script(s"$regions?round=999999", Some(f.admin))
        status(gone) === NOT_FOUND
        (contentAsJson(gone) \ "error").as[String] === "round_not_found"
      }
    }

    "serve the region counts from the cache" in {
      testDbApp { implicit app =>
        val f = fixture()
        byMonuments(f.contest)
        addRegionFiles(f)
        val before = RegionCountCache.loads.get
        val (_, first) = get(s"/contest/${f.contest.getId}/files", f.admin)
        val (_, second) = get(s"/contest/${f.contest.getId}/files?region=07", f.admin)
        RegionCountCache.loads.get === before + 1
        first must contain("All files<span class=\"wlx-count\"> 8</span>")
        second must contain("All files<span class=\"wlx-count\"> 8</span>")
      }
    }

    "count the regions on every view with the cache switched off" in {
      implicit val cfg: Map[String, String] = Map("regions.countCache" -> "false")
      testDbApp { implicit app =>
        SharedTestDb.truncateAll() // a per-test app doesn't
        val f = fixture()
        byMonuments(f.contest)
        addRegionFiles(f)
        val before = RegionCountCache.loads.get
        get(s"/contest/${f.contest.getId}/files", f.admin)
        get(s"/contest/${f.contest.getId}/files", f.admin)
        RegionCountCache.loads.get === before
      }
    }

    "show a round's deleted files in a region" in {
      testDbApp { implicit app =>
        val f = fixture()
        byMonuments(f.contest)
        addRegionFiles(f)
        // 5 and 6 were deleted after votes in the finished round, which keeps them
        DB.localTx { implicit s =>
          sql"UPDATE images SET deleted_at = NULL WHERE page_id IN (${f.p(5)}, ${f.p(6)})".update()
          Seq(f.p(5), f.p(6)).foreach(id =>
            TestData.insertVote(id, rate = 1, juryId = f.juror.getId, roundId = f.finished))
          sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id IN (${f.p(5)}, ${f.p(6)})".update()
        }
        val base = s"/contest/${f.contest.getId}/files?round=${f.finished}"

        val (_, all) = get(base, f.admin)
        tiles(all).sorted === List(f.p(2), f.p(5), f.p(6))
        val (_, region) = get(s"$base&region=07", f.admin)
        tiles(region) === List(f.p(5))
      }
    }

    "be the contest's one files entry of the menu, linking the import and cache for admins only" in {
      // the import and cache page counts the contest's category on Commons: none here
      testDbAppFaking(Fakes.offline) { implicit app =>
        val f = fixture()
        val id = f.contest.getId
        // the contest's source, its own, which the offline Commons answers
        SharedWikimedia.own(ContestJuryJdbc.findById(id).flatMap(_.images).toSeq: _*)
        // the Pages menu's item, this page's
        val entry =
          s"""id="menu-contest-files" aria-current="page" href="/contest/$id/files"><i class="bi bi-images" aria-hidden="true"></i> Contest files</a>"""
        val importLink = s"""id="import-files"[^>]*href="/contest/$id/images"""".r

        val (_, admin) = get(s"/contest/$id/files", f.admin)
        admin must contain(entry)
        admin must not contain "Browse files"
        admin must not contain s"""class="dropdown-item" href="/contest/$id/images""""
        importLink.findFirstIn(admin) must beSome

        val (_, organizer) = get(s"/contest/$id/files", f.organizer)
        organizer must contain(entry)
        organizer must not contain s"/contest/$id/images"
        organizer must not contain "import-files"

        val (_, gallery) = get(s"/gallery/round/${f.open}/user/${f.admin.getId}/page/1", f.admin)
        // from the gallery of a round too, the entry only (not this page: no aria-current)
        gallery must contain(s"""<a class="dropdown-item" id="menu-contest-files" href="/contest/$id/files">""")
        gallery must not contain s"""href="/contest/$id/images""""

        // the import and cache page links back to the files
        val (code, images) = get(s"/contest/$id/images", f.admin)
        code === OK
        images must contain(s"""<a id="browse-files" href="/contest/$id/files">&larr; Contest files</a>""")
        images must contain(s"""<a class="dropdown-item" id="menu-contest-files" href="/contest/$id/files">""")

        val organizerImages = route(app,
          FakeRequest(GET, s"/contest/$id/images").withSession(Secured.UserName -> f.organizer.email)).get
        status(organizerImages) === FORBIDDEN
      }
    }

    "refuse a juror, one of another contest, and a round of another contest" in {
      testDbApp { implicit app =>
        val f = fixture()
        val other =
          TestData.insertRound(
            Round(None, 1, None, newContest().getId, createdAt = now, active = true)).getId

        val juror = route(app,
          FakeRequest(GET, s"/contest/${f.contest.getId}/files").withSession(Secured.UserName -> f.juror.email)).get
        status(juror) === FORBIDDEN
        val stranger = route(app,
          FakeRequest(GET, s"/contest/${f.contest.getId}/files").withSession(
            Secured.UserName -> otherContestJuror().email))
          .get
        status(stranger) === FORBIDDEN

        val otherRound = route(app,
          FakeRequest(GET, s"/contest/${f.contest.getId}/files?round=$other").withSession(
            Secured.UserName -> f.admin.email))
          .get
        status(otherRound) === NOT_FOUND
        contentAsString(otherRound) must contain("There is no such round.")
      }
    }

    "say there is no such round, for an unknown round here and in its gallery" in {
      testDbApp { implicit app =>
        val f = fixture()

        // a round id below the database's 1,000,000 (testing practices §2.1a): no round has it
        val (filesStatus, filesPage) = get(s"/contest/${f.contest.getId}/files?round=999999", f.admin)
        filesStatus === NOT_FOUND
        filesPage must contain("There is no such round.")

        val (galleryStatus, galleryPage) = get(s"/gallery/round/999999/user/${f.juror.getId}/page/1", f.juror)
        galleryStatus === NOT_FOUND
        galleryPage must contain("There is no such round.")
      }
    }
  }

  "a contest file's large view [A-12]" should {

    "show the file read-only, with its monument, author and page on Commons" in {
      testDbApp { implicit app =>
        val f = fixture()
        addFiles(f.contest, Seq(image(f.p(3), "Who is this?").copy(author = Some("Some Author"))))
        val (code, page) = get(s"/contest/${f.contest.getId}/files/${f.p(3)}", f.organizer)

        code === OK
        // the large view: no sticky top bar (it has no navbar)
        page must contain("""<body class="gallery h-100">""")
        page must not contain "javascripts/topbar.js"
        page must contain("""id="large_image"""")
        page must contain("""href="https://commons.wikimedia.org/wiki/File%3AWho_is_this%3F.jpg" target="_blank"""")
        page must contain("Some Author")
        page must not contain "Commons:Undeletion_requests" // not deleted
        // no rating: no votes, buttons or keys
        page must not contain "rate-image"
        page must not contain "/select/"
        page must not contain "data-vote-url"
      }
    }

    "show an older import's wikitext author as its account, a deleted file's too" in {
      testDbApp { implicit app =>
        val f = fixture()
        addFiles(f.contest, Seq(image(f.p(3), "Linked").copy(author = Some("[[User:Петро_Грушко|Петро]]"))))
        sql"UPDATE images SET author = '[[User:Liliia2022|Liliia]]' WHERE page_id = ${f.p(2)}".update()
        val (_, live) = get(s"/contest/${f.contest.getId}/files/${f.p(3)}", f.organizer)
        val (_, deleted) = get(s"/contest/${f.contest.getId}/files/${f.p(2)}?deleted=true", f.organizer)
        (live must contain("Петро Грушко")) and (live must not(contain("[[User:"))) and
          (deleted must contain("Liliia2022")) and (deleted must not(contain("[[User:")))
      }
    }

    "go to the previous and next files of the list, by buttons and keys" in {
      testDbApp { implicit app =>
        val f = fixture()
        addFiles(f.contest, (3 to 8).map(n => image(f.p(n), s"File$n")))
        val files = s"/contest/${f.contest.getId}/files"
        val (_, page) = get(s"$files/${f.p(4)}", f.admin)

        button(page, "Previous image") must beSome(s"$files/${f.p(3)}")
        button(page, "Next image") must beSome(s"$files/${f.p(5)}")
        // back to the list at the file: its fragment, where file-anchor.js scrolls to its tile and marks it
        button(page, "Back to gallery") must beSome(s"$files#file-${f.p(4)}")
        // the keys' paths (large-keys.js)
        page must contain(s"""data-key-down="$files/${f.p(5)}"""")
        page must contain(s"""data-key-up="$files/${f.p(3)}"""")
        page must contain(s"""data-key-esc="$files#file-${f.p(4)}"""")
        // the strip: the files after it, 5 to 8; not it, nor those before it (2, Gone.jpg, and 3)
        """href="([^"]*)" title="File:File\d\.jpg"""".r.findAllMatchIn(page).map(_.group(1)).toList ===
          List(5, 6, 7, 8).map(n => s"$files/${f.p(n)}")
        page must not contain s"""href="$files/${f.p(2)}" title="File:Gone.jpg""""

        val (_, first) = get(s"$files/${f.p(1)}", f.admin)
        first must beMatching(
          """(?s).*<a [^>]*class="[^"]*\bdisabled\b[^"]*" aria-disabled="true" data-nav="up" href="#" title="Previous image.*""")
        first must not contain "'up', function"
      }
    }

    "go back to the gallery page the file is on" in {
      testDbApp { implicit app =>
        val f = fixture()
        addFiles(f.contest, (3 to 18).map(n => image(f.p(n), s"File$n")))
        val files = s"/contest/${f.contest.getId}/files"

        button(get(s"$files/${f.p(16)}", f.admin)._2, "Back to gallery") must beSome(s"$files?page=2#file-${f.p(16)}")
        button(get(s"$files/${f.p(15)}", f.admin)._2, "Back to gallery") must beSome(s"$files#file-${f.p(15)}")
      }
    }

    "stay in the list's region, and in the deleted files" in {
      testDbApp { implicit app =>
        val f = fixture()
        byMonuments(f.contest)
        addRegionFiles(f)
        val files = s"/contest/${f.contest.getId}/files"

        val (_, region) = get(s"$files/${f.p(5)}?region=07", f.admin)
        button(region, "Previous image") must beSome(s"$files/${f.p(3)}?region=07")
        button(region, "Next image") must beSome(s"$files/${f.p(7)}?region=07")
        button(region, "Back to gallery") must beSome(s"$files?region=07#file-${f.p(5)}")

        // the latest deleted first: 5 and 6 (deleted together, in page id order), then 2
        val (_, deleted) = get(s"$files/${f.p(6)}?deleted=true", f.admin)
        button(deleted, "Previous image") must beSome(s"$files/${f.p(5)}?deleted=true")
        button(deleted, "Next image") must beSome(s"$files/${f.p(2)}?deleted=true")
        // the deleted file after it, in the strip, marked so
        deleted must contain("""class="thumb_small wlx-deleted"""")
        deleted must contain(s"""href="$files/${f.p(2)}?deleted=true" title="File:Gone.jpg"""")
      }
    }

    "link a deleted file's page and its undeletion on Commons, showing its widest thumbnail on disk, else a grey box" in {
      val cacheDir = Files.createTempDirectory("contest-files-cache").toFile
      cacheDir.deleteOnExit()
      testDbApp { implicit app =>
        val f = fixture()
        val url = s"/contest/${f.contest.getId}/files/${f.p(2)}?deleted=true"
        // nothing on disk: the grey box, no image
        val (_, bare) = get(url, f.admin)
        ImageJdbc.findById(f.p(2)).foreach(image =>
          Seq(333, 450).foreach(FakeWikimedia.placeCached(app.injector.instanceOf[LocalImageCacheService], image, _)))
        val (code, page) = get(url, f.admin)

        (bare must contain("wlx-large-failed")) and (bare must not contain "id=\"large_image\"")
        page must contain("""src="/wikipedia/commons/thumb/a/ab/Gone.jpg/450px-Gone.jpg"""")

        code === OK
        """Deleted on Commons \d{4}-\d{2}-\d{2}""".r.findFirstIn(page) must beSome
        page must contain("""href="https://commons.wikimedia.org/wiki/File%3AGone.jpg" target="_blank"""")
        page must contain(
          """href="https://commons.wikimedia.org/wiki/Commons:Undeletion_requests" target="_blank"""")
        Jsoup.parse(page).select(
          """#deleted-file a[href="https://commons.wikimedia.org/wiki/Commons:Undeletion_requests"]""")
          .text must startWith("Request undeletion")
        // from the cache, not from Wikimedia, which no longer has it
        page must contain("""src="/wikipedia/commons/thumb/a/ab/Gone.jpg/""")
        page must not contain "upload.wikimedia.org/wikipedia/commons/thumb/a/ab/Gone.jpg"
        // the only deleted file: none after it
        page must not contain "thumb_small"
      }(Map("wlxjury.thumbs.local-path" -> cacheDir.getAbsolutePath))
    }

    "go to the files page for a file not in the list, and refuse a juror and one of another contest" in {
      testDbApp { implicit app =>
        val f = fixture()
        val files = s"/contest/${f.contest.getId}/files"

        val notDeleted =
          route(app,
            FakeRequest(GET, s"$files/${f.p(1)}?deleted=true").withSession(Secured.UserName -> f.admin.email)).get
        status(notDeleted) === SEE_OTHER
        redirectLocation(notDeleted) must beSome(s"$files?deleted=true")

        val juror = route(app, FakeRequest(GET, s"$files/${f.p(1)}").withSession(Secured.UserName -> f.juror.email)).get
        status(juror) === FORBIDDEN
        val stranger =
          route(app,
            FakeRequest(GET, s"$files/${f.p(1)}").withSession(Secured.UserName -> otherContestJuror().email)).get
        status(stranger) === FORBIDDEN
      }
    }
  }

  "the round statistics [O-01]" should {
    "count the round's files deleted on Commons, linking them for the contest's admins" in {
      testDbApp { implicit app =>
        val f = fixture()
        val (code, page) = get(s"/roundstat/${f.finished}", f.admin)

        code === OK
        page must contain("""id="deleted-files"""")
        page must contain(s"/contest/${f.contest.getId}/files?round=${f.finished}")
        page must contain("1 of them still count in this round")
      }
    }
  }
}
