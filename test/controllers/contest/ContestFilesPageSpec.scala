package controllers
package contest

import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, Image}
import play.api.Application
import play.api.libs.json.JsObject
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.imports.{ContestCountries, DeletedFiles}
import testkit.AppDbSpec

/** The contest's files, those deleted on Commons too, and a round's deleted ones; and the
  * round statistics' count of them.
  */
class ContestFilesPageSpec extends AppDbSpec {

  private def image(id: Long, name: String) =
    Image(id, s"File:$name.jpg", Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$name.jpg"), None, 800, 600)

  private case class Fixture(contest: ContestJury, admin: User, organizer: User, juror: User, open: Long, finished: Long)

  /** Kept.jpg and Gone.jpg in the contest's category, voted on in an open and a finished
    * round; Gone.jpg deleted on Commons: its votes of the open round moved aside, those of
    * the finished one kept.
    */
  private def fixture(): Fixture = {
    implicit val contest: ContestJury = createContests(10).head
    // signed in by email: an address, else it is taken for a wiki account
    def user(role: String) = userDao.create(User(role, s"$role@example.com", None, Set(role), contestId = contest.id))
    val Seq(admin, organizer, juror) = Seq("admin", "organizer", "jury").map(user)
    val open = roundDao.create(Round(None, 1, None, contest.getId, createdAt = now, active = true)).getId
    val finished = roundDao.create(Round(None, 2, None, contest.getId, createdAt = now, active = false)).getId
    imageDao.batchInsert(Seq(image(1L, "Kept"), image(2L, "Gone")))
    for (pageId <- Seq(1L, 2L); round <- Seq(open, finished))
      selectionDao.create(pageId, rate = 1, juryId = juror.getId, roundId = round)
    DB.localTx { implicit s =>
      val categoryId = sql"INSERT INTO category (title) VALUES ('Category:Test')".updateAndReturnGeneratedKey()
      sql"UPDATE contest_jury SET category_id = $categoryId WHERE id = ${contest.getId}".update()
      Seq(1L, 2L).foreach(id =>
        sql"INSERT INTO category_members (category_id, page_id) VALUES ($categoryId, $id)".update())
      DeletedFiles.markDeleted(Seq(2L))
    }
    Fixture(contest, admin, organizer, juror, open, finished)
  }

  /** A juror of another contest, never of the fixture's. */
  private def otherContestJuror(): User = {
    val other = createContests(30).head
    userDao.create(User("stranger", "stranger@example.com", None, Set("jury"), contestId = other.id))
  }

  /** Adds files to the contest's category. */
  private def addFiles(contest: ContestJury, files: Seq[Image]): Unit = {
    imageDao.batchInsert(files)
    DB.localTx { implicit s =>
      val categoryId = sql"SELECT category_id FROM contest_jury WHERE id = ${contest.getId}".map(_.long(1)).single().get
      files.foreach(f =>
        sql"INSERT INTO category_members (category_id, page_id) VALUES ($categoryId, ${f.pageId})".update())
    }
    RegionCountCache.clear() // written by raw SQL, past the cache's invalidation
  }

  private def get(path: String, user: User)(implicit app: Application): (Int, String) = {
    // with a CSRF token, for the forms of the round statistics
    val result = route(app, FakeRequest(GET, path).withSession(Secured.UserName -> user.email).withCSRFToken).get
    (status(result), contentAsString(result))
  }

  /** The ids of the files the page's tiles show, in order. */
  private def tiles(page: String): List[Long] =
    """data-pageId="(\d+)"""".r.findAllMatchIn(page).map(_.group(1).toLong).toList

  /** Makes the contest one of monuments, whose files pages have regions, as its galleries do. */
  private def byMonuments(contest: ContestJury): Unit =
    DB.autoCommit { implicit s =>
      sql"UPDATE contest_jury SET monument_id_template = 'UkrainianMonument' WHERE id = ${contest.getId}".update()
    }

  /** Files 3 to 8 in the contest's category: the odd ones in region 07, the even ones in 14;
    * 5 and 6 deleted on Commons.
    */
  private def addRegionFiles(f: Fixture): Unit = {
    addFiles(f.contest,
      (3L to 8L).map(id => image(id, s"File$id").copy(monumentId = Some(s"${if (id % 2 == 1) "07" else "14"}-101-000$id"))))
    DB.localTx { implicit s => DeletedFiles.markDeleted(Seq(5L, 6L)) }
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
        tiles(page) === List(1L, 2L)
        // the deleted file's mark (unitegallery.js shows it on its tile)
        """data-deleted="Deleted on Commons \d{4}-\d{2}-\d{2}"""".r.findAllIn(page).size === 1
        page must contain("/wikipedia/commons/thumb/a/ab/Gone.jpg/") // its cached thumbnail
      }
    }

    "be laid out as a round's gallery: dark, the pager in the navbar, justified tiles opening the large view" in {
      testDbApp { implicit app =>
        val f = fixture()
        addFiles(f.contest, (3L to 18L).map(id => image(id, s"File$id")))
        val (_, page) = get(s"/contest/${f.contest.getId}/files", f.admin)

        // the sticky top bar (main.css wlx-topbar-sticky, topbar.js)
        page must contain("""<body class="gallery wlx-topbar-sticky">""")
        page must contain("javascripts/topbar.js")
        page must contain(
          """<div id="gallery" class="gallery mw-gallery-traditional" style="display:none;" data-jury="false" data-binary="false">""")
        // the tiles, which gallery-init.js starts: no votes on them, and no tile-votes.js
        page must contain("javascripts/unitegallery.js")
        page must contain("javascripts/gallery-init.js")
        page must not contain "javascripts/tile-votes.js"
        // the pager in the navbar, above the page's content
        page.indexOf("""id="pagenav"""") must be_>(page.indexOf("<nav class=\"navbar"))
        page.indexOf("""id="pagenav"""") must be_<(page.indexOf("id=\"contest-files-head\""))
        page must contain(s"""data-largeUrl="/contest/${f.contest.getId}/files/1"""")
        page must not contain "data-rate=" // a tile opens its large view's url as it is
      }
    }

    "link a deleted file's page on Commons by its encoded title" in {
      testDbApp { implicit app =>
        val f = fixture()
        addFiles(f.contest, Seq(image(3L, "Who is this?")))
        DB.localTx { implicit s => DeletedFiles.markDeleted(Seq(3L)) }
        val (_, page) = get(s"/contest/${f.contest.getId}/files", f.admin)

        page must contain("""data-commonsUrl="https://commons.wikimedia.org/wiki/File%3AWho_is_this%3F.jpg"""")
        page must contain("""data-commonsUrl="https://commons.wikimedia.org/wiki/File%3AGone.jpg"""")
        """data-commonsUrl=""".r.findAllIn(page).size === 2 // a kept file's tile opens its large view only
      }
    }

    "give unitegallery a tile's title as html, so markup and quotes in it stay text" in {
      testDbApp { implicit app =>
        val f = fixture()
        addFiles(f.contest, Seq(image(3L, "St Andrew's & <i>b</i>")))
        val (_, page) = get(s"/contest/${f.contest.getId}/files", f.admin)

        // the alt as the browser decodes it is html (the text panels insert it with .html());
        // its text, which the thumbnail's alt gets (unitegallery.js htmlToText), is the title
        val alt = org.jsoup.Jsoup.parse(page).select("#gallery img[data-pageId=3]").attr("alt")
        alt === "File:St Andrew&#x27;s &amp; &lt;i&gt;b&lt;/i&gt;.jpg"
        org.jsoup.Jsoup.parseBodyFragment(alt).body.text === "File:St Andrew's & <i>b</i>.jpg"
        org.jsoup.Jsoup.parseBodyFragment(alt).select("i").size === 0
      }
    }

    "give unitegallery a tile's description as html, the title and conflict lines escaped once more" in {
      testDbApp { implicit app =>
        val f = fixture()
        addFiles(f.contest, Seq(image(3L, "A & <i>b</i>")))
        // a conflict of interest whose account has markup in it: its "account — role" line
        val account = "Board <i>x</i> & y"
        User.create(User("Board", "", None, Set(User.BOARD_ROLE), None, f.contest.id, wikiAccount = Some(account)))
        DB.autoCommit { implicit s => sql"UPDATE images SET author = $account WHERE page_id = 3".update() }
        val (_, page) = get(s"/contest/${f.contest.getId}/files?coi=true", f.admin)

        // the attribute as the browser decodes it is html: unitegallery's text panels insert it
        // with .html() (docs/vendor/unitegallery.md §3; register N8)
        val description = org.jsoup.Jsoup.parse(page).select("#gallery img[data-pageId=3]").attr("data-description")
        description must startWith(
          "<b>File:A &amp; &lt;i&gt;b&lt;/i&gt;.jpg</b><br>Board &lt;i&gt;x&lt;/i&gt; &amp; y — ")
        val shown = org.jsoup.Jsoup.parseBodyFragment(description)
        shown.select("i").size === 0
        shown.select("b").text === "File:A & <i>b</i>.jpg"
        shown.body.text must startWith("File:A & <i>b</i>.jpg Board <i>x</i> & y — ")
      }
    }

    "page the files in page id order" in {
      testDbApp { implicit app =>
        val f = fixture()
        addFiles(f.contest, (3L to 18L).map(id => image(id, s"File$id")))
        val (_, first) = get(s"/contest/${f.contest.getId}/files", f.admin)
        val (_, second) = get(s"/contest/${f.contest.getId}/files?page=2", f.admin)

        first must contain("All files<span class=\"wlx-count\"> 18</span>")
        tiles(first) === (1L to 15L).toList
        tiles(second) === List(16L, 17L, 18L)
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
        tiles(all) === (1L to 8L).toList

        val (_, region) = get(s"$base?region=07", f.admin)
        tiles(region) === List(3L, 5L, 7L)
        region must contain(s"""data-largeUrl="/contest/${f.contest.getId}/files/3?region=07"""")

        val (_, deleted) = get(s"$base?deleted=true&region=14", f.admin)
        tiles(deleted) === List(6L)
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
        User.create(User("Board", "", None, Set(User.BOARD_ROLE), None, f.contest.id, wikiAccount = Some("Board member")))
        DB.autoCommit { implicit s => sql"UPDATE images SET author = 'Board member' WHERE page_id IN (3, 4)".update() }
        val base = s"/contest/${f.contest.getId}/files"

        val (_, coi) = get(s"$base?coi=true", f.admin)
        tiles(coi) === List(3L, 4L)
        coi must contain("""id="regionmenu"""")
        counted(menuPlaces(coi, "regionmenu", f.admin)) === Map(s"$base?region=07&coi=true" -> 1,
          s"$base?region=14&coi=true" -> 1)

        val (_, region) = get(s"$base?region=14&coi=true", f.admin)
        tiles(region) === List(4L)
      }
    }

    "show a Wiki Loves Earth contest's regions, named as Ukraine's" in {
      testDbApp { implicit app =>
        val f = fixture()
        DB.autoCommit { implicit s =>
          sql"""UPDATE contest_jury SET name = 'Wiki Loves Earth', country = 'Ukraine', year = 2025,
                monument_id_template = 'UkrainianNaturalHeritageSite' WHERE id = ${f.contest.getId}""".update()
        }
        addFiles(f.contest,
          Seq(
            image(3L, "Lake").copy(monumentId = Some("26-103-0021")),
            image(4L, "Forest").copy(monumentId = Some("61-101-0001"))))
        val (_, page) = get(s"/contest/${f.contest.getId}/files", f.admin)

        val names = menuPlaces(page, "regionmenu", f.admin).collect { case (name, Some(1), _) => name }
        names must contain("Ivano-Frankivsk O.")
        names must contain("Ternopil O.")
      }
    }

    "show the regions of a Wiki Loves Earth contest without a template of its own" in {
      testDbApp { implicit app =>
        val f = fixture()
        DB.autoCommit { implicit s =>
          sql"""UPDATE contest_jury SET name = 'Wiki Loves Earth', country = 'Ukraine', year = 2025,
                monument_id_template = NULL WHERE id = ${f.contest.getId}""".update()
        }
        addFiles(f.contest,
          Seq(
            image(3L, "Lake").copy(monumentId = Some("26-103-0021")),
            image(4L, "Forest").copy(monumentId = Some("61-101-0001"))))
        val (_, page) = get(s"/contest/${f.contest.getId}/files", f.admin)

        menuPlaces(page, "regionmenu", f.admin).collect { case (name, Some(1), _) => name } must contain("Ternopil O.")
      }
    }

    "name a special nomination's region after it, after the regions" in {
      testDbApp { implicit app =>
        val f = fixture()
        DB.autoCommit { implicit s =>
          sql"""UPDATE contest_jury SET name = 'Wiki Loves Monuments', country = 'Ukraine', year = 2025
                WHERE id = ${f.contest.getId}""".update()
        }
        addFiles(f.contest,
          Seq(
            image(3L, "Synagogue").copy(monumentId = Some("99-141-2306")),
            image(4L, "Church").copy(monumentId = Some("14-101-0001"))))
        val (_, page) = get(s"/contest/${f.contest.getId}/files", f.admin)

        val names = menuPlaces(page, "regionmenu", f.admin).collect { case (name, Some(1), _) => name }
        names === Seq("Donetsk O.", "Єврейська спадщина")
      }
    }

    "list a contest of many countries' countries in its country menu, and a country's files" in {
      testDbApp { implicit app =>
        val f = fixture()
        DB.autoCommit { implicit s =>
          sql"""UPDATE contest_jury SET name = 'Wiki Loves Earth', country = 'international', year = 2026,
                monument_id_template = NULL WHERE id = ${f.contest.getId}""".update()
        }
        val prefix = ContestCountries.prefixes(ContestJuryJdbc.findById(f.contest.getId).get).head
        DB.autoCommit { implicit s =>
          CategoryLinkJdbc.addCountries(Seq(1L -> (prefix + "Armenia"), 2L -> (prefix + "Bénin")))
        }
        val base = s"/contest/${f.contest.getId}/files"

        val (_, page) = get(base, f.admin)
        page must contain("""id="countrymenu"""")
        page must contain(""">All countries</b>""")
        page must not contain "regionmenu" // not a contest of monuments
        val countries = menuPlaces(page, "countrymenu", f.admin)
        countries.map { case (name, n, _) => name -> n } === Seq("Armenia" -> Some(1), "Bénin" -> Some(1))

        val (_, armenia) = get(countries.head._3, f.admin)
        tiles(armenia) === List(1L)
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
          sql"UPDATE images SET deleted_at = NULL WHERE page_id IN (5, 6)".update()
          Seq(5L, 6L).foreach(id => selectionDao.create(id, rate = 1, juryId = f.juror.getId, roundId = f.finished))
          sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id IN (5, 6)".update()
        }
        val base = s"/contest/${f.contest.getId}/files?round=${f.finished}"

        val (_, all) = get(base, f.admin)
        tiles(all).sorted === List(2L, 5L, 6L)
        val (_, region) = get(s"$base&region=07", f.admin)
        tiles(region) === List(5L)
      }
    }

    "be the contest's one files entry of the menu, linking the import and cache for admins only" in {
      testDbApp { implicit app =>
        val f = fixture()
        val id = f.contest.getId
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
          roundDao.create(Round(None, 1, None, createContests(20).head.getId, createdAt = now, active = true)).getId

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
        addFiles(f.contest, Seq(image(3L, "Who is this?").copy(author = Some("Some Author"))))
        val (code, page) = get(s"/contest/${f.contest.getId}/files/3", f.organizer)

        code === OK
        // the large view: no sticky top bar (it has no navbar)
        page must contain("""<body class="gallery h-100">""")
        page must not contain "javascripts/topbar.js"
        page must contain("""id="large_image"""")
        page must contain("""href="https://commons.wikimedia.org/wiki/File%3AWho_is_this%3F.jpg" target="_blank"""")
        page must contain("Some Author")
        page must not contain "Special:Undelete" // not deleted
        // no rating: no votes, buttons or keys
        page must not contain "rate-image"
        page must not contain "/select/"
        page must not contain "data-vote-url"
      }
    }

    "show an older import's wikitext author as its account, a deleted file's too" in {
      testDbApp { implicit app =>
        val f = fixture()
        addFiles(f.contest, Seq(image(3L, "Linked").copy(author = Some("[[User:Петро_Грушко|Петро]]"))))
        DB.autoCommit { implicit s =>
          sql"UPDATE images SET author = '[[User:Liliia2022|Liliia]]' WHERE page_id = 2".update()
        }
        val (_, live) = get(s"/contest/${f.contest.getId}/files/3", f.organizer)
        val (_, deleted) = get(s"/contest/${f.contest.getId}/files/2?deleted=true", f.organizer)
        (live must contain("Петро Грушко")) and (live must not(contain("[[User:"))) and
          (deleted must contain("Liliia2022")) and (deleted must not(contain("[[User:")))
      }
    }

    "go to the previous and next files of the list, by buttons and keys" in {
      testDbApp { implicit app =>
        val f = fixture()
        addFiles(f.contest, (3L to 8L).map(id => image(id, s"File$id")))
        val files = s"/contest/${f.contest.getId}/files"
        val (_, page) = get(s"$files/4", f.admin)

        button(page, "Previous image") must beSome(s"$files/3")
        button(page, "Next image") must beSome(s"$files/5")
        button(page, "Back to gallery") must beSome(files)
        // the keys' paths (large-keys.js)
        page must contain(s"""data-key-down="$files/5"""")
        page must contain(s"""data-key-up="$files/3"""")
        page must contain(s"""data-key-esc="$files"""")
        // the strip: the files after it, 5 to 8; not it, nor those before it (2, Gone.jpg, and 3)
        """href="([^"]*)" title="File:File\d\.jpg"""".r.findAllMatchIn(page).map(_.group(1)).toList ===
          List(5L, 6L, 7L, 8L).map(id => s"$files/$id")
        page must not contain s"""href="$files/2" title="File:Gone.jpg""""

        val (_, first) = get(s"$files/1", f.admin)
        first must beMatching(
          """(?s).*<a [^>]*class="[^"]*\bdisabled\b[^"]*" aria-disabled="true" data-nav="up" href="#" title="Previous image.*""")
        first must not contain "'up', function"
      }
    }

    "go back to the gallery page the file is on" in {
      testDbApp { implicit app =>
        val f = fixture()
        addFiles(f.contest, (3L to 18L).map(id => image(id, s"File$id")))
        val files = s"/contest/${f.contest.getId}/files"

        button(get(s"$files/16", f.admin)._2, "Back to gallery") must beSome(s"$files?page=2")
        button(get(s"$files/15", f.admin)._2, "Back to gallery") must beSome(files)
      }
    }

    "stay in the list's region, and in the deleted files" in {
      testDbApp { implicit app =>
        val f = fixture()
        byMonuments(f.contest)
        addRegionFiles(f)
        val files = s"/contest/${f.contest.getId}/files"

        val (_, region) = get(s"$files/5?region=07", f.admin)
        button(region, "Previous image") must beSome(s"$files/3?region=07")
        button(region, "Next image") must beSome(s"$files/7?region=07")
        button(region, "Back to gallery") must beSome(s"$files?region=07")

        // the latest deleted first: 5 and 6 (deleted together, in page id order), then 2
        val (_, deleted) = get(s"$files/6?deleted=true", f.admin)
        button(deleted, "Previous image") must beSome(s"$files/5?deleted=true")
        button(deleted, "Next image") must beSome(s"$files/2?deleted=true")
        // the deleted file after it, in the strip, marked so
        deleted must contain("""class="thumb_small wlx-deleted"""")
        deleted must contain(s"""href="$files/2?deleted=true" title="File:Gone.jpg"""")
      }
    }

    "link a deleted file's page and its undeletion on Commons, showing its cached thumbnail" in {
      testDbApp { implicit app =>
        val f = fixture()
        val (code, page) = get(s"/contest/${f.contest.getId}/files/2?deleted=true", f.admin)

        code === OK
        """Deleted on Commons \d{4}-\d{2}-\d{2}""".r.findFirstIn(page) must beSome
        page must contain("""href="https://commons.wikimedia.org/wiki/File%3AGone.jpg" target="_blank"""")
        page must contain(
          """href="https://commons.wikimedia.org/wiki/Special:Undelete/File%3AGone.jpg" target="_blank"""")
        // from the cache, not from Wikimedia, which no longer has it
        page must contain("""src="/wikipedia/commons/thumb/a/ab/Gone.jpg/""")
        page must not contain "upload.wikimedia.org/wikipedia/commons/thumb/a/ab/Gone.jpg"
        // the only deleted file: none after it
        page must not contain "thumb_small"
      }
    }

    "go to the files page for a file not in the list, and refuse a juror and one of another contest" in {
      testDbApp { implicit app =>
        val f = fixture()
        val files = s"/contest/${f.contest.getId}/files"

        val notDeleted =
          route(app, FakeRequest(GET, s"$files/1?deleted=true").withSession(Secured.UserName -> f.admin.email)).get
        status(notDeleted) === SEE_OTHER
        redirectLocation(notDeleted) must beSome(s"$files?deleted=true")

        val juror = route(app, FakeRequest(GET, s"$files/1").withSession(Secured.UserName -> f.juror.email)).get
        status(juror) === FORBIDDEN
        val stranger =
          route(app, FakeRequest(GET, s"$files/1").withSession(Secured.UserName -> otherContestJuror().email)).get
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
