package controllers

import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, Image}
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import services.TestRoundServices

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** A round not yet distributed (`distributing`: in review or being set up) has no votes (the maintainer, 2026-12-02):
  *  - its statistics show one line saying so in place of the jurors' table, with its files' page, Round files, unless
  *    the page's setup line links that page already (round flow plan D2), and no link to a gallery or file list;
  *  - its gallery, by rate and file list are linked nowhere (the galleries' round menu points to Round files, a
  *    comments report has no view menu), and a request of one goes to Round files for those who may open it;
  *  - who may see what is unchanged: its jurors are refused as before; a distributed round's pages are as before.
  */
class RoundNotDistributedSpec extends PlaySpecification with PlayTestDb {

  sequential

  /** A contest with 4 files in its category, two jurors, an organizer and an admin. */
  private def setUp(): ContestJury = {
    val contest = contestDao.create(None, "WLM", 2026, "Ukraine")
    TestDb.setSource(contest.getId, Some("Category:WLM images"))
    val imgs = (1L to 4L).map(i => Image(i, s"File:Image$i.jpg", None, None, 3000, 2000, Some(s"80-361-000$i")))
    imageDao.batchInsert(imgs)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, imgs)
    def member(email: String, role: String) =
      User.create(User(email, email, None, Set(role), Some(services.PasswordHasher.default.hash("secret")), contest.id))
    Seq("juror1", "juror2").foreach(j => member(s"$j@example.com", "jury"))
    member("organizer@example.com", "organizer")
    member("admin@example.com", "admin")
    contestDao.findById(contest.getId).get
  }

  private def admin = User.findByEmail("admin@example.com").head
  private def jurorIds = Seq("juror1", "juror2").flatMap(j => User.findByEmail(s"$j@example.com").flatMap(_.id))

  /** A round held in review, its files matched (its fill runs inline), no juror: step 3 of its setup. */
  private def inReview(contest: ContestJury, name: String): Round = {
    val r = Round(None, 0, Some(name), contest.getId, active = true)
    roundDao.findById(TestRoundServices.roundService().submit(r, Nil, None, review = true).round.getId).get
  }

  /** A round open to its jurors: held in review, then distributed to both jurors. */
  private def open(contest: ContestJury): Round = {
    val r = inReview(contest, "Open")
    TestRoundServices.roundService().distributeReviewed(r.getId, admin.id, jurors = Some(jurorIds))
    roundDao.findById(r.getId).get
  }

  private def get(app: Application, email: String, path: String): Future[Result] =
    route(app, FakeRequest(GET, path).withSession(Secured.UserName -> email).withCSRFToken).get

  private def page(app: Application, email: String, path: String): Document =
    Jsoup.parse(contentAsString(get(app, email, path)))

  /** Its words as shown, without a help link's hidden words (views.HelpLinksCheck). */
  private def text(e: Element): String = views.HelpLinksCheck.visibleText(e)

  /** The round's vote views: its gallery, by rate and file list, of all the jurors' votes. */
  private def voteViews(r: Long): Seq[String] =
    Seq(s"/gallery/round/$r/user/0/page/1", s"/byrate/round/$r/user/0/page/1", s"/filelist/round/$r/user/0/page/1")

  /** The page's links to any of the round's galleries or file lists. */
  private def voteLinks(doc: Document, r: Long): Int =
    doc.select(Seq("gallery", "byrate", "filelist").map(v => s"a[href^='/$v/round/$r/']").mkString(", ")).size

  "the statistics of a round not yet distributed" should {

    "say it has no votes in place of the jurors' table, with Round files, and link no gallery or file list" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val round = inReview(contest, "Semi")
        val r = round.getId
        val stat = page(app, "admin@example.com", s"/roundstat/$r")
        (stat.select("table.wlx-stat-table").size === 0) and
          (text(stat.selectFirst("#round-not-distributed")) ===
            "Not distributed to its jurors yet, so it has no votes. · Round files") and
          (stat.select("#round-not-distributed a#round-review-link").attr("href") === s"/admin/rounds/$r/review") and
          // its setup line still says its step, with Distribute to jurors (its jurors form)
          (text(stat.selectFirst("#round-setup-state")) === "Setting up – step 3 of 3: choose jurors · Distribute to jurors") and
          // one link to Round files (round flow plan D2)
          (stat.select(s"a[href='/admin/rounds/$r/review']").size === 1) and
          (voteLinks(stat, r) === 0)
      }
    }

    "give its organizer the line without a second link to Round files, which the setup line has" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val r = inReview(contest, "Semi").getId
        val stat = page(app, "organizer@example.com", s"/roundstat/$r")
        (text(stat.selectFirst("#round-not-distributed")) === "Not distributed to its jurors yet, so it has no votes.") and
          (stat.select("#round-review-link").size === 0) and
          (stat.select("#round-setup-state-link").attr("href") === s"/admin/rounds/$r/review") and
          (stat.select(s"a[href='/admin/rounds/$r/review']").size === 1) and
          (stat.select("table.wlx-stat-table").size === 0) and
          (voteLinks(stat, r) === 0)
      }
    }

    "say so in the round form's Jurors panel too, without its links" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val r = inReview(contest, "Semi").getId
        val table = page(app, "admin@example.com", s"/roundstat/$r/table?from=form")
        (text(table.selectFirst("#round-not-distributed")) === "Not distributed to its jurors yet, so it has no votes.") and
          (table.select("a").size === 0) and (table.select("table").size === 0)
      }
    }
  }

  "the gallery, by rate and file list of a round not yet distributed" should {

    "go to Round files for its admin and organizer, and stay refused to a juror" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val r = inReview(contest, "Semi").getId
        foreach(for (email <- Seq("admin@example.com", "organizer@example.com"); path <- voteViews(r)) yield email -> path) {
          case (email, path) =>
            val result = get(app, email, path)
            (status(result) aka s"$email $path" must_== SEE_OTHER) and
              (redirectLocation(result) must beSome(s"/admin/rounds/$r/review"))
        } and foreach(voteViews(r)) { path =>
          status(get(app, "juror1@example.com", path)) aka path must_== FORBIDDEN
        }
      }
    }

    "be linked nowhere: the galleries' round menu points to Round files, its comments report has no view menu" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val opened = open(contest)
        val semi = inReview(contest, "Semi")
        val gallery = page(app, "admin@example.com", s"/byrate/round/${opened.getId}/user/0/page/1")
        val menu = gallery.select("#round-menu a.dropdown-item").asScala.map(_.attr("href")).toList
        val report = page(app, "admin@example.com", s"/comments/round/${semi.getId}/user/0/page/1")
        (menu must contain(s"/admin/rounds/${semi.getId}/review")) and
          (menu.exists(_.startsWith(s"/byrate/round/${opened.getId}/")) must beTrue) and
          (voteLinks(gallery, semi.getId) === 0) and
          (voteLinks(report, semi.getId) === 0)
      }
    }
  }

  "a distributed round" should {

    "keep its jurors' table with its links, and its galleries" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val r = open(contest).getId
        val stat = page(app, "admin@example.com", s"/roundstat/$r")
        (stat.select("table.wlx-stat-table").size === 1) and
          (stat.select("#round-not-distributed").size === 0) and
          (stat.select(s"a[href^='/byrate/round/$r/user/0/page/1']").size must be_>=(1)) and
          (stat.select(s"a[href^='/filelist/round/$r/user/0/page/1']").size must be_>=(1)) and
          foreach(voteViews(r)) { path => status(get(app, "admin@example.com", path)) aka path must_== OK }
      }
    }
  }
}
