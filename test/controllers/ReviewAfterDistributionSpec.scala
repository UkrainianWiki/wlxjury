package controllers

import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, Image}
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}
import play.api.Application
import play.api.libs.json.Json
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.TestRoundServices
import services.distribution.RoundDistributionHandler

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** After a round's files are given out (the maintainer's decision of 2026-12-01, "Go to statistics"):
  *  - a successful Distribute lands on the round's statistics, with a notice of the files given out
  *    and to how many jurors (directly when its job has ended by then, as jobs run inline here; else
  *    the review page's job status goes there when it ends, `data-done-url`, or the review page
  *    itself when opened from Distribute after the job ended);
  *  - a failed or cancelled distribute stays in review, at step 3, its page as before;
  *  - the review page of a distributed round, "Matching files" under the round's header (design D, step 3), says at
  *    the top that its files were given out (its statistics are the header's tab), and of its edits keeps only "Edit
  *    source and filters…";
  *  - a round in review, or being distributed, keeps its page as before.
  */
class ReviewAfterDistributionSpec extends PlaySpecification with PlayTestDb {

  sequential

  /** A contest with 8 files in its category, two jurors, an organizer and an admin; another contest's admin. */
  private def setUp(): ContestJury = {
    val contest = contestDao.create(None, "WLM", 2026, "Ukraine")
    TestDb.setSource(contest.getId, Some("Category:WLM images"))
    val imgs = (1L to 8L).map(i => Image(i, s"File:Image$i.jpg", None, None, 3000, 2000, Some(s"80-361-000$i")))
    imageDao.batchInsert(imgs)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, imgs)
    def member(email: String, role: String, contestId: Option[Long]) =
      User.create(User(email, email, None, Set(role), Some(services.PasswordHasher.default.hash("secret")), contestId))
    Seq("juror1", "juror2").foreach(j => member(s"$j@example.com", "jury", contest.id))
    member("organizer@example.com", "organizer", contest.id)
    member("admin@example.com", "admin", contest.id)
    val other = contestDao.create(None, "WLE", 2026, "Ukraine")
    member("other-admin@example.com", "admin", other.id)
    contestDao.findById(contest.getId).get
  }

  private def admin = User.findByEmail("admin@example.com").head
  private def jurorIds = Seq("juror1", "juror2").flatMap(j => User.findByEmail(s"$j@example.com").flatMap(_.id))

  /** A round held in review, its files matched (its fill runs inline), no juror. */
  private def inReview(contest: ContestJury, name: String): Round = {
    val r = Round(None, 0, Some(name), contest.getId, active = true)
    roundDao.findById(TestRoundServices.roundService().submit(r, Nil, None, review = true).round.getId).get
  }

  /** A distribution job of `r` with `params` and `status` (queued: never run here). */
  private def job(contest: ContestJury, r: Round, status: String, params: (String, Json.JsValueWrapper)*): Long =
    scalikejdbc.DB.autoCommit { implicit s =>
      val id = services.jobs.JobJdbc.insert(services.jobs.NewJob(RoundDistributionHandler.Kind, contest.id,
        Some(RoundDistributionHandler.SubjectType), r.id, Some(RoundDistributionHandler.dedupeKey(r.getId)),
        params = Json.obj(params: _*)), owner = None)
      scalikejdbc.SQL("UPDATE job SET status = ? WHERE id = ?").bind(status, id).update()
      id
    }

  private val DistributeParams: Seq[(String, Json.JsValueWrapper)] =
    Seq("mode" -> RoundDistributionHandler.Mode.Distribute, "fromReview" -> true)

  private def request(method: String, email: String, path: String, body: Seq[(String, String)] = Nil) =
    FakeRequest(method, path).withFormUrlEncodedBody(body: _*).withSession(Secured.UserName -> email).withCSRFToken

  private def get(app: Application, email: String, path: String): Future[Result] =
    route(app, request(GET, email, path)).get

  private def page(app: Application, email: String, path: String): Document =
    Jsoup.parse(contentAsString(get(app, email, path)))

  private def distribute(app: Application, r: Round): Future[Result] =
    route(app, request(POST, "admin@example.com", s"/admin/rounds/${r.getId}/distribute",
      Seq("jurorsShown" -> "true", "jurors[0]" -> jurorIds.head.toString, "jurors[1]" -> jurorIds(1).toString,
        "distribution" -> "0"))).get

  /** Its words as shown, without a help link's hidden words (views.HelpLinksCheck). */
  private def text(e: Element): String = views.HelpLinksCheck.visibleText(e)

  private val DistributedText = "The round's files have been given out to its jurors. Follow the voting on Statistics."

  "a successful Distribute" should {

    "land on the round's statistics with the notice of the files given out, the round open" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val round = inReview(contest, "Final")
        val r = round.getId
        val res = distribute(app, round)
        val location = redirectLocation(res).getOrElse("")
        val stat = page(app, "admin@example.com", location)
        (status(res) === SEE_OTHER) and (location must beMatching(s"/roundstat/$r[?]distributed=[0-9]+")) and
          (Round.findById(r).get.openToJurors must beTrue) and
          (text(stat.selectFirst("#round-distributed-notice.alert-success")) === "Round “Final”: 8 files given out to 2 jurors.") and
          (stat.selectFirst("#round-distributed-notice").attr("role") === "status") and
          // the plain statistics, without the job: no notice
          (page(app, "admin@example.com", s"/roundstat/$r").select("#round-distributed-notice").size === 0) and
          // its organizer sees the same notice (read only, as the page); a juror and another contest's admin are
          // refused the page as before, signed out goes to the sign-in
          (text(page(app, "organizer@example.com", location).selectFirst("#round-distributed-notice")) ===
            "Round “Final”: 8 files given out to 2 jurors.") and
          (status(get(app, "juror1@example.com", location)) === FORBIDDEN) and
          (status(get(app, "other-admin@example.com", location)) === FORBIDDEN) and
          (redirectLocation(route(app, FakeRequest(GET, location)).get) must beSome(startWith("/auth")))
      }
    }

    "show no notice for a job that isn't this round's ended distribute" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val first = inReview(contest, "First")
        val second = inReview(contest, "Second")
        val firstJob = redirectLocation(distribute(app, first)).get.split("=").last.toLong
        val secondRes = distribute(app, second)
        val secondJob = redirectLocation(secondRes).get.split("=").last.toLong
        val fill = services.RoundService.latestFillJob(second).map(_.id).get
        def notices(path: String) = page(app, "admin@example.com", path).select("#round-distributed-notice").size
        (notices(s"/roundstat/${first.getId}?distributed=$firstJob") === 1) and
          // another round's job, its fill, an unknown id
          (notices(s"/roundstat/${first.getId}?distributed=$secondJob") === 0) and
          (notices(s"/roundstat/${second.getId}?distributed=$fill") === 0) and
          (notices(s"/roundstat/${second.getId}?distributed=999999") === 0)
      }
    }

    "go on to the statistics from the review page it was sent to, once its job has ended" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val round = inReview(contest, "Final")
        val r = round.getId
        val jobId = redirectLocation(distribute(app, round)).get.split("=").last.toLong
        def review(flashJob: Long) =
          route(app, FakeRequest(GET, s"/admin/rounds/$r/files").withSession(Secured.UserName -> "admin@example.com")
            .withFlash(RoundReviewController.DistributeFlash -> flashJob.toString).withCSRFToken).get
        val other = inReview(contest, "Other")
        val otherJob = redirectLocation(distribute(app, other)).get.split("=").last.toLong
        (status(review(jobId)) === SEE_OTHER) and
          (redirectLocation(review(jobId)) must beSome(s"/roundstat/$r?distributed=$jobId")) and
          // another round's job in the flash: the review page itself
          (status(review(otherJob)) === OK)
      }
    }

    "leave the review page as it is for a flashed job still running, its job status going on" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val round = inReview(contest, "Final")
        val r = round.getId
        val running = job(contest, round, "queued", DistributeParams: _*)
        val res = route(app, FakeRequest(GET, s"/admin/rounds/$r/files").withSession(Secured.UserName -> "admin@example.com")
          .withFlash(RoundReviewController.DistributeFlash -> running.toString).withCSRFToken).get
        val review = Jsoup.parse(contentAsString(res))
        (status(res) === OK) and
          (review.select(".job-status").attr("data-done-url") === s"/roundstat/$r?distributed=$running") and
          (review.select("#round-review-distributed").size === 0)
      }
    }

    "say the round's files given out by all its distributions, after one that failed and Distribute again" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val round = inReview(contest, "Final")
        val r = round.getId
        // a distribute that failed after giving 3 of the 8 files to both jurors: the round's jurors fixed
        DB.localTx { implicit s =>
          RoundWrites.lock(Seq(r))
          for (p <- 1L to 3L; j <- jurorIds) VoteJdbc.create(p, 0, j, r)
          jurorIds.foreach(j => sql"INSERT INTO round_user (user_id, round_id, role, active) VALUES ($j, $r, 'jury', TRUE)".update())
        }
        job(contest, round, "failed", DistributeParams: _*)
        // Distribute again, to the round's jurors: its job gives out the other 5
        val res = route(app, request(POST, "admin@example.com", s"/admin/rounds/$r/distribute")).get
        val location = redirectLocation(res).getOrElse("")
        val jobId = location.split("=").last.toLongOption
        val stat = page(app, "admin@example.com", location)
        (location must beMatching(s"/roundstat/$r[?]distributed=[0-9]+")) and
          (jobId.flatMap(services.jobs.JobJdbc.findById(_)).map(RoundDistributionHandler.imagesAdded) must beSome(5L)) and
          (text(stat.selectFirst("#round-distributed-notice")) === "Round “Final”: 8 files given out to 2 jurors.")
      }
    }
  }

  "the statistics' notice" should {

    "be only for a done distribute of the round from its review: not a failed one, a top-up or another contest's" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val round = inReview(contest, "Open")
        TestRoundServices.roundService().distributeReviewed(round.getId, admin.id, jurors = Some(jurorIds))
        val r = round.getId
        val open = Round.findById(r).get
        val done = job(contest, open, "done", DistributeParams: _*)
        val failed = job(contest, open, "failed", DistributeParams: _*)
        val topUp = job(contest, open, "done", "mode" -> RoundDistributionHandler.Mode.Distribute, "topUpWaiting" -> true)
        // a round of another contest, distributed, its done distribute
        val elsewhere = contestDao.create(None, "WLM", 2025, "Armenia")
        val otherRound = roundDao.create(Round(None, 0, Some("Elsewhere"), elsewhere.getId, active = true))
        val otherJob = job(elsewhere, otherRound, "done", DistributeParams: _*)
        def notices(jobId: Long) =
          page(app, "admin@example.com", s"/roundstat/$r?distributed=$jobId").select("#round-distributed-notice").size
        (open.openToJurors must beTrue) and
          (notices(done) === 1) and (notices(failed) === 0) and (notices(topUp) === 0) and (notices(otherJob) === 0) and
          // the other contest's round itself stays refused to this contest's admin
          (status(get(app, "admin@example.com", s"/roundstat/${otherRound.getId}?distributed=$otherJob")) === FORBIDDEN)
      }
    }
  }

  "a round being distributed" should {

    "keep its review page, its job status going to the statistics when done; another job reloads it" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val round = inReview(contest, "Final")
        val r = round.getId
        val running = job(contest, round, "queued", DistributeParams: _*)
        val review = page(app, "admin@example.com", s"/admin/rounds/$r/files")
        val reapplying = inReview(contest, "Reapply")
        job(contest, reapplying, "queued", "mode" -> RoundDistributionHandler.Mode.Fill, "fromReview" -> true,
          "reapply" -> true)
        val reapplyPage = page(app, "admin@example.com", s"/admin/rounds/${reapplying.getId}/files")
        (review.select("h1").asScala.map(_.text).toSeq === Seq("Round “Final”")) and
          (review.title === "Matching files: round “Final”") and
          (text(review.selectFirst("#round-review-state")) ===
            "The files are being distributed to the jurors. The round opens to them when it has finished.") and
          (review.select(".job-status").attr("data-done-url") === s"/roundstat/$r?distributed=$running") and
          (review.select("#round-review-distributed").size === 0) and
          (reapplyPage.select(".job-status").size === 1) and
          (reapplyPage.select(".job-status[data-done-url]").size === 0)
      }
    }
  }

  "a failed or cancelled distribute" should {

    "stay in review at step 3, its page as before, its statistics without the notice" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val failed = inReview(contest, "Failed")
        val failedJob = job(contest, failed, "failed", DistributeParams: _*)
        val cancelled = inReview(contest, "Cancelled")
        val cancelledJob = job(contest, cancelled, "cancelled", DistributeParams: _*)
        foreach(Seq(failed -> failedJob, cancelled -> cancelledJob)) { case (round, jobId) =>
          val r = round.getId
          val review = page(app, "admin@example.com", s"/admin/rounds/$r/files")
          val stat = page(app, "admin@example.com", s"/roundstat/$r?distributed=$jobId")
          (Round.findById(r).get.inReview must beTrue) and
            // the header's step 3 (design D, step 3): its numbered tabs, no step bar of the page's own
            (text(review.selectFirst("#round-header-state")) must startWith("Setting up – step 3 of 3: choose jurors")) and
            (review.select("#round-header-menu [aria-current=step]").asScala.map(_.id).toSeq === Seq("round-header-tab-files")) and
            (review.select(".wlx-setup-steps").size === 1) and
            (review.select("a#round-review-distribute-link").size === 1) and
            // the form: its header's File rules tab only (no Edit round N of the page's own)
            (review.select("a[href$='/rules'], a[href*='/rules?']").asScala.map(_.id).toSeq === Seq("round-header-tab-rules")) and
            (review.select("#round-review-distributed, .job-status[data-done-url]").size === 0) and
            (stat.select("#round-distributed-notice").size === 0) and
            // its state in the statistics' header (design D, step 3)
            (text(stat.selectFirst("#round-header-state")) must startWith("Setting up – step 3 of 3: choose jurors")) and
            (stat.select("#round-setup-state").size === 0)
        }
      }
    }
  }

  "a round's page with the header, its navbar" should {

    "name the page by its tab in the Pages button, cut short, and keep the composed title for the browser, also for a 200-character round name" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val name = "L" * 200
        val round = inReview(contest, name)
        val r = round.getId
        val review = page(app, "admin@example.com", s"/admin/rounds/$r/files")
        val stat = page(app, "admin@example.com", s"/roundstat/$r")
        val jurors = page(app, "admin@example.com", s"/admin/rounds/$r/jurors")
        val form = page(app, "admin@example.com", s"/admin/rounds/$r/rules")
        def label(d: Document) = d.selectFirst("#pages-menu .wlx-nav-label")
        // the button's label is the tab's name (the other tabs' names it reserves the room of are aria-hidden: the
        // round's frame, part A's fix round) and cut with the project's truncation class; its whole text in its title
        def shown(e: org.jsoup.nodes.Element) = { val c = e.clone(); c.select("[aria-hidden=true]").remove(); c.text }
        (Seq(review, stat, jurors, form).map(d => Option(label(d)).map(shown)) ===
          Seq(Some("Matching files"), Some("Statistics"), Some("Jurors and voting"), Some("File rules"))) and
          (Seq(review, stat, jurors, form).map(d => label(d).hasClass("wlx-truncate")).distinct === Seq(true)) and
          (review.selectFirst("#pages-menu > button").attr("title") === "Go to: Matching files") and
          // the browser's title the tab and the round
          (review.title === s"Matching files: round “$name”") and
          (stat.title === s"Statistics: round “$name”") and
          (jurors.title === s"Jurors and voting: round “$name”") and
          (form.title === s"File rules: round “$name”")
      }
    }
  }

  "a distributed round's review page" should {

    "say its files were given out, its statistics the header's tab, and of its edits keep only Edit source and filters" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val round = inReview(contest, "Open")
        TestRoundServices.roundService().distributeReviewed(round.getId, admin.id, jurors = Some(jurorIds))
        val r = round.getId
        val byAdmin = page(app, "admin@example.com", s"/admin/rounds/$r/files")
        val byOrganizer = page(app, "organizer@example.com", s"/admin/rounds/$r/files")
        // the deleted-on-Commons tab: the same head
        val deletedTab = page(app, "admin@example.com", s"/admin/rounds/$r/files?tab=deleted")
        foreach(Seq(byAdmin, byOrganizer, deletedTab)) { review =>
          (review.select("h1").asScala.map(h => h.id -> h.text).toSeq === Seq("round-header-name" -> "Round “Open”")) and
            (review.title === "Matching files: round “Open”") and
            (review.select("#round-header-menu [aria-current=page]").asScala.map(_.id).toSeq === Seq("round-header-tab-files")) and
            // the sentence stays, without a link of its own: the statistics are the header's tab; the page's help is the
            // frame's help line's alone, not again beside the sentence (part D of
            // docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md: one help mark)
            (text(review.selectFirst("#round-review-distributed.alert-success #round-review-state")) === DistributedText) and
            (review.select("#round-review-distributed a[data-help-topic=review]").size === 0) and
            (review.select("#round-frame a[data-help-topic=review]").asScala.map(_.parent.id).toSeq === Seq("round-tab-help")) and
            (review.select("#round-review-distributed a:not(.help-link)").size === 0) and
            // (and the top bar's Pages menu's Statistics, the round's own on its tabs: RoundMenuParitySpec)
            (review.select(s"a[href^='/roundstat/$r']").asScala.map(_.id).toSeq === Seq("menu-statistics", "round-header-tab-stat")) and
            // the notice first, under the header and the tab's help line (the round's frame, part A of
            // docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): the first of the tab's content
            (review.selectFirst("#round-header").nextElementSibling().id === "round-tab-help") and
            (review.selectFirst("#round-frame > .wlx-round-content #round-review").child(0).id === "round-review-distributed") and
            (review.select("#round-review-state").size === 1) and
            // the round form linked by the header's File rules tab only (an organizer's is Round info)
            (review.select("a[href$='/rules']:not(#round-header-tab-rules), a[href*='/rules?']:not(#round-header-tab-rules), #round-next-step, #round-review-distribute-link").size === 0)
        } and
          // no "Edit source and filters…" of its own: File rules' Which files is the round's tab (D2, 2026-12-09)
          (byAdmin.select("a#round-review-source-edit, a[href*='#round-rules-files']").size === 0) and
          (byOrganizer.select("a#round-review-source-edit").size === 0)
      }
    }

    "be the same for a round never held in review" in {
      testDbApp { implicit app =>
        val contest = setUp()
        // distributed at its creation (no review step)
        val created = TestRoundServices.roundService().submit(
          Round(None, 0, Some("Direct"), contest.getId, active = true), jurorIds, None, review = false).round
        val r = created.getId
        val review = page(app, "admin@example.com", s"/admin/rounds/$r/files")
        (Round.findById(r).get.distributing must beFalse) and
          (review.select("h1").asScala.map(_.text).toSeq === Seq("Round “Direct”")) and
          (text(review.selectFirst("#round-review-distributed #round-review-state")) === DistributedText) and
          (review.select(s"a[href^='/roundstat/$r']").asScala.map(_.id).toSeq === Seq("menu-statistics", "round-header-tab-stat")) and
          (review.select("a[href$='/rules'], a[href*='/rules?']").asScala.map(_.id).toSeq === Seq("round-header-tab-rules"))
      }
    }
  }

  "a round in review" should {

    "keep its review page under the header: step 2, File rules its tab, Next: jurors and voting, no given-out notice" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val round = inReview(contest, "Semi")
        val review = page(app, "admin@example.com", s"/admin/rounds/${round.getId}/files")
        (review.select("h1").asScala.map(_.text).toSeq === Seq("Round “Semi”")) and
          // being set up: the form is the header's step 1, File rules, which comes back here (design D, step 3)
          (review.select("a[href$='/rules'], a[href*='/rules?']").asScala.map(a => a.id -> a.attr("href")).toSeq ===
            Seq("round-header-tab-rules" -> s"/admin/rounds/${round.getId}/rules")) and
          (text(review.selectFirst("#round-header + #round-tab-help")) === "Check the matching files, then go on to the jurors") and
          (review.select("#round-review-distribute-link").size === 1) and
          (review.select("#round-review-distributed").size === 0) and
          // the contest's Import and Authors buttons on a line of their own, under the header and its help line, above
          // the page's tabs of files (not between the tabs and the files)
          (review.select("#round-review > #round-review-contest-links #import-files").size === 1) and
          (review.select("#round-review > #round-review-contest-links ~ #round-review-tabs").size === 1) and
          (review.select("#round-review-tabs ~ #round-review-contest-links, #round-review-tabs ~ * #round-review-contest-links").size === 0)
      }
    }
  }

  "the notice's text" should {

    "say each count by its plural form" in {
      testDbApp { implicit app =>
        val api = app.injector.instanceOf[play.api.i18n.MessagesApi]
        def notice(lang: String, files: Long, jurors: Int) =
          DistributedNotice(db.scalikejdbc.Round(None, 3, None, contestId = 1L), files, jurors).text(api.preferred(Seq(play.api.i18n.Lang(lang))))
        (notice("en", 1, 1) === "Round 3: 1 file given out to 1 juror.") and
          (notice("en", 120, 5) === "Round 3: 120 files given out to 5 jurors.") and
          (notice("ru", 21, 1) === "Раунд 3: роздано 21 файл 1 члену жюри.") and
          (notice("ru", 22, 5) === "Раунд 3: роздано 22 файла 5 членам жюри.") and
          (notice("uk", 25, 2) === "Раунд 3: роздано 25 файлів 2 членам журі.") and
          (notice("fr", 1, 2) === "Tour 3 : 1 fichier distribué à 2 jurés.")
      }
    }
  }
}
