package controllers
package round

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import services.TestRoundServices
import testkit.{RoundPhaseFixtures, ScopedAppDbSpec}
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}
import views.HelpLinksCheck

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** A round not yet distributed (`distributing`: in review or being set up) has no votes (the maintainer, 2026-12-02):
  *  - its statistics show one line saying so in place of the jurors' table, with its files' page, Matching files, unless
  *    the page's setup line links that page already (round flow plan D2), and no link to a gallery or file list;
  *  - its gallery, by rate and file list are linked nowhere (the galleries' round menu points to Matching files, a
  *    comments report has no view menu), and a request of one goes to Matching files for those who may open it;
  *  - who may see what is unchanged: its jurors are refused as before; a distributed round's pages are as before.
  */
class RoundNotDistributedSpec extends ScopedAppDbSpec with RoundPhaseFixtures {

  /** A contest with 4 files in its category, two jurors, an organizer and an admin. */
  private def setUp(): PhaseContest =
    phaseContest(files = 4, smallFiles = 0, adminJuror = false, root = false)

  /** A round held in review, its files matched (its fill runs inline), no juror: step 3 of its setup. */
  private def inReview(contest: ContestJury, name: String): Round = {
    val r = Round(None, 0, Some(name), contest.getId, active = true)
    roundDao.findById(TestRoundServices.roundService().submit(r, Nil, None, review = true).round.getId).get
  }

  /** A round open to its jurors: held in review, then distributed to both jurors. */
  private def open(c: PhaseContest): Round = {
    val r = inReview(c.contest, "Open")
    TestRoundServices.roundService().distributeReviewed(r.getId, c.admin.id, jurors = Some(c.jurors.map(_.getId)))
    roundDao.findById(r.getId).get
  }

  private def get(app: Application, email: String, path: String): Future[Result] =
    route(app, FakeRequest(GET, path).withSession(Secured.UserName -> email).withCSRFToken).get

  private def page(app: Application, email: String, path: String): Document =
    Jsoup.parse(contentAsString(get(app, email, path)))

  /** Its words as shown, without a help link's hidden words (views.HelpLinksCheck). */
  private def text(e: Element): String = HelpLinksCheck.visibleText(e)

  /** The round's vote views: its gallery, by rate and file list, of all the jurors' votes. */
  private def voteViews(r: Long): Seq[String] =
    Seq(s"/gallery/round/$r/user/0/page/1", s"/byrate/round/$r/user/0/page/1", s"/filelist/round/$r/user/0/page/1")

  /** The page's links to any of the round's galleries or file lists. */
  private def voteLinks(doc: Document, r: Long): Int =
    doc.select(Seq("gallery", "byrate", "filelist").map(v => s"a[href^='/$v/round/$r/']").mkString(", ")).size

  "the statistics of a round not yet distributed" should {

    "say it has no votes in place of the jurors' table, without a link: its files are the header's tab; link no gallery or file list" in {
      testDbApp { implicit app =>
        val c = setUp()
        val round = inReview(c.contest, "Semi")
        val r = round.getId
        val stat = page(app, c.admin.email, s"/roundstat/$r")
        (stat.select("table.wlx-stat-table").size === 0) and
          (text(
            stat.selectFirst(
              "#round-not-distributed")) === "Not distributed to its jurors yet, so it has no votes.") and
          (stat.select("#round-not-distributed a").size === 0) and
          // the header says its step (design D, step 3); no setup line of the page's own
          (text(stat.selectFirst("#round-header-state")) === "Setting up – step 3 of 3: choose jurors") and
          (stat.select("#round-setup-state").size === 0) and
          // one link to the matching files: the header's tab (round flow plan D2)
          (stat.select(s"a[href='/admin/rounds/$r/files']").asScala.map(_.id).toSeq === Seq(
            "round-header-tab-files")) and
          (voteLinks(stat, r) === 0)
      }
    }

    "give its organizer the same line, and the matching files as the header's tab" in {
      testDbApp { implicit app =>
        val c = setUp()
        val r = inReview(c.contest, "Semi").getId
        val stat = page(app, c.organizer.email, s"/roundstat/$r")
        (text(
          stat.selectFirst("#round-not-distributed")) === "Not distributed to its jurors yet, so it has no votes.") and
          (stat.select("#round-setup-state-link").size === 0) and
          (stat.select(s"a[href='/admin/rounds/$r/files']").asScala.map(_.id).toSeq === Seq(
            "round-header-tab-files")) and
          (stat.select("table.wlx-stat-table").size === 0) and
          (voteLinks(stat, r) === 0)
      }
    }
  }

  "the gallery, by rate and file list of a round not yet distributed" should {

    "go to Matching files for its admin and organizer, and stay refused to a juror" in {
      testDbApp { implicit app =>
        val c = setUp()
        val r = inReview(c.contest, "Semi").getId
        foreach(
          for (email <- Seq(c.admin.email, c.organizer.email); path <- voteViews(r)) yield email -> path) {
          case (email, path) =>
            val result = get(app, email, path)
            (status(result) aka s"$email $path" must_== SEE_OTHER) and
              (redirectLocation(result) must beSome(s"/admin/rounds/$r/files"))
        } and foreach(voteViews(r)) { path =>
          status(get(app, c.jurors.head.email, path)) aka path must_== FORBIDDEN
        }
      }
    }

    "be linked nowhere: the galleries' round menu points to Matching files, its comments report has no view menu" in {
      testDbApp { implicit app =>
        val c = setUp()
        val opened = open(c)
        val semi = inReview(c.contest, "Semi")
        val gallery = page(app, c.admin.email, s"/byrate/round/${opened.getId}/user/0/page/1")
        val menu = gallery.select("#round-menu a.dropdown-item").asScala.map(_.attr("href")).toList
        val report = page(app, c.admin.email, s"/comments/round/${semi.getId}/user/0/page/1")
        (menu must contain(s"/admin/rounds/${semi.getId}/files")) and
          (menu.exists(_.startsWith(s"/byrate/round/${opened.getId}/")) must beTrue) and
          (voteLinks(gallery, semi.getId) === 0) and
          (voteLinks(report, semi.getId) === 0)
      }
    }
  }

  "a distributed round" should {

    "keep its jurors' table with its links, and its galleries" in {
      testDbApp { implicit app =>
        val c = setUp()
        val r = open(c).getId
        val stat = page(app, c.admin.email, s"/roundstat/$r")
        (stat.select("table.wlx-stat-table").size === 1) and
          (stat.select("#round-not-distributed").size === 0) and
          (stat.select(s"a[href^='/byrate/round/$r/user/0/page/1']").size must be_>=(1)) and
          (stat.select(s"a[href^='/filelist/round/$r/user/0/page/1']").size must be_>=(1)) and
          foreach(voteViews(r)) { path => status(get(app, c.admin.email, path)) aka path must_== OK }
      }
    }
  }
}
