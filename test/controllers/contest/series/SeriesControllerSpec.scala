package controllers
package contest.series

import db.scalikejdbc.{ContestJuryJdbc, Series, SeriesJdbc, UserContest}
import org.jsoup.Jsoup
import play.api.test._
import scalikejdbc.scalikejdbcSQLInterpolationImplicitDef
import services.series.ContestSeries
import testkit.TestData.createRoot
import testkit.{ScopedAppDbSpec, TestData, Unique}
import ua.org.wikimedia.wlx.jury.ContestJury

import java.time.{Instant, Year}
import scala.jdk.CollectionConverters._

/** Root's contest series pages (contest series plan §5.3, §6; CY-1): root only (signed out: the
  * login page or nothing written; a juror, an organizer and a contest admin: 403, nothing written);
  * the contests page's Manage series link (root's only, the series pages' way in); the contest menu
  * grouped by series (§5.1); a retired contest's member can't switch to it. Each example's rows are
  * its own: its contests, accounts and a series of a unique name. Root's proposals and the contests
  * list, which read every contest, are [[SeriesAssignSpec]]'s.
  */
class SeriesControllerSpec extends ScopedAppDbSpec with SeriesRequests {

  "the series pages" should {

    "refuse everyone but root, writing nothing; signed out, the login page" in {
      testDbApp { implicit app =>
        val contest = TestData.insertContest("Wiki Loves Monuments", 2025, "Nepal")
        val root = createRoot()
        val seriesName = Unique.name("Wiki Loves Monuments in Nepal")
        val seriesId = ContestSeries.createSeriesTx(seriesName, Some("wlm"), Some("Nepal"), None,
          root.getId).toOption.get
        val gets = Seq("/admin/series", "/admin/series/assign", s"/admin/series/$seriesId",
          s"/admin/contests/${contest.getId}/series")
        val sneaky = Unique.name("Sneaky")
        val posts = Seq(
          "/admin/series" -> Seq("name" -> sneaky),
          "/admin/series/assign" -> Seq("p" -> "wlm:np", "c.wlm:np" -> contest.getId.toString),
          "/admin/series/batches/1/undo" -> Nil,
          s"/admin/series/$seriesId/rename" -> Seq("name" -> sneaky),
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
        // nothing written: no series of the posted name (read by it, not every series: testing practices §2.1a), and
        // the example's own as it was
        sql"SELECT COUNT(*) FROM series WHERE name = $sneaky".map(_.int(1)).single() must beSome(0)
        SeriesJdbc.findById(seriesId).map(_.name) must beSome(seriesName)
        SeriesJdbc.findById(seriesId).exists(_.retired) must beFalse
        ContestJuryJdbc.findById(contest.getId).map(c => (c.seriesId, c.retired)) must beSome((None, false))

        gets.map(p => status(send(GET, p, Some(root)))).distinct === Seq(OK)
      }
    }

    "be reached from the Manage series link next to the contests page's Series menu, root's only" in {
      testDbApp { implicit app =>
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

    "group the contest menu by series, and keep a retired contest out of it and of switching" in {
      testDbApp { implicit app =>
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
