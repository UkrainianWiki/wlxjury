package controllers
package round.edit

import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, Image}
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}
import play.api.Application
import play.api.libs.json.Json
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import services.TestRoundServices
import services.distribution.RoundDistributionHandler
import testkit.{AppDbSpec, RoundFormSource}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** A round set up in numbered steps (UI-path plan §4 step 1, the maintainer's decision of
  * 2026-11-25): 1 "Which files" (the round form) → 2 "Check the files" (the review page)
  * → 3 "Jurors" (the jurors form) → open to jurors.
  *  - the new-round form is step 1, the first of the header's three numbered tabs, with one button, "Save and find
  *    matching files", and its help;
  *  - the save lands on step 2 saying "Round N is saved. Step 2 of 3: …", the header's numbered tabs there, its
  *    heading "N files match (the contest has M)" by N's plural form, "Next: jurors and voting" its
  *    main action (RoundSetupWizardSpec: what each step's page has);
  *  - while its files are being matched, that action is disabled with its reason, step 3 isn't
  *    linked, and Distribute is refused (offered == allowed);
  *  - step 3's page has the header too, its tab current; the round form of a round being set up has the round's
  *    header (design D, step 3), whose state says its step and whose numbered tabs are the steps; the conflicts
  *    page the one-line state and a link to the current step (for an organizer the review page only, no action); round statistics the round's
  *    header (design D, step 3): its state, and the steps as the menu's numbered tabs;
  *  - an open round has none of it, and its edit save is confirmed on the Rounds page;
  *  - a juror sees none of these pages; nothing calls the round "created" or "ready";
  *  - a round whose job opens it by itself when done, and a creation that failed, was cancelled or
  *    didn't finish, are not "being set up": no step, as the Rounds page shows them.
  */
class RoundSetupStepsSpec extends AppDbSpec {

  /** A contest with 8 files in its category (1-4 small, 5-8 large), two jurors, an organizer and
    * an admin.
    */
  private def setUp(): ContestJury = {
    val contest = contestDao.create(None, "WLM", 2026, "Ukraine")
    TestDb.setSource(contest.getId, Some("Category:WLM images"))
    val imgs = (1L to 8L).map(i =>
      if (i <= 4) Image(i, s"File:Image$i.jpg", None, None, 1000, 800, Some(s"80-361-000$i"))
      else Image(i, s"File:Image$i.jpg", None, None, 3000, 2000, Some(s"80-361-000$i")))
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

  /** A round held in review, its files matched (its fill runs inline), no juror. */
  private def inReview(contest: ContestJury, name: String = "Semi", monuments: Option[String] = None): Round = {
    val r = Round(None, 0, Some(name), contest.getId, active = true, monuments = monuments)
    roundDao.findById(TestRoundServices.roundService().submit(r, Nil, None, review = true).round.getId).get
  }

  /** A round open to its jurors: held in review, then distributed to both jurors. */
  private def open(contest: ContestJury): Round = {
    val r = inReview(contest, "Open")
    TestRoundServices.roundService().distributeReviewed(r.getId, admin.id, jurors = Some(jurorIds))
    roundDao.findById(r.getId).get
  }

  /** A re-apply of `r`'s filters running (its files being matched again), never run here. */
  private def matching(contest: ContestJury, r: Round): Long =
    scalikejdbc.DB.autoCommit { implicit s =>
      services.jobs.JobJdbc.insert(services.jobs.NewJob(RoundDistributionHandler.Kind, contest.id,
        Some(RoundDistributionHandler.SubjectType), r.id, Some(RoundDistributionHandler.dedupeKey(r.getId)),
        params = Json.obj("mode" -> RoundDistributionHandler.Mode.Fill, "fromReview" -> true, "reapply" -> true)),
        owner = Some("spec"))
    }

  /** A distribution job of `r` with `params`, ended with `status` (failed, cancelled), never run here. */
  private def endedJob(contest: ContestJury, r: Round, status: String, params: (String, Json.JsValueWrapper)*): Long =
    scalikejdbc.DB.autoCommit { implicit s =>
      val id = services.jobs.JobJdbc.insert(services.jobs.NewJob(RoundDistributionHandler.Kind, contest.id,
        Some(RoundDistributionHandler.SubjectType), r.id, Some(RoundDistributionHandler.dedupeKey(r.getId)),
        params = Json.obj(params: _*)), owner = None)
      scalikejdbc.SQL("UPDATE job SET status = ? WHERE id = ?").bind(status, id).update()
      id
    }

  private val Reapply: Seq[(String, Json.JsValueWrapper)] = Seq("mode" -> RoundDistributionHandler.Mode.Fill,
    "fromReview" -> true, "reapply" -> true)

  private def request(method: String, email: String, path: String, body: Seq[(String, String)] = Nil) =
    FakeRequest(method, path).withFormUrlEncodedBody(RoundFormSource.withSource(body): _*).withSession(Secured.UserName -> email).withCSRFToken

  private def get(app: Application, email: String, path: String): Future[Result] =
    route(app, request(GET, email, path)).get

  private def page(app: Application, email: String, path: String): Document =
    Jsoup.parse(contentAsString(get(app, email, path)))

  private def newRound(contest: ContestJury, extra: (String, String)*): Seq[(String, String)] = {
    val base = Seq("number" -> "0", "name" -> "Final", "contest" -> contest.getId.toString, "roles" -> "jury",
      "rates" -> "1", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all",
      "submitToken" -> java.util.UUID.randomUUID().toString)
    base.filterNot(f => extra.exists(_._1 == f._1)) ++ extra
  }

  /** The round header's numbered tabs (design D, step 3): (step, current, done, linked to). */
  private def menuSteps(doc: Document): Seq[(String, Boolean, Boolean, Option[String])] =
    doc.select("#round-header-menu li[data-step]").asScala.toSeq.map { li =>
      (li.attr("data-step"), li.select("[aria-current=step]").size == 1, li.hasClass("wlx-setup-done"),
        Option(li.selectFirst("a")).map(_.attr("href")))
    }

  /** Its words as shown, without a help link's hidden words (views.HelpLinksCheck). */
  private def text(e: Element): String = views.HelpLinksCheck.visibleText(e)

  /** "created" or "ready" as a word: a round being set up is neither until it opens to jurors. */
  private val CreatedOrReady = "(?i).*\\b(created|ready)\\b.*"

  "the new-round form" should {

    "be step 1, with one button, \"Save and find matching files\", and its help" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val form = page(app, "admin@example.com", s"/admin/rounds/new?contestId=${contest.getId}")
        // the round's header (design D, step 3): its three steps, the first current, none a link (no round yet)
        (form.select("#round-setup-steps").size === 0) and
          (menuSteps(form) === Seq(("1", true, false, None), ("2", false, false, None), ("3", false, false, None))) and
          (form.select("#round-header-menu li[data-tab]").asScala.map(text).toSeq === Seq("1 File rules",
            "2 Matching files", "3 Jurors and voting")) and
          (text(form.selectFirst("#round-header + #round-tab-help")) === "Which files this round takes") and
          (form.select("#round-form button[type=submit]").asScala.map(_.text).toSeq === Seq("Save and find matching files")) and
          (text(form.selectFirst("#round-form-next-help")) === "The tool picks the contest's files that match these " +
            "settings, for you to check. This can take a few minutes.")
      }
    }
  }

  "a saved new round" should {

    "land on step 2, saying so, under the round's header with its numbered tabs and help line, Distribute as its main action" in {
      testDbApp { implicit app =>
        val contest = setUp()
        // two monuments: 2 of the contest's 8 files
        val saved = route(app, request(POST, "admin@example.com", "/admin/rounds/save",
          newRound(contest, "monumentIds" -> "80-361-0001, 80-361-0002"))).get
        status(saved)
        val round = Round.findByContest(contest.getId).head
        val review = Jsoup.parse(contentAsString(route(app, FakeRequest(GET, redirectLocation(saved).getOrElse(""))
          .withSession(Secured.UserName -> "admin@example.com").withFlash(flash(saved).data.toSeq: _*).withCSRFToken).get))
        val r = round.getId
        val main = review.selectFirst("#round-next-step a.btn-primary")
        (status(saved) === SEE_OTHER) and (redirectLocation(saved) must beSome(s"/admin/rounds/$r/files")) and
          (text(review.selectFirst("#flash-success")) ===
            // the round by its name in quotes, as its heading names it (views.RoundLabel)
            "Round “Final” is saved. Step 2 of 3: its matching files are being found. Check them, then choose jurors.") and
          // the header's numbered tabs (design D, step 3): step 1's form comes back here (round flow plan D1), step 2
          // the page itself, as text; no step bar of the page's own, no "Open to jurors" step
          (menuSteps(review) === Seq(("1", false, true, Some(s"/admin/rounds/$r/rules")),
            ("2", true, true, None), ("3", false, false, Some(s"/admin/rounds/$r/jurors")))) and
          (review.select(".wlx-setup-steps").size === 1) and
          (review.select("h1").asScala.map(_.text).toSeq === Seq("Round “Final”")) and
          (review.title === "Matching files: round “Final”") and
          (text(review.selectFirst("#round-header + #round-tab-help")) === "Check the matching files, then go on to the jurors") and
          (review.select("#round-tab-help a[data-help-topic=review]").size === 1) and
          (review.select("#round-review-match").first().tagName === "h2") and
          (text(review.selectFirst("#round-review-match")) === "2 files match (the contest has 8)") and
          (text(review.selectFirst("#round-next-step-text")) ===
            "Jurors can’t see this round yet. When the files look right, choose jurors and distribute to them.") and
          (text(main) === "Next: jurors and voting") and (main.attr("href") === s"/admin/rounds/$r/jurors") and
          (text(review.selectFirst("#round-review")) must not(beMatching(CreatedOrReady)))
      }
    }
  }

  "a round whose files are being matched" should {

    "show the step-3 action disabled with its reason, not link step 3, and refuse Distribute" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val round = inReview(contest)
        matching(contest, round)
        val r = round.getId
        val review = page(app, "admin@example.com", s"/admin/rounds/$r/files")
        val jurors = page(app, "admin@example.com", s"/admin/rounds/$r/jurors")
        val list = page(app, "admin@example.com", s"/admin/rounds?contestId=${contest.getId}")
        val refused = route(app, request(POST, "admin@example.com", s"/admin/rounds/$r/distribute",
          Seq("jurorsShown" -> "true", "jurors[0]" -> jurorIds.head.toString, "distribution" -> "0"))).get
        (review.select("#round-next-step").attr("data-state") === "matching") and
          (review.select("button#round-next-distribute[disabled]").size === 1) and
          (review.select("a.round-next-distribute").size === 0) and
          (text(review.selectFirst("#round-next-distribute-reason")) === "Its matching files are still being found.") and
          (menuSteps(review).find(_._1 == "3").flatMap(_._4) must beNone) and
          (review.select("#round-header-menu [aria-current=step]").asScala.map(_.id).toSeq === Seq("round-header-tab-files")) and
          (review.select("#round-review-match").size === 0) and
          // Jurors and voting under the header (design D, step 3): its h1 the round, its title the tab's; its own tab
          // current, step 2 linked
          (jurors.select("h1").asScala.map(_.text).toSeq === Seq("Round “Semi”")) and
          (jurors.title === "Jurors and voting: round “Semi”") and
          (jurors.select("#round-header-menu [aria-current=step]").asScala.map(_.id).toSeq === Seq("round-header-tab-jurors")) and
          (jurors.select(".wlx-setup-steps").size === 1) and
          (menuSteps(jurors).find(_._1 == "2").flatMap(_._4) must beSome(s"/admin/rounds/$r/files")) and
          (text(list.selectFirst(s"tr[data-round=$r] .wlx-round-start-state")) === "Step 2 of 3: check the files") and
          (list.select(s"tr[data-round=$r] a.round-start-distribute").size === 0) and
          // its files not checked: "Jurors and voting" in its row's menu is text with its reason, not a link (design D,
          // step 6), and its name leads to Matching files
          (list.select(s"tr[data-round=$r] .round-tabs-menu li[data-tab=jurors] a").size === 0) and
          (list.select(s"tr[data-round=$r] .round-tabs-menu li[data-tab=jurors] .round-tab-why").text ===
            "(Open once the round’s files are found and checked)") and
          (list.select(s"tr[data-round=$r] a.round-name-link").attr("href") === s"/admin/rounds/$r/files") and
          (status(refused) === SEE_OTHER) and (flash(refused).get("error") must beSome) and
          (Round.findById(r).get.inReview must beTrue) and (RoundUser.byRoundId(r) must beEmpty)
      }
    }
  }

  "a round being set up" should {

    "show the header's state and numbered tabs on Edit round, File rules current; its state and step link on conflicts; on statistics the header's state and tabs" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val round = inReview(contest)
        val r = round.getId
        val edit = page(app, "admin@example.com", s"/admin/rounds/$r/rules")
        val stat = page(app, "admin@example.com", s"/roundstat/$r")
        val conflicts = page(app, "admin@example.com", s"/admin/rounds/$r/files?tab=dq")
        // the form: the header (design D, step 3), File rules its current step, the steps behind the round done; its
        // state the header's, no step bar and no other line stating a step
        (edit.select("#round-setup-steps, #round-setup-state, #round-next-step").size === 0) and
          (menuSteps(edit).map { case (n, current, done, to) => (n, current, done, to.map(_.takeWhile(_ != '?'))) } ===
            // the current step text, not a link to the form itself (design D, step 3)
            Seq(("1", true, true, None), ("2", false, true, Some(s"/admin/rounds/$r/files")),
              ("3", false, false, Some(s"/admin/rounds/$r/jurors")))) and
          (text(edit.selectFirst("#round-header-state")) === "Setting up – step 3 of 3: choose jurors") and
          // one link per target on the form: the files and the jurors form are its tabs
          (edit.select(s"a[href='/admin/rounds/$r/files']").asScala.map(_.id).toSeq === Seq("round-header-tab-files")) and
          // the statistics: the header's state (design D, step 3), no setup line of the page's own
          (text(stat.selectFirst("#round-header-state")) === "Setting up – step 3 of 3: choose jurors") and
          (stat.select("#round-setup-state, #round-setup-state-link, #round-stat-jurors").size === 0) and
          // the steps as the menu's numbered tabs, the first two done; Statistics the current tab, unnumbered
          (stat.select("#round-header-menu li[data-step]").asScala.map(li => (li.attr("data-step"), li.hasClass("wlx-setup-done"))).toSeq ===
            Seq(("1", true), ("2", true), ("3", false))) and
          (stat.select("#round-header-menu [aria-current=page]").asScala.map(_.id).toSeq === Seq("round-header-tab-stat")) and
          // one link per target: the jurors form and the files are the header's tabs, nothing else links them
          (stat.select(s"a[href='/admin/rounds/$r/jurors']").asScala.map(_.id).toSeq === Seq("round-header-tab-jurors")) and
          (stat.select(s"a[href='/admin/rounds/$r/files']").asScala.map(_.id).toSeq === Seq("round-header-tab-files")) and
          // the line that says it has no votes yet (2026-12-02) stays, without its link
          (text(stat.selectFirst("#round-not-distributed")) === "Not distributed to its jurors yet, so it has no votes.") and
          (stat.select("#round-not-distributed a").size === 0) and
          // no Start before it is given out (RoundHeader.StartStopPhases)
          (stat.select("#round-header-start-stop").size === 0) and
          // Disqualified files: the header's state and its tabs (design D, step 3, part 2), no setup line of its own;
          // the next step, Jurors and voting, is the header's tab
          (text(conflicts.selectFirst("#round-header-state")) === "Setting up – step 3 of 3: choose jurors") and
          (conflicts.select("#round-setup-state, #round-setup-state-link").size === 0) and
          (conflicts.select("a#round-header-tab-jurors").attr("href") === s"/admin/rounds/$r/jurors")
      }
    }

    "show its organizer the state and the review page, no action and no step links; refuse its jurors every page" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val round = inReview(contest)
        val r = round.getId
        val review = page(app, "organizer@example.com", s"/admin/rounds/$r/files")
        val stat = page(app, "organizer@example.com", s"/roundstat/$r")
        val conflicts = page(app, "organizer@example.com", s"/admin/rounds/$r/files?tab=dq")
        // the review page's header: File rules (Round info) and its own step, and step 3 as text with the reason that the
        // contest's admins choose the jurors (question B8 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md)
        (menuSteps(review) === Seq(("1", false, true, Some(s"/admin/rounds/$r/rules")), ("2", true, true, None),
          ("3", false, false, None))) and
        (review.select("#round-header-tab-jurors").first.tagName must_!= "a") and
        (text(review.selectFirst("#round-header-menu")) must contain("Jurors and voting")) and
        (review.select("#round-header-menu .wlx-round-header-menu-why").text === "(The contest’s admins choose the jurors)") and
          (review.select(".round-next-distribute").size === 0) and
          // the statistics: the header's state, its tabs File rules (Round info), Matching files, step 3 as text and
          // Statistics
          (text(stat.selectFirst("#round-header-state")) === "Setting up – step 3 of 3: choose jurors") and
          (stat.select("#round-header-menu [id^=round-header-tab-]").asScala.map(_.id).toSeq ===
            Seq("round-header-tab-rules", "round-header-tab-files", "round-header-tab-jurors", "round-header-tab-stat")) and
          (stat.select("a#round-header-tab-jurors").size === 0) and
          (stat.select("#round-header-tab-rules").attr("href") === s"/admin/rounds/$r/rules") and
          (stat.select("#round-header-tab-files").attr("href") === s"/admin/rounds/$r/files") and
          (stat.select(s"a[href='/admin/rounds/$r/jurors']").size === 0) and
          (stat.select("#round-setup-state, #round-header-start-stop").size === 0) and
          (conflicts.select("#round-setup-state, #round-setup-state-link").size === 0) and
          // Matching files' own page since design D's step 4: its tab current (its step), as text
          (conflicts.select("span#round-header-tab-files[aria-current]").size === 1) and
          (status(get(app, "organizer@example.com", s"/admin/rounds/$r/jurors")) === FORBIDDEN) and
          // File rules: Round info's content for an organizer (design D, step 5), no form
          (status(get(app, "organizer@example.com", s"/admin/rounds/$r/rules")) === OK) and
          (page(app, "organizer@example.com", s"/admin/rounds/$r/rules").select("form#round-form").size === 0) and
          foreach(Seq(s"/admin/rounds/$r/files", s"/admin/rounds/$r/jurors", s"/roundstat/$r",
            s"/admin/rounds/$r/rules", s"/admin/rounds?contestId=${contest.getId}")) { path =>
            status(get(app, "juror1@example.com", path)) aka path must_== FORBIDDEN
          }
      }
    }

    "with no file matched, stay at step 2 everywhere, Distribute disabled" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val round = inReview(contest, "None", monuments = Some("99-999-9999"))
        val r = round.getId
        val review = page(app, "admin@example.com", s"/admin/rounds/$r/files")
        val stat = page(app, "admin@example.com", s"/roundstat/$r")
        val list = page(app, "admin@example.com", s"/admin/rounds?contestId=${contest.getId}")
        (text(review.selectFirst("#round-review-match")) === "0 files match (the contest has 8)") and
          (review.select("button#round-next-distribute[disabled]").size === 1) and
          (text(stat.selectFirst("#round-header-state")) === "Setting up – step 2 of 3: check the files") and
          (stat.select("#round-setup-state").size === 0) and
          // nothing to do on Jurors and voting yet: its tab is text with its reason, no link to it
          (stat.select("#round-header-tab-jurors").first.tagName === "span") and
          (stat.select(s"a[href='/admin/rounds/$r/jurors'], #round-stat-jurors").size === 0) and
          (list.select(s"tr[data-round=$r] a.round-start-check-files").attr("href") === s"/admin/rounds/$r/files")
      }
    }
  }

  "a round not set up step by step" should {

    "have no setup step: a job that opens it when done, a creation failed, cancelled or unfinished" in {
      val round = Round(Some(1L), 1, Some("R"), 1L, distributing = true, status = Some(Round.Status.Draft))
      def job(status: String, params: (String, play.api.libs.json.Json.JsValueWrapper)*) =
        services.jobs.Job(1L, RoundDistributionHandler.Kind, Some(1L), Some("round"), Some(1L), None, status,
          Json.obj(params: _*), Json.obj(), None, None, None, None, 0, None, None, java.time.Instant.now(), None, None,
          None, None)
      val fill: (String, Json.JsValueWrapper) = "mode" -> RoundDistributionHandler.Mode.Fill
      // a creation's fill that queues the distribute ("Distribute new files" reinstating an old creation, its Retry)
      val opensItself = job("running", fill, "distributeAfter" -> true)
      // a one-pass job from before P3 (no mode)
      val onePass = job("running")
      val cancelled = round.copy(status = Some(Round.Status.Cancelled))
      (RoundNextStep.of(round, Some(opensItself), 5) must beNone) and
        (services.distribution.RoundStartBlock.of(round, Some(opensItself)) must
          beSome(services.distribution.RoundStartBlock.Distributing: services.distribution.RoundStartBlock)) and
        (RoundNextStep.of(round, Some(onePass), 5) must beNone) and
        // a held fill running: matching, as the Rounds page's "selecting"
        (RoundNextStep.of(round, Some(job("running", fill, "distributeAfter" -> false)), 0).map(_.state) must
          beSome(RoundNextStep.Matching: RoundNextStep.State)) and
        (services.distribution.RoundStartBlock.of(round, Some(job("running", fill, "distributeAfter" -> false))) must
          beSome(services.distribution.RoundStartBlock.Selecting: services.distribution.RoundStartBlock)) and
        // no job running: failed, cancelled, unfinished (no job at all)
        (RoundNextStep.of(round, Some(job("failed", fill)), 5) must beNone) and
        (RoundNextStep.of(cancelled, Some(job("cancelled", fill)), 5) must beNone) and
        (RoundNextStep.of(round, None, 5) must beNone)
    }

    "show no setup state on its statistics while a job distributes it, as the Rounds page" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val round = roundDao.create(Round(None, 1, Some("Legacy"), contest.getId, active = false,
          distributing = true, status = Some(Round.Status.Draft)))
        scalikejdbc.DB.autoCommit { implicit s =>
          services.jobs.JobJdbc.insert(services.jobs.NewJob(RoundDistributionHandler.Kind, contest.id,
            Some(RoundDistributionHandler.SubjectType), round.id, Some(RoundDistributionHandler.dedupeKey(round.getId)),
            params = Json.obj("mode" -> RoundDistributionHandler.Mode.Fill, "distributeAfter" -> true)), owner = Some("spec"))
        }
        val r = round.getId
        val stat = page(app, "admin@example.com", s"/roundstat/$r")
        val edit = page(app, "admin@example.com", s"/admin/rounds/$r/rules")
        val list = page(app, "admin@example.com", s"/admin/rounds?contestId=${contest.getId}")
        (stat.select("#round-setup-state").size === 0) and
          // being created by a job: the header's tabs are no numbered steps
          (stat.select("#round-header-menu").size === 1) and (stat.select("#round-header-menu [data-step]").size === 0) and
          (edit.select("#round-setup-steps, #round-setup-state").size === 0) and
          (edit.select("#round-header-menu").size === 1) and (edit.select("#round-header-menu [data-step]").size === 0) and
          (list.select(s"tr[data-round=$r] .wlx-round-start-state").attr("data-state") === "distributing")
      }
    }
  }

  "a round's state" should {

    "be the same on the Rounds page (shorter there), Edit round, statistics and Matching files' Disqualified tab, with the same action" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val failedReapply = inReview(contest, "Failed re-apply")
        endedJob(contest, failedReapply, "failed", Reapply: _*)
        val cancelledReapply = inReview(contest, "Cancelled re-apply")
        endedJob(contest, cancelledReapply, "cancelled", Reapply: _*)
        val failedDistribute = inReview(contest, "Failed distribute")
        endedJob(contest, failedDistribute, "failed", "mode" -> RoundDistributionHandler.Mode.Distribute)
        val list = page(app, "admin@example.com", s"/admin/rounds?contestId=${contest.getId}")
        def listed(r: Round) = text(list.selectFirst(s"tr[data-round=${r.getId}] .wlx-round-start-state"))
        // the Rounds page's Active column says it shorter, its other columns telling that it is a round (2026-12-02)
        val expected = Seq(
          (failedReapply, "Setting up – step 2 of 3: re-applying its filters failed", "Step 2 of 3: re-applying its filters failed"),
          (cancelledReapply, "Setting up – step 2 of 3: re-applying its filters was cancelled",
            "Step 2 of 3: re-applying its filters was cancelled"),
          (failedDistribute, "Setting up – step 3 of 3: choose jurors", "Step 3 of 3: choose jurors"))
        foreach(expected) { case (r, state, short) =>
          val id = r.getId
          val stat = page(app, "admin@example.com", s"/roundstat/$id")
          val review = page(app, "admin@example.com", s"/admin/rounds/$id/files")
          val reapply = r.getId != failedDistribute.getId
          (listed(r) === short) and
            // Edit round: the header's state (design D, step 3)
            (text(page(app, "admin@example.com", s"/admin/rounds/$id/rules")
              .selectFirst("#round-header-state")) === state) and
            // the statistics: the header's state; the current step is its tab (design D, step 3)
            (text(stat.selectFirst("#round-header-state")) === state) and
            // Disqualified files, now Matching files' Disqualified tab: the header's state (design D, step 3, part 2; step 4)
            (text(page(app, "admin@example.com", s"/admin/rounds/$id/files?tab=dq").selectFirst("#round-header-state")) === state) and
            (stat.select(if (reapply) "#round-header-tab-rules" else "#round-header-tab-jurors").attr("href") must contain(
              if (reapply) s"/admin/rounds/$id/rules" else s"/admin/rounds/$id/jurors")) and
            // after a re-apply that did not finish, Jurors and voting is no link yet
            (stat.select("a#round-header-tab-jurors").size === (if (reapply) 0 else 1)) and
            // Distribute: disabled with its reason after a re-apply that didn't finish, offered after a failed distribute
            (review.select("button#round-next-distribute[disabled]").size === (if (reapply) 1 else 0)) and
            (review.select("a#round-review-distribute-link").size === (if (reapply) 0 else 1))
        } and {
          // offered == allowed: the failed distribute's Distribute distributes it again; a failed re-apply's is refused
          def post(r: Round) = route(app, request(POST, "admin@example.com", s"/admin/rounds/${r.getId}/distribute",
            Seq("jurorsShown" -> "true", "jurors[0]" -> jurorIds.head.toString, "distribution" -> "0"))).get
          val refused = post(failedReapply)
          val again = post(failedDistribute)
          (flash(refused).get("error") must beSome(contain("re-apply"))) and
            // distributed again (its job runs inline): on to its statistics (the maintainer's decision of 2026-12-01)
            (redirectLocation(again) must beSome(beMatching(s"/roundstat/${failedDistribute.getId}[?]distributed=[0-9]+"))) and
            (flash(again).get("error") must beNone)
        }
      }
    }

    "say a creation that failed, didn't finish or opens the round by itself on its review page and jurors form as the Rounds page" in {
      testDbApp { implicit app =>
        val contest = setUp()
        def draft(name: String) = roundDao.create(Round(None, 0, Some(name), contest.getId, active = false,
          distributing = true, status = Some(Round.Status.Draft)))
        val failed = draft("Failed")
        endedJob(contest, failed, "failed", "mode" -> RoundDistributionHandler.Mode.Fill, "distributeAfter" -> false)
        val unfinished = draft("Unfinished")
        val opensItself = draft("Opens itself")
        scalikejdbc.DB.autoCommit { implicit s =>
          services.jobs.JobJdbc.insert(services.jobs.NewJob(RoundDistributionHandler.Kind, contest.id,
            Some(RoundDistributionHandler.SubjectType), opensItself.id, Some(RoundDistributionHandler.dedupeKey(opensItself.getId)),
            params = Json.obj("mode" -> RoundDistributionHandler.Mode.Fill, "distributeAfter" -> true)), owner = Some("spec"))
        }
        val list = page(app, "admin@example.com", s"/admin/rounds?contestId=${contest.getId}")
        def listed(r: Round) = text(list.selectFirst(s"tr[data-round=${r.getId}] .wlx-round-start-state"))
        def review(r: Round) = text(page(app, "admin@example.com", s"/admin/rounds/${r.getId}/files").selectFirst("#round-review-state"))
        def jurors(r: Round) = page(app, "admin@example.com", s"/admin/rounds/${r.getId}/jurors")
        (review(failed) === listed(failed)) and (listed(failed) === "Not started – its distribution failed") and
          (review(unfinished) === listed(unfinished)) and
          (review(opensItself) ===
            "The files are being distributed to the jurors. The round opens to them when it has finished.") and
          (text(jurors(failed).selectFirst("#round-jurors-state")) === listed(failed)) and
          (text(jurors(unfinished).selectFirst("#round-jurors-state")) === listed(unfinished)) and
          (jurors(unfinished).select("#round-jurors-filling, meta[http-equiv=refresh]").size === 0) and
          (jurors(opensItself).select("#round-jurors-filling").size === 0) and
          (jurors(opensItself).select("#round-jurors-not-in-review").size === 1)
      }
    }
  }

  "the review page while its files are searched [2026-12-02]" should {

    "show no files of before, nor their pager, only that the search runs" in {
      testDbApp { implicit app =>
        val contest = setUp()
        def draft(name: String) = roundDao.create(Round(None, 0, Some(name), contest.getId, active = false,
          distributing = true, status = Some(Round.Status.Draft)))
        val searching = draft("Searching")
        scalikejdbc.DB.autoCommit { implicit s =>
          services.jobs.JobJdbc.insert(services.jobs.NewJob(RoundDistributionHandler.Kind, contest.id,
            Some(RoundDistributionHandler.SubjectType), searching.id, Some(RoundDistributionHandler.dedupeKey(searching.getId)),
            params = Json.obj("mode" -> RoundDistributionHandler.Mode.Fill, "distributeAfter" -> false)), owner = Some("spec"))
        }
        val idle = draft("Idle")
        val busy = page(app, "admin@example.com", s"/admin/rounds/${searching.getId}/files")
        val quiet = page(app, "admin@example.com", s"/admin/rounds/${idle.getId}/files")
        (busy.select("#round-review-searching[role=status]").size === 1) and (busy.select("#gallery").size === 0) and
          (quiet.select("#round-review-searching").size === 0) and (quiet.select("#gallery").size === 1) and
          // nor the files' CSV, which would hold its header only; nor for a round with no files yet
          (busy.select("#round-review-entries").size === 0) and (quiet.select("#round-review-entries").size === 0) and
          // and the export itself, asked for by its URL (an old link), refused until the search ends
          (status(get(app, "admin@example.com", s"/admin/rounds/${searching.getId}/entries")) === CONFLICT)
      }
    }
  }

  "the matching files' heading" should {

    "say N by its plural form, true also when N exceeds the contest's files" in {
      testDbApp { implicit app =>
        val api = app.injector.instanceOf[play.api.i18n.MessagesApi]
        def heading(lang: String, n: Int, m: Long) = {
          val messages = api.preferred(Seq(play.api.i18n.Lang(lang)))
          messages(s"round.review.match.${views.Plural.form(n, lang)}", n, m)
        }
        (heading("en", 1, 40) === "1 file matches (the contest has 40)") and
          (heading("en", 45, 40) === "45 files match (the contest has 40)") and
          (heading("ru", 1, 40) === "Подходит 1 файл (всего в конкурсе 40)") and
          (heading("ru", 22, 40) === "Подходят 22 файла (всего в конкурсе 40)") and
          (heading("ru", 45, 40) === "Подходят 45 файлов (всего в конкурсе 40)") and
          (heading("uk", 21, 40) === "Відповідає 21 файл (усього в конкурсі 40)") and
          (heading("fr", 1, 40) === "1 fichier correspond (le concours en a 40)")
      }
    }
  }

  "an open round" should {

    "show no setup step anywhere, keep Start/Stop, and have its edit save confirmed on its File rules [design D, step 5]" in {
      testDbApp { implicit app =>
        val contest = setUp()
        val round = open(contest)
        val r = round.getId
        val edit = page(app, "admin@example.com", s"/admin/rounds/$r/rules")
        val stat = page(app, "admin@example.com", s"/roundstat/$r")
        val review = page(app, "admin@example.com", s"/admin/rounds/$r/files")
        val saved = route(app, request(POST, "admin@example.com", "/admin/rounds/save",
          Seq("id" -> r.toString, "number" -> round.number.toString, "name" -> "Renamed", "contest" -> contest.getId.toString,
            "roles" -> "jury", "distribution" -> "0", "rates" -> round.rates.id.toString, "minMpx" -> "No",
            "minSize" -> "No", "mediaType" -> "all"))).get
        // the save lands on its File rules with its message (design D, step 5); the Rounds page's row read apart
        val landed = Jsoup.parse(contentAsString(route(app, FakeRequest(GET, redirectLocation(saved).getOrElse(""))
          .withSession(Secured.UserName -> "admin@example.com").withFlash(flash(saved).data.toSeq: _*).withCSRFToken).get))
        val list = page(app, "admin@example.com", s"/admin/rounds?contestId=${contest.getId}")
        (round.active must beTrue) and (round.distributing must beFalse) and
          (edit.select("#round-setup-steps, #round-setup-state, #round-next-step").size === 0) and
          // the form's header: its state, File rules current and no numbered tab
          (text(edit.selectFirst("#round-header-state")) === "Active") and
          (edit.select("#round-header-menu [aria-current=page]").asScala.map(_.id).toSeq === Seq("round-header-tab-rules")) and
          (edit.select("#round-header-menu [data-step]").size === 0) and
          (stat.select("#round-setup-state").size === 0) and
          (review.select("#round-header-menu").size === 1) and (review.select("#round-header-menu [data-step]").size === 0) and
          (review.select("h1").asScala.map(_.text).toSeq === Seq("Round “Open”")) and
          (review.select("#round-review-distributed a[data-help-topic=review]").size === 0) and
          (review.select("#round-frame a[data-help-topic=review]").asScala.map(_.parent.id).toSeq === Seq("round-tab-help")) and
          (status(saved) === SEE_OTHER) and
          (redirectLocation(saved) must beSome(s"/admin/rounds/$r/rules")) and
          (text(landed.selectFirst("#flash-success")) === "Round “Renamed” is saved.") and
          (list.select(s"#set-active-form-$r").size === 1) and
          (list.select(s"tr[data-round=$r] .wlx-round-start-state").size === 0) and
          // given out: "Jurors and voting" in the row's menu (design D, step 6) and the statistics' header's tab, the
          // round's jury page; no "Next" step to it; the header's state and Stop; the name to the statistics
          (list.select(s"tr[data-round=$r] .round-tabs-menu li[data-tab=jurors] > a").attr("href") === s"/admin/rounds/$r/jurors") and
          (list.select(s"tr[data-round=$r] a.round-name-link").attr("href") === s"/roundstat/$r") and
          (list.select(s"tr[data-round=$r] a.round-start-distribute").size === 0) and
          (stat.select("#round-header-tab-jurors").attr("href") === s"/admin/rounds/$r/jurors") and
          (stat.select("#round-header-tab-jurors").text === "Jurors and voting") and
          (stat.select("#round-stat-jurors, #round-header-menu [data-step]").size === 0) and
          (text(stat.selectFirst("#round-header-state")) === "Active") and
          (stat.select(s"#round-header-start-stop form#round-header-set-active-form-$r").size === 1) and
          // its organizer: no link to a page that is not theirs
          (page(app, "organizer@example.com", s"/roundstat/$r").select("#round-header-tab-jurors, #round-stat-jurors, a[href*='/jurors']").size === 0)
      }
    }
  }
}
