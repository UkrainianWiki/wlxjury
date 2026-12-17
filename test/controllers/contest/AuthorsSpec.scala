package controllers
package contest

import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, CriteriaRate, Image, Vote}
import org.jsoup.Jsoup
import play.api.Application
import play.api.libs.json.JsValue
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.imports.DeletedFiles
import testkit.AppDbSpec

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** Authors for staff, through the app: links from an author's name to their files in the
  * contest and to their Commons user page in the round's and the contest files page's large
  * views, the round's file list and the contest files page's conflicts of interest; the contest
  * files page's author filter (exact: "Ivan", "ivan" and "Iván" are three authors) with its
  * removable chip; the authors list served from its page model, linked, and refused. All of it
  * only for the contest's admins, organizers and root: never for jurors, nor for another
  * contest's organizers. The authors list's order, columns and numbers are tested on its page
  * model ([[AuthorsPageSpec]]) and its table ([[views.AuthorsViewSpec]]); what its rows count
  * on the database ([[db.scalikejdbc.AuthorStatsSpec]]).
  */
class AuthorsSpec extends AppDbSpec {

  private case class Fixture(contest: ContestJury, binary: Round, otherRound: Round, admin: User, organizer: User,
      juror: User, otherOrganizer: User, root: User)

  private val Petro = "Петро Грушко"

  /** Contest A's category: 1 and 5 (deleted on Commons) by "Ivan", 2 by "ivan", 3 by "Iván",
    * 4 by [[Petro]] (the organizer's wiki account `петро_Грушко`, normalized: a conflict of
    * interest), 6 by nobody, 7 by "O'Brien". Its yes/no round, one juror's: 1 and 4 yes, 2 and 7
    * no, 3 and 6 a vote yet to come. Contest B has an organizer and a round of its own.
    */
  private def fixture(): Fixture = {
    SharedTestDb.truncateAll()
    RegionCountCache.clear()
    val a = contestDao.create(None, "WLM", 2026, "Ukraine")
    val b = contestDao.create(None, "WLE", 2026, "Ukraine")
    def user(name: String, role: String, contest: Option[ContestJury], account: Option[String] = None) =
      userDao.create(User(name, s"${name.toLowerCase}@example.com", None, Set(role), contestId = contest.flatMap(_.id),
        wikiAccount = account))
    val admin = user("Admin", "admin", Some(a))
    // the wiki account as an admin may enter it: lowercase first letter, `_` for the space
    val organizer = user("Org", "organizer", Some(a), Some("петро_Грушко"))
    val juror = user("Juror", "jury", Some(a))
    val otherOrganizer = user("OrgB", "organizer", Some(b))
    val root = user("Root", "root", None)
    val authors = Seq(1L -> Some("Ivan"), 2L -> Some("ivan"), 3L -> Some("Iván"), 4L -> Some(Petro), 5L -> Some("Ivan"),
      6L -> None, 7L -> Some("O'Brien"))
    val images = authors.map { case (id, author) => Image(id, s"File:F$id.jpg", None, None, 640, 480, author = author) }
    imageDao.batchInsert(images)
    DB.localTx { implicit s =>
      val categoryId = sql"INSERT INTO category (title) VALUES ('Category:Authors')".updateAndReturnGeneratedKey()
      sql"UPDATE contest_jury SET category_id = $categoryId WHERE id = ${a.getId}".update()
      images.foreach(i =>
        sql"INSERT INTO category_members (category_id, page_id) VALUES ($categoryId, ${i.pageId})".update())
      DeletedFiles.markDeleted(Seq(5L))
    }
    val binary = roundDao.create(Round(None, 1, Some("Yes-no"), contestId = a.getId, active = true))
    val otherRound = roundDao.create(Round(None, 1, Some("B"), contestId = b.getId, active = true))
    binary.addUsers(Seq(RoundUser(binary.getId, juror.getId, "jury", active = true)))
    selectionDao.batchInsert(Seq(1L -> 1, 2L -> -1, 3L -> 0, 4L -> 1, 6L -> 0, 7L -> -1).map { case (id, rate) =>
      Vote(images.find(_.pageId == id).get, juror, binary, rate)
    })
    Fixture(a, binary, otherRound, admin, organizer, juror, otherOrganizer, root)
  }

  private def request(app: Application, viewer: User, path: String, json: Boolean = false, lang: String = "en")
      : Future[Result] =
    route(app,
      FakeRequest(GET, path)
        .withSession(Secured.UserName -> viewer.email, Secured.CurrentContestId -> viewer.contestId.fold("")(_.toString))
        .withHeaders("Accept" -> (if (json) "application/json" else "text/html"), "Accept-Language" -> lang)
        .withCSRFToken)
      .get

  private def get(app: Application, viewer: User, path: String, lang: String = "en"): (Int, String) = {
    val result = request(app, viewer, path, lang = lang)
    (status(result), contentAsString(result))
  }

  private def filesUrl(f: Fixture, author: Option[String] = None, deleted: Boolean = false): String =
    routes.GalleryController.contestFiles(f.contest.getId, deleted = deleted, author = author).url

  private def authorsUrl(f: Fixture, round: Option[Round] = None, sort: Option[String] = None): String =
    routes.AuthorsController.list(f.contest.getId, round.flatMap(_.id), sort).url

  /** The ids of the files the page's tiles show, in order. */
  private def tiles(page: String): List[Long] =
    """data-pageId="(\d+)"""".r.findAllMatchIn(page).map(_.group(1).toLong).toList

  /** The authors' links of a page: (name, its files' URL, its Commons URL; "" without one). The
    * name's link: the round's list with the author in a round's pages (`author-round-files`), the
    * contest files page with them elsewhere (`author-files`).
    */
  private def authorLinks(page: String): Seq[(String, String, String)] =
    Jsoup.parse(page).select(".author-links").asScala.toSeq.map { e =>
      val name = e.selectFirst("a.author-round-files, a.author-files")
      (name.text, name.attr("href"), Option(e.selectFirst("a.author-commons")).fold("")(_.attr("href")))
    }

  /** The column heads of the authors list. */
  private def heads(page: String): Seq[String] =
    Jsoup.parse(page).select("#authors-table th").asScala.map(_.text).toSeq

  private def petroLink(f: Fixture) =
    (Petro, filesUrl(f, Some(Petro)), views.WikiLinks.commonsUserUrl(Petro))

  /** The authors list's rows: author -> its cells' texts from the files' count on. */
  private def rows(page: String): Seq[(String, Seq[String])] =
    Jsoup.parse(page).select("#authors-table tbody tr").asScala.toSeq.map { tr =>
      // the author's name, without the link to their Commons page beside it
      val cells = tr.select("td").asScala.toSeq.map { td =>
        val c = td.clone(); c.select("a.author-commons").remove(); c.text.trim
      }
      (cells(1), cells.drop(2))
    }

  "the author links" should {

    "be on the round's large view, the contest files large view, the round's file list and the conflicts of interest" in {
      testDbApp { app =>
        val f = fixture()
        val (_, large) = get(app, f.organizer, s"/large/round/${f.binary.getId}/user/0/pageid/4")
        val (_, contestLarge) = get(app, f.organizer, s"/contest/${f.contest.getId}/files/4")
        val (_, fileList) = get(app, f.organizer, s"/filelist/round/${f.binary.getId}/user/0/page/1")
        val (_, coi) = get(app, f.organizer, routes.GalleryController.contestFiles(f.contest.getId, coi = true).url)
        // in a round's pages the name opens the round's list (the large view's and the file
        // list's own: all the jurors' votes in the binary order) with the author; the large view
        // has the contest files page as an icon beside it, the file list's rows have no third link
        val ofList = RoundList(f.binary, 0, order = ListOrder.Binary(org.intracer.wmua.BinaryOrder.Default))
          .withAuthor(Some(Petro))
        def inRound(url: String) = (Petro, url, views.WikiLinks.commonsUserUrl(Petro))
        (authorLinks(large) === Seq(inRound(ofList.pageUrl(1)))) and
          (Jsoup.parse(large).selectFirst("#author a.author-files").attr("href") === filesUrl(f, Some(Petro))) and
          (authorLinks(contestLarge) === Seq(petroLink(f))) and
          (authorLinks(fileList) must contain(inRound(ofList.withView(GalleryView.FileList).pageUrl(1)))) and
          (Jsoup.parse(fileList).select("td.file-author a.author-files").asScala must beEmpty) and
          (authorLinks(fileList).map(_._1) must contain(allOf("Ivan", "ivan", "Iván", "O'Brien"))) and
          (Jsoup.parse(coi).select("#coi-people .author-links").asScala.map(_.selectFirst("a.author-files").text) ===
            Seq(Petro)) and
          (authorLinks(coi) === Seq(petroLink(f))) and (tiles(coi) === List(4L)) and
          (tiles(get(app, f.organizer, authorLinks(coi).head._2)._2) === List(4L)) and
          // the counts as the bar's (snippets/count, the maintainer's decision of 2026-11-16): the
          // tab's on every tab, not only its own, and each person's files, without brackets
          {
            val all = Jsoup.parse(get(app, f.organizer, routes.GalleryController.contestFiles(f.contest.getId).url)._2)
            val coiDoc = Jsoup.parse(coi)
            (all.select("#coi-tab:not(.active) > span.wlx-count").text === "1") and
              (coiDoc.select("#coi-tab.active > span.wlx-count").text === "1") and
              (coiDoc.select("#coi-people > li > span.wlx-count-pill > [aria-hidden=true]").asScala.map(
                _.text).toList === List("1")) and
              (coiDoc.select("#coi-people > li > span.wlx-count-pill > .visually-hidden").text === ", 1 file") and
              // (the words " (opens in a new tab)" of a Commons link, for screen readers, aside)
              (coiDoc.select("#coi-people > li").asScala.map { li =>
                val c = li.clone(); c.select(".wlx-ext-mark + .visually-hidden").remove(); c.text
              }
                .mkString(" ") must not(contain("("))) and
              (all.select("#file-tabs a").text must not(contain("(")))
          }
      }
    }

    "open the Commons user page in a new tab, and link the files with the author as stored" in {
      testDbApp { app =>
        val f = fixture()
        val (_, large) = get(app, f.organizer, s"/contest/${f.contest.getId}/files/7")
        val commons = Jsoup.parse(large).selectFirst("#author a.author-commons")
        (commons.attr("href") === "https://commons.wikimedia.org/wiki/User:O%27Brien") and
          (commons.attr("target") === "_blank") and (commons.attr("rel") === "noopener") and
          (Jsoup.parse(large).selectFirst("#author a.author-files").attr("href") === filesUrl(f, Some("O'Brien")))
      }
    }

    "show a juror no author anywhere: large view, its JSON, file list" in {
      testDbApp { app =>
        val f = fixture()
        val r = f.binary.getId
        val u = f.juror.getId
        val (_, large) = get(app, f.juror, s"/large/round/$r/user/$u/pageid/4")
        val json = request(app, f.juror, s"/large/round/$r/user/$u/pageid/4", json = true)
        val (_, list) = get(app, f.juror, s"/filelist/round/$r/user/$u/page/1")
        val jsonAuthors = contentAsJson(json).as[Seq[JsValue]].map(v => (v \ "image" \ "author").asOpt[String])
        (large must not(contain("Грушко"))) and (large must not(contain("author-files"))) and
          (large must not(contain("author-round-files"))) and
          (large must not(contain("commons.wikimedia.org/wiki/User:"))) and
          (jsonAuthors must contain(beNone).forall) and
          (list must not(contain("author-links"))) and (list must not(contain("Грушко"))) and
          (list must not(contain("O'Brien")))
      }
    }
  }

  "the contest files page's author filter" should {

    "list the author's files only, matched exactly: case and accents count" in {
      testDbApp { app =>
        val f = fixture()
        (tiles(get(app, f.organizer, filesUrl(f, Some("Ivan")))._2) === List(1L, 5L)) and
          (tiles(get(app, f.organizer, filesUrl(f, Some("ivan")))._2) === List(2L)) and
          (tiles(get(app, f.organizer, filesUrl(f, Some("Iván")))._2) === List(3L)) and
          (tiles(get(app, f.organizer, filesUrl(f, Some("IVAN")))._2) === Nil) and
          (tiles(get(app, f.organizer, filesUrl(f, Some("Ivan ")))._2) === Nil) and
          (tiles(get(app, f.organizer, filesUrl(f, Some(Petro)))._2) === List(4L)) and
          (tiles(get(app, f.organizer, filesUrl(f, Some("Ivan"), deleted = true))._2) === List(5L))
      }
    }

    "link the author's Commons page beside the filter in a new tab, with Commons' mark" in {
      testDbApp { app =>
        val f = fixture()
        val doc = Jsoup.parse(get(app, f.organizer, filesUrl(f, Some(Petro)))._2)
        (doc.select("a.author-commons").size === 1) and
          (views.ExternalLinksCheck.problems(doc) must beEmpty) and
          // and the guide's help link (HelpLinks), on GitHub
          (views.ExternalLinksCheck.sites(doc) === Set("commons", "other"))
      }
    }

    "show a chip with the author and the files' count, which removes the filter" in {
      testDbApp { app =>
        val f = fixture()
        val (code, page) = get(app, f.organizer, filesUrl(f, Some("Ivan")))
        val chip = Jsoup.parse(page).selectFirst("#author-filter")
        val remove = chip.selectFirst("#author-filter-remove").attr("href")
        val (_, all) = get(app, f.organizer, remove)
        (code === OK) and (chip.selectFirst(".author-chip").text must startWith("Author: Ivan")) and
          // the count a pill of its own (a name may end in digits), read as ", 2 files"
          (chip.select(".author-chip > span.wlx-count-pill > [aria-hidden=true]").text === "2") and
          (chip.select(".author-chip > span.wlx-count-pill > .visually-hidden").text === ", 2 files") and
          (remove === filesUrl(f)) and (tiles(all) === List(1L, 2L, 3L, 4L, 5L, 6L, 7L)) and
          (all must not(contain("author-filter")))
      }
    }

    "keep the author in the large view and its neighbours" in {
      testDbApp { app =>
        val f = fixture()
        val (_, page) = get(app, f.organizer, filesUrl(f, Some("Ivan")))
        val largeUrl = """data-largeUrl="([^"]*)"""".r.findFirstMatchIn(page).get.group(1).replace("&amp;", "&")
        val (_, large) = get(app, f.organizer, largeUrl)
        val next = """href="([^"]*)" title="Next""".r.findFirstMatchIn(large).map(_.group(1).replace("&amp;", "&"))
        (largeUrl === routes.GalleryController.contestFileLarge(f.contest.getId, 1L, author = Some("Ivan")).url) and
          (next === Some(routes.GalleryController.contestFileLarge(f.contest.getId, 5L, author = Some("Ivan")).url))
      }
    }

    "refuse a juror and another contest's organizer, and let root in" in {
      testDbApp { app =>
        val f = fixture()
        (get(app, f.juror, filesUrl(f, Some("Ivan")))._1 === FORBIDDEN) and
          (get(app, f.otherOrganizer, filesUrl(f, Some("Ivan")))._1 === FORBIDDEN) and
          (tiles(get(app, f.root, filesUrl(f, Some("Ivan")))._2) === List(1L, 5L))
      }
    }
  }

  "the authors list" should {

    "show the contest's distinct authors (byte for byte) with their files, linked" in {
      testDbApp { app =>
        val f = fixture()
        val (code, page) = get(app, f.organizer, authorsUrl(f))
        val doc = Jsoup.parse(page)
        (code === OK) and
          (doc.selectFirst(
            "#authors-summary").text === "Contest: 5 authors, 7 files; most by one author: 2 (28.6%)") and
          (doc.selectFirst("#authors-without").text === "Files without a stored author: 1") and
          (rows(page).map { case (a, cells) => a -> cells.head } ===
            Seq("Ivan" -> "2", "ivan" -> "1", "Iván" -> "1", "O'Brien" -> "1", Petro -> "1")) and
          (authorLinks(page) must contain(petroLink(f)))
      }
    }

    "show a round's votes in the order asked, its column heads toggling it with the round tabs' choices kept" in {
      testDbApp { app =>
        val f = fixture()
        val choices = "&order=newest&group=none"
        val (code, page) = get(app, f.organizer, authorsUrl(f, Some(f.binary), Some("-approval")) + choices)
        val doc = Jsoup.parse(page)
        val links = doc.select("#authors-table th a").asScala.toSeq
        // approval rates 100% (Ivan, Петро), 0% (ivan, O'Brien), none (Iván)
        (code === OK) and (rows(page).map(_._1) === Seq("Ivan", Petro, "ivan", "O'Brien", "Iván")) and
          (rows(page).toMap.apply("Ivan") === Seq("1", "1 (100.0%)", "0 (0.0%)", "0 (0.0%)", "100.0%")) and
          (heads(page) === Seq("N", "Author", "Files", "Approved", "Rejected by all", "Not voted yet",
            "Approval rate")) and
          (doc.selectFirst("th[aria-sort]").attr("aria-sort") === "descending") and
          (doc.selectFirst("th a[data-sort=approval]").attr("href") ===
            authorsUrl(f, Some(f.binary), Some("approval")) + choices) and
          (links must not(beEmpty)) and (links.forall(_.attr("href").endsWith(choices)) must beTrue) and
          // the request's language reaches the numbers' form
          (rows(get(app, f.organizer, authorsUrl(f, Some(f.binary), Some("-approval")), lang = "uk")._2).toMap
            .apply("Ivan") === Seq("1", "1 (100,0%)", "0 (0,0%)", "0 (0,0%)", "100,0%"))
      }
    }

    "read a criteria round's number of criteria, its averages shown per criterion" in {
      testDbApp { app =>
        val f = fixture()
        val criteria = roundDao.create(Round(None, 2, Some("Criteria"), contestId = f.contest.getId,
          rates = Round.ratesById(10), active = true, criterionIds = Seq(1L, 2L)))
        criteria.addUsers(Seq(RoundUser(criteria.getId, f.juror.getId, "jury", active = true)))
        selectionDao.batchInsert(Seq(Vote(1L, f.juror.getId, criteria.getId)))
        val vote = VoteJdbc.findBy(1L, f.juror.getId, criteria.getId).get
        // 10 + 10 stored as 20: 10 stars a criterion
        val rated = Seq(1L, 2L).map(c => CriteriaRate.updateRate(vote.getId, c, 10))
        (rated === Seq(true, true)) and
          (rows(get(app, f.organizer, authorsUrl(f, Some(criteria)))._2) === Seq(
            "Ivan" -> Seq("1", "1 (100.0%)", "10.00")))
      }
    }

    "be linked from the contest files page and the round's statistics" in {
      testDbApp { app =>
        val f = fixture()
        val (_, files) = get(app, f.organizer, filesUrl(f))
        val (_, stat) = get(app, f.organizer, s"/roundstat/${f.binary.getId}")
        (Jsoup.parse(files).selectFirst("#authors-link").attr("href") === authorsUrl(f)) and
          (Jsoup.parse(stat).selectFirst("#round-authors-link a").attr("href") === (authorsUrl(f,
            Some(f.binary)) + "&group=none"))
      }
    }

    "refuse a juror and another contest's organizer; a round of another contest is not found" in {
      testDbApp { app =>
        val f = fixture()
        val (jurorCode, jurorPage) = get(app, f.juror, authorsUrl(f))
        (jurorCode === FORBIDDEN) and (jurorPage must not(contain("Ivan"))) and
          (get(app, f.juror, authorsUrl(f, Some(f.binary)))._1 === FORBIDDEN) and
          (get(app, f.otherOrganizer, authorsUrl(f))._1 === FORBIDDEN) and
          (get(app, f.otherOrganizer, authorsUrl(f, Some(f.binary)))._1 === FORBIDDEN) and
          (get(app, f.organizer, authorsUrl(f, Some(f.otherRound)))._1 === NOT_FOUND) and
          (get(app, f.admin, authorsUrl(f))._1 === OK) and
          (get(app, f.root, authorsUrl(f))._1 === OK) and
          (get(app, f.root, authorsUrl(f, Some(f.binary)))._1 === OK)
      }
    }
  }
}
