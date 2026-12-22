package controllers
package contest.series

import db.scalikejdbc.{ContestJuryJdbc, SeriesJdbc, User, UserContestJdbc}
import db.scalikejdbc.{Round, Series, SharedTestDb, UserContest}
import org.intracer.wmua.ContestJury
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test._
import services.diagnostics.HealthFixtures
import services.series.ContestSeries
import testkit.TestData.createRoot
import testkit.{AppDbSpec, SerialGroup}
import testkit.{TestData, Unique}

import java.time.{Instant, Year}
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** Root's contest series pages (contest series plan §5.3, §6; CY-1): root only (signed out: the
  * login page or nothing written; a juror, an organizer and a contest admin: 403, nothing written);
  * root creates a series, confirms proposals in bulk and undoes the batch, assigns, retires and
  * un-retires a contest; the contests page's Series and Status menus and its Manage series link
  * (root's only, the series pages' way in); the contest menu grouped by
  * series (§5.1); a retired contest's member can't switch to it.
  */
class SeriesControllerSpec extends AppDbSpec with SerialGroup {
  override protected def serialReason: String =
    "empties the tables inside an example or a fixture"

  private def send(method: String, path: String, by: Option[User], form: (String, String)*)(implicit
      app: Application): Future[Result] = {
    val base = FakeRequest(method, path).withHeaders(ACCEPT -> "text/html")
    val withSession = by.fold(base)(u =>
      base.withSession(Seq(Secured.UserName -> u.email) ++
        u.contestId.map(Secured.CurrentContestId -> _.toString): _*))
    route(app, withSession.withFormUrlEncodedBody(form: _*).withCSRFToken).get
  }

  private def member(role: String, contest: ContestJury) =
    TestData.createAccount(
      User(role, Unique.email(role.toLowerCase, "example.org"), None, Set(role), Some("hash"), contest.id))

  "the series pages" should {

    "refuse everyone but root, writing nothing; signed out, the login page" in {
      testDbApp { implicit app =>
        SharedTestDb.truncateAll()
        val contest = TestData.insertContest("Wiki Loves Monuments", 2025, "Nepal")
        val root = createRoot()
        val seriesName = Unique.name("Wiki Loves Monuments in Nepal")
        val seriesId = ContestSeries.createSeriesTx(seriesName, Some("wlm"), Some("Nepal"), None,
          root.getId).toOption.get
        val gets = Seq("/admin/series", "/admin/series/assign", s"/admin/series/$seriesId",
          s"/admin/contests/${contest.getId}/series")
        val posts = Seq(
          "/admin/series" -> Seq("name" -> "Sneaky"),
          "/admin/series/assign" -> Seq("p" -> "wlm:np", "c.wlm:np" -> contest.getId.toString),
          "/admin/series/batches/1/undo" -> Nil,
          s"/admin/series/$seriesId/rename" -> Seq("name" -> "Sneaky"),
          s"/admin/series/$seriesId/retire" -> Nil,
          s"/admin/series/$seriesId/unretire" -> Nil,
          s"/admin/contests/${contest.getId}/series" -> Seq("seriesId" -> seriesId.toString),
          s"/admin/contests/${contest.getId}/retire" -> Nil,
          s"/admin/contests/${contest.getId}/unretire" -> Nil)

        val signedOut = gets.map(p => send(GET, p, None))
        signedOut.map(status(_)).distinct === Seq(SEE_OTHER)
        signedOut.flatMap(redirectLocation(_)).forall(_.startsWith("/auth")) must beTrue
        posts.foreach { case (p, f) => status(send(POST, p, None, f: _*)) must be_!=(OK) }

        for (role <- Seq("jury", "organizer", "admin")) {
          val user = member(role, contest)
          gets.map(p => status(send(GET, p, Some(user)))).distinct === Seq(FORBIDDEN)
          posts.map { case (p, f) => status(send(POST, p, Some(user), f: _*)) }.distinct === Seq(FORBIDDEN)
        }
        // nothing written
        SeriesJdbc.findAll().map(_.name) === Seq(seriesName)
        SeriesJdbc.findById(seriesId).exists(_.retired) must beFalse
        ContestJuryJdbc.findById(contest.getId).map(c => (c.seriesId, c.retired)) must beSome((None, false))

        gets.map(p => status(send(GET, p, Some(root)))).distinct === Seq(OK)
      }
    }

    "be reached from the Manage series link next to the contests page's Series menu, root's only" in {
      testDbApp { implicit app =>
        SharedTestDb.truncateAll()
        val contest = TestData.insertContest("Wiki Loves Monuments", 2025, "Nepal")
        val root = createRoot()
        val page = Jsoup.parse(contentAsString(send(GET, "/contests", Some(root))))
        val link = page.select("#contests-manage-series a")
        // the maintainer's decision of 2026-11-20: next to the Series menu, not in root's pages
        (link.attr("href") === "/admin/series") and
          (link.text() === "Manage series") and
          (page.selectFirst("#contests-series-menu").nextElementSibling().id() === "contests-manage-series") and
          (page.select("#menu-series, #page-series").size === 0) and
          // the only way there: CY-1's link under the title is gone (the maintainer, 2026-11-20)
          (page.select("#contests-series-link").size === 0) and
          (page.select("a[href=/admin/series]").size === 1) and
          forall(Seq("organizer", "admin")) { role =>
            val res = send(GET, "/contests", Some(member(role, contest)))
            (status(res) === FORBIDDEN) and
              (Jsoup.parse(contentAsString(res)).select("#contests-manage-series, a[href=/admin/series]").size === 0)
          }
      }
    }

    "let root create a series, confirm proposals as a batch, undo it, and retire a contest" in {
      testDbApp { implicit app =>
        SharedTestDb.truncateAll()
        val root = createRoot()
        // live series' names are unique (series.live_name): the names root gives, tagged
        val (wle, wlm) = (Unique.name("Wiki Loves Earth in Ukraine"), Unique.name("WLM in Ukraine"))
        val y24 = TestData.insertContest("Wiki Loves Monuments", 2024, "Ukraine")
        val y25 = TestData.insertContest("Wiki Loves Monuments", 2025, "Ukraine")
        val created =
          send(POST, "/admin/series", Some(root), "name" -> wle, "contestType" -> "wle",
            "country" -> "Ukraine")
        status(created) === SEE_OTHER
        SeriesJdbc.findAll().map(_.name) === Seq(wle)

        val page = Jsoup.parse(contentAsString(send(GET, "/admin/series/assign", Some(root))))
        page.select("fieldset.series-proposal").asScala.map(_.attr("data-proposal")).toSeq === Seq("wlm:ua")
        page.select("input[name=existing.wlm:ua]").attr("value") === "none"
        page.select("input[name=c.wlm:ua]").asScala.map(_.attr("value")).toSet === Set(y24.getId.toString,
          y25.getId.toString)

        // y24 left out by unticking it
        // what root didn't see is refused, nothing written: a contest not in the proposal, another series offered
        val other = TestData.insertContest("Wiki Loves Earth", 2025, "Nepal")
        for (form <- Seq(
            Seq("p" -> "wlm:ua", "existing.wlm:ua" -> "none", "c.wlm:ua" -> other.getId.toString),
            Seq("p" -> "wlm:ua", "existing.wlm:ua" -> "7", "c.wlm:ua" -> y25.getId.toString),
            Seq("p" -> "wle:np", "existing.wle:np" -> "none", "c.wle:np" -> other.getId.toString,
              "c.wle:np" -> y25.getId.toString))) {
          val refused = send(POST, "/admin/series/assign", Some(root), form: _*)
          flash(refused).get("series-error") must beSome("series.assign.changed")
        }
        ContestJuryJdbc.findAll().flatMap(_.seriesId) must beEmpty
        SeriesJdbc.findAll().map(_.name) === Seq(wle)
        TestData.deleteContest(other.getId)

        val confirmed =
          send(POST, "/admin/series/assign", Some(root), "p" -> "wlm:ua", "name.wlm:ua" -> wlm,
            "existing.wlm:ua" -> "none", "c.wlm:ua" -> y25.getId.toString)
        status(confirmed) === SEE_OTHER
        flash(confirmed).get("series-done") must beSome("series.assign.done")
        val series = SeriesJdbc.findAll().find(_.name == wlm).get
        ContestJuryJdbc.findById(y25.getId).flatMap(_.seriesId) must beSome(series.id)
        ContestJuryJdbc.findById(y24.getId).flatMap(_.seriesId) must beNone

        val batch = flash(confirmed).get("series-batch").get.toLong
        val list = contentAsString(send(GET, "/admin/series", Some(root)))
        list must contain(s"/admin/series/batches/$batch/undo")
        status(send(POST, s"/admin/series/batches/$batch/undo", Some(root))) === SEE_OTHER
        ContestJuryJdbc.findById(y25.getId).flatMap(_.seriesId) must beNone

        // a contest's series page: assign, retire, un-retire
        status(send(POST, s"/admin/contests/${y24.getId}/series", Some(root),
          "seriesId" -> series.id.toString)) === SEE_OTHER
        ContestJuryJdbc.findById(y24.getId).flatMap(_.seriesId) must beSome(series.id)
        val retired = send(POST, s"/admin/contests/${y24.getId}/retire", Some(root), "comment" -> "a test")
        flash(retired).get("series-done") must beSome("contest.retired.done")
        ContestJuryJdbc.findById(y24.getId).exists(_.retired) must beTrue
        val contestPage = contentAsString(send(GET, s"/admin/contests/${y24.getId}/series", Some(root)))
        contestPage must contain("a test")
        "series\\.[a-z.]+".r.findAllIn(contestPage.replaceAll("data-[a-z]+=\"[^\"]*\"", "")).toSeq must beEmpty

        // the contests page: retired ones only behind the Status menu, the series column and menu
        val contests = Jsoup.parse(contentAsString(send(GET, "/contests?year=all", Some(root))))
        contests.select("tr.contest-row").asScala.map(_.attr("data-contest")).toSeq === Seq(y25.getId.toString)
        val retiredOnly = Jsoup.parse(contentAsString(send(GET, "/contests?year=all&status=retired", Some(root))))
        retiredOnly.select("tr.contest-row").asScala.map(_.attr("data-contest")).toSeq === Seq(y24.getId.toString)
        retiredOnly.select("tr.contest-row td.contest-series a").text() === wlm
        val bySeries =
          Jsoup.parse(contentAsString(send(GET, s"/contests?year=all&status=all&series=${series.id}", Some(root))))
        bySeries.select("tr.contest-row").asScala.map(_.attr("data-contest")).toSeq === Seq(y24.getId.toString)
        bySeries.select("#contests-series-menu").size === 1
      }
    }

    "confirm a proposal beside a same-year contest flagged by its round files only" in {
      testDbApp { implicit app =>
        SharedTestDb.truncateAll()
        val root = createRoot()
        val ticked = TestData.insertContest("Wiki Loves Monuments", 2025, "Ukraine")
        // the same type, country and year, flagged only by its round's files (Armenia's)
        val files = Unique.pageIds(10)
        val host = HealthFixtures.contestWithFiles("Wiki Loves Monuments", 2025, "Ukraine",
          None, files)
        HealthFixtures.inCountries("Category:Images from Wiki Loves Monuments 2025 in ",
          "Armenia" -> files)
        HealthFixtures.round(host, 1, "Armenia", files = files,
          status = Round.Status.Paused)
        val page = Jsoup.parse(contentAsString(send(GET, "/admin/series/assign", Some(root))))
        page.select("input[name=c.wlm:ua]").asScala.map(_.attr("value")).toSeq === Seq(ticked.getId.toString)
        page.select(s"tr.series-left-row[data-contest=${host.getId}]").attr("data-reason") === "reuse"
        val confirmed =
          send(POST, "/admin/series/assign", Some(root), "p" -> "wlm:ua", "name.wlm:ua" -> Unique.name("WLM in Ukraine"),
            "existing.wlm:ua" -> "none", "c.wlm:ua" -> ticked.getId.toString)
        flash(confirmed).get("series-error") must beNone
        flash(confirmed).get("series-done") must beSome("series.assign.done")
        ContestJuryJdbc.findById(ticked.getId).flatMap(_.seriesId) must beSome
        ContestJuryJdbc.findById(host.getId).flatMap(_.seriesId) must beNone
      }
    }

    "group the contest menu by series, and keep a retired contest out of it and of switching" in {
      testDbApp { implicit app =>
        SharedTestDb.truncateAll()
        val root = createRoot()
        val year = Year.now().getValue
        val now = TestData.insertContest("Wiki Loves Monuments", year, "Nepal")
        val last = TestData.insertContest("Wiki Loves Monuments", year - 1, "Nepal")
        val old = TestData.insertContest("Wiki Loves Monuments", year - 4, "Nepal")
        val loose = TestData.insertContest("Wiki Loves Earth", year, "Nepal")
        val gone = TestData.insertContest("Wiki Loves Earth", year - 1, "Nepal")
        val seriesName = Unique.name("Wiki Loves Monuments in Nepal")
        val series = ContestSeries.createSeriesTx(seriesName, Some("wlm"), Some("Nepal"), None,
          root.getId).toOption.get
        Seq(now, last, old).foreach(c => ContestSeries.setSeries(c.getId, Some(series), root.getId, None))
        val admin = member("admin", now)
        Seq(last, old, loose, gone).foreach(c => TestData.addMembership(admin.getId, c.getId, "admin"))
        ContestSeries.retireContest(gone.getId, root.getId, None)

        val profile = send(GET, s"/users/edit/${admin.getId}", Some(admin))
        status(profile) === OK
        val html = Jsoup.parse(contentAsString(profile))
        val items =
          html.select("ul.dropdown-menu").asScala.find(_.select("form[action^=/switch-contest/]").size > 0).get
            .select("h6.contest-menu-heading, form[action^=/switch-contest/]").asScala.map { e =>
              if (e.tagName == "h6") "# " + e.text() else e.attr("action").stripPrefix("/switch-contest/")
            }.toSeq
        items === Seq(s"# Series: $seriesName", now.getId.toString, last.getId.toString,
          "# Earlier years", old.getId.toString, "# Other contests", loose.getId.toString)
        // switching to the retired contest is refused
        status(send(POST, s"/switch-contest/${gone.getId}", Some(admin))) === FORBIDDEN
      }
    }
  }

  "the menu's groups" should {
    "be one group without headings when no entry is in a live series" in {
      val a = UserContest(1, 1, "admin") -> ContestJury(Some(1), "Wiki Loves Earth", 2025, "Nepal", None)
      val b = UserContest(1, 2, "admin") -> ContestJury(Some(2), "Wiki Loves Earth", 2024, "Nepal", None,
        seriesId = Some(5))
      val retired = Series(5, "Old", None, None, None, None, Instant.EPOCH,
        Some(Instant.EPOCH), None)
      JurorContests.groups(Seq(a, b), _ => Seq(retired), 2025) === Seq(JurorContests.MenuGroup(None, Seq(a, b)))
      JurorContests.groups(Nil, _ => Nil, 2025) must beEmpty
    }
  }
}
