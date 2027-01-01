package controllers
package contest.imports

import db.scalikejdbc.User
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.inject.bind
import play.api.libs.json.JsObject
import play.api.libs.json.Json
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc.DB
import security.ProductionFilters
import services.diagnostics.HealthFixtures
import services.imports.{
  CommonsSource,
  FakeCommonsSource,
  FakeFile,
  FakeMonumentListSource,
  ImageImportHandler,
  ImportState,
  MonumentImportParams,
  MonumentImportState,
  MonumentListImportHandler,
  MonumentListSource,
  NameProbe
}
import services.jobs.{JobJdbc, JobStatus, Progress}
import testkit.CleanTablesEachExample
import testkit.SharedWikimedia
import testkit.SharedWikimedia.Fakes
import testkit.{AppDbSpec, AuthzCast, CsrfTestApp, LogCapture, Unique}
import testkit.{SerialGroup, TestData}
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}
import views.ExternalLinksCheck

import java.util.concurrent.TimeoutException
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The files page's check of a source name without a namespace prefix (support diagnostics plan,
  * D-0b, DG11), over a stub Commons ([[FakeCommonsSource]]), through the form: each outcome's answer
  * (the category queued; both: the choice with both counts, the category preselected; neither:
  * refused; Commons down: said so, logged), the form's fields and choice reaching the rule, and who
  * may send it. The rule's cases: [[ImportSourceCheckUnitSpec]]. And an import that found no files
  * says so on the page.
  */
class ImportSourceCheckSpec extends AppDbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "builds and stops a Play app of its own"

  override protected def cleanTablesReason: String =
    "the monument lists' update is one job per country's lists (its dedupe key), whatever the contest, and the examples count every job of its kind"

  private val names = Map(
    "Only a page" -> NameProbe(page = true, category = false),
    "Only a category" -> NameProbe(page = false, category = true, categoryFiles = 12),
    "Wiki Loves Monuments 2026 in Nepal" ->
      NameProbe(page = true, category = true, categoryFiles = 1234, pageFiles = Some(500), pageFilesCapped = true)
  )

  /** The stub Commons file, at a page id of its own: an import writes it. */
  private def file = FakeFile(Image(Unique.pageIds(1).head, "File:Nepal 1.jpg", None, None, 640, 480, None))

  /** `body` with the shared app, its Commons `commons` (the form's check and the import job's), and
    * no Wikipedia (the monument lists of "Update monuments").
    */
  private def withCommons[T](commons: FakeCommonsSource)(body: Application => T): T =
    testDbAppFaking(Fakes.commons(commons).withMonumentLists(new FakeMonumentListSource())
      // the other sources the examples import or check: fixed names, the spec being serial
      .owning("Wiki Loves Mistakes", "Category:Nepal", "Category:Empty"))(
      body)

  /** The monument lists the contest's "Update monuments" reads (its country's list template and the special
    * nominations' pages), owned by the example's fakes: a country's, not the example's, which only a serial spec
    * may own.
    */
  private def ownMonumentLists(contest: ContestJury)(implicit app: Application): Unit =
    app.injector.instanceOf[MonumentListImportHandler].newJob(contest, None).foreach(job =>
      SharedWikimedia.own(job.params.as[MonumentImportParams].sources.map(_.page): _*))

  private def fixture(name: String = "Wiki Loves Earth", country: String = "Nepal"): (ContestJury, User) = {
    val contest = TestData.insertContest(name, 2026, country)
    val admin = TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = contest.id))
    (contest, admin)
  }

  private def send(app: Application, contest: ContestJury, user: User, fields: (String, String)*): Future[Result] =
    post(app, contest, user, Map("list" -> "", "action" -> "import.files") ++ fields)

  /** The import form's POST of exactly `form`'s fields, with the token. */
  private def post(app: Application, contest: ContestJury, user: User, form: Map[String, String]): Future[Result] =
    route(app,
      FakeRequest(POST, s"/contest/${contest.getId}/importimages")
        .withSession(Secured.UserName -> user.email)
        .withFormUrlEncodedBody(form.toSeq: _*)
        .withCSRFToken)
      .get

  /** The contest's jobs, of any kind. */
  private def jobs(contest: ContestJury): Int = {
    import scalikejdbc._
    sql"SELECT COUNT(*) FROM job WHERE contest_id = ${contest.getId}".map(_.int(1)).single()
      .getOrElse(0)
  }

  private def importSource(contest: ContestJury): Option[String] =
    JobJdbc.latestBySubjects(ImageImportHandler.Kind, ImageImportHandler.SubjectType, Seq(contest.getId))
      .get(contest.getId).map(ImageImportHandler.paramsOf(_).source)

  private def probed(commons: FakeCommonsSource) = commons.probed.asScala.toSeq

  "a source name without a namespace prefix (DG11) [A-09]" should {

    "be imported as the category when only the category exists, the name trimmed" in {
      val commons = new FakeCommonsSource(Seq(file), names = names)
      withCommons(commons) { implicit app =>
        val (contest, admin) = fixture()
        val category = send(app, contest, admin, "source" -> " Only a category ")
        status(category) === SEE_OTHER
        importSource(contest) must beSome("Category:Only a category")
        contestDao.findById(contest.getId).flatMap(_.images) must beSome("Category:Only a category")
        probed(commons) === Seq("Only a category")
      }
    }

    "show the choice with both counts when both exist, the category preselected, and queue the chosen one" in {
      val commons = new FakeCommonsSource(Seq(file), names = names)
      withCommons(commons) { implicit app =>
        val (contest, admin) = fixture()
        val name = "Wiki Loves Monuments 2026 in Nepal"
        val asked = send(app, contest, admin, "source" -> name)
        status(asked) === OK
        val page = contentAsString(asked)
        page must contain("""id="source-choice"""")
        page must contain(s"Commons has both a category and a page named “$name”")
        page must contain(s"Category:$name (1,234 files in the category)")
        page must contain(s"the page $name (500+ files shown on it)")
        page must beMatching("""(?s).*<input [^>]*name="sourceAs" id="source-as-category" value="category" checked>.*""")
        page must not(beMatching("""(?s).*id="source-as-page" value="page" checked.*"""))
        page must contain(s"""<input type="hidden" name="sourceFor" value="$name">""")
        page must contain(s"""value="$name"""") // the field keeps the name
        // the category's and the page's links to Commons: a new tab, Commons' mark
        val doc = Jsoup.parse(page)
        doc.select("#source-choice a[href^=https://commons.wikimedia.org/]").size === 2
        ExternalLinksCheck.problems(doc) must beEmpty
        jobs(contest) === 0

        status(send(app, contest, admin, "source" -> name, "sourceAs" -> "page", "sourceFor" -> name)) === SEE_OTHER
        importSource(contest) must beSome(name)
      }
    }

    "take a valid choice even when the page's files can't be counted (its second request fails)" in {
      val commons = new FakeCommonsSource(Seq(file), names = names)
      commons.pageCountFailure = Some(new TimeoutException("slow count"))
      withCommons(commons) { implicit app =>
        val (contest, admin) = fixture()
        val name = "Wiki Loves Monuments 2026 in Nepal"
        // the choice made: the counts aren't asked for
        status(send(app, contest, admin, "source" -> name, "sourceAs" -> "category", "sourceFor" -> name)) === SEE_OTHER
        importSource(contest) must beSome(s"Category:$name")
      }
    }

    "refuse a choice the form doesn't offer by its message, the value not shown, queueing nothing" in {
      val commons = new FakeCommonsSource(Seq(file), names = names)
      withCommons(commons) { implicit app =>
        val (contest, admin) = fixture()
        val name = "Wiki Loves Monuments 2026 in Nepal"
        val refused = send(app, contest, admin, "source" -> name, "sourceAs" -> "forged-choice", "sourceFor" -> name)
        status(refused) === BAD_REQUEST
        val page = contentAsString(refused)
        page must contain("The choice sent is not valid, so nothing was started. Press the button again.")
        page must not(contain("forged-choice"))
        // the form kept: the name in its field, the token for the next send
        val form = Jsoup.parse(page).select("form#import-images")
        form.select("input[name=source]").attr("value") === name
        form.select("input[name=csrfToken]").attr("value") must not(beEmpty[String])
        probed(commons) must beEmpty
        jobs(contest) === 0
      }
    }

    "refuse an action the form doesn't offer by its message, the value not shown, queueing nothing" in {
      val commons = new FakeCommonsSource(Seq(file), names = names)
      withCommons(commons) { implicit app =>
        val (contest, admin) = fixture()
        val refused = send(app, contest, admin, "source" -> "Only a category", "action" -> "forged-action")
        status(refused) === BAD_REQUEST
        val page = contentAsString(refused)
        val doc = Jsoup.parse(page)
        doc.text() must contain(
          "The action sent is not one this form offers, so nothing was started. Press one of the form's buttons again.")
        page must not(contain("forged-action"))
        // the form kept: the name in its field, the token for the next send
        val form = doc.select("form#import-images")
        form.select("input[name=source]").attr("value") === "Only a category"
        form.select("input[name=csrfToken]").attr("value") must not(beEmpty[String])
        probed(commons) must beEmpty
        jobs(contest) === 0
        contestDao.findById(contest.getId).flatMap(_.images) must beNone
      }
    }

    "refuse a send without an action by the same message, queueing nothing" in {
      val commons = new FakeCommonsSource(Seq(file), names = names)
      withCommons(commons) { implicit app =>
        val (contest, admin) = fixture()
        val refused = post(app, contest, admin, Map("source" -> "Only a category", "list" -> ""))
        status(refused) === BAD_REQUEST
        val doc = Jsoup.parse(contentAsString(refused))
        doc.text() must contain(
          "The action sent is not one this form offers, so nothing was started. Press one of the form's buttons again.")
        doc.select("form#import-images input[name=source]").attr("value") === "Only a category"
        probed(commons) must beEmpty
        jobs(contest) === 0
      }
    }

    "refuse a name Commons has neither as a page nor as a category, queueing nothing" in {
      val commons = new FakeCommonsSource(Seq(file), names = names)
      withCommons(commons) { implicit app =>
        val (contest, admin) = fixture()
        val refused = send(app, contest, admin, "source" -> "Wiki Loves Mistakes")
        status(refused) === BAD_REQUEST
        contentAsString(refused) must contain(
          "There is no page or category named “Wiki Loves Mistakes” on Commons. Check the name, or add Category:")
        jobs(contest) === 0
        contestDao.findById(contest.getId).flatMap(_.images) must beNone
      }
    }

    "say when Commons can't be reached, keep the name, and queue nothing" in {
      val commons = new FakeCommonsSource(Seq(file), names = names)
      commons.probeFailure = Some(new TimeoutException("Commons is slow"))
      withCommons(commons) { implicit app =>
        val (contest, admin) = fixture()
        val name = "Only a category"
        val (down, logs) = LogCapture.everyThread("services.imports.SourceName") {
          val r = send(app, contest, admin, "source" -> name)
          (status(r), contentAsString(r))
        }
        down._1 === OK
        down._2 must contain("""id="source-unreachable"""")
        down._2 must contain("Commons could not be reached to check this name, so nothing was started. Try again later")
        down._2 must contain(s"""value="$name"""") // the field keeps the name
        down._2 must not(contain("""name="sourceAs""""))
        down._2 must not(contain("Commons is slow"))
        jobs(contest) === 0
        logs("services.imports.SourceName") === Seq(
          s"""import_source_check_failed contestId=${contest.getId} source="$name" error=TimeoutException""")
      }
    }

    "leave a pasted file list as it is, its prefix-less source unchecked" in {
      val commons = new FakeCommonsSource(Seq(file), names = names)
      withCommons(commons) { implicit app =>
        val (contest, admin) = fixture()
        // a list with a prefix-less source (the contest's own, pre-filled): the list's files, as before
        status(send(app, contest, admin, "source" -> "Wiki Loves Mistakes", "list" -> "File:Nepal 1.jpg")) === SEE_OTHER
        JobJdbc.latestBySubjects(ImageImportHandler.Kind, ImageImportHandler.SubjectType, Seq(contest.getId))
          .get(contest.getId).map(ImageImportHandler.paramsOf(_).titleCount) must beSome(1)
        probed(commons) must beEmpty
      }
    }

    "check the name for Update monuments too, a pasted list beside it or not" in {
      val commons = new FakeCommonsSource(Seq(file), names = names)
      withCommons(commons) { implicit app =>
        // a contest with a monument id template: the action is offered
        val (contest, admin) = fixture("Wiki Loves Monuments", "Ukraine")
        ownMonumentLists(contest)
        val refused = send(app, contest, admin, "source" -> "Wiki Loves Mistakes", "action" -> "update.monuments")
        status(refused) === BAD_REQUEST
        // the form posts its list with either button: an update reads the source all the same
        status(send(app, contest, admin, "source" -> "Wiki Loves Mistakes", "action" -> "update.monuments",
          "list" -> "File:Nepal 1.jpg")) === BAD_REQUEST
        jobs(contest) === 0
        status(send(app, contest, admin, "source" -> "Only a category", "action" -> "update.monuments")) === SEE_OTHER
        importSource(contest) must beSome("Category:Only a category")
        JobJdbc.latestBySubjects(MonumentListImportHandler.Kind, ImageImportHandler.SubjectType, Seq(contest.getId))
          .get(contest.getId) must beSome
        probed(commons) === Seq("Wiki Loves Mistakes", "Wiki Loves Mistakes", "Only a category")
      }
    }

    "be refused to anyone but the contest's admins, before any check or job [S-10]" in {
      val commons = new FakeCommonsSource(Seq(file), names = names)
      withCommons(commons) { implicit app =>
        val (contest, _) = fixture()
        val other = TestData.insertContest("Wiki Loves Earth", 2026, "Armenia")
        // the admin is the fixture's
        val cast = AuthzCast(contest.getId, other.getId, root = false, admin = false, tag = Unique.tag()).create()
        forall(Seq(cast.juror, cast.organizer, cast.otherAdmin)) { user =>
          status(send(app, contest, user, "source" -> "Only a category")) === FORBIDDEN
        }
        val signedOut = route(app,
          FakeRequest(POST, s"/contest/${contest.getId}/importimages")
            .withFormUrlEncodedBody("source" -> "Only a category", "list" -> "", "action" -> "import.files")
            .withCSRFToken)
          .get
        status(signedOut) === SEE_OTHER
        redirectLocation(signedOut) must beSome(startWith("/auth"))
        val script = route(app,
          FakeRequest(POST, s"/contest/${contest.getId}/importimages")
            .withHeaders("X-Requested-With" -> "XMLHttpRequest")
            .withFormUrlEncodedBody("source" -> "Only a category", "list" -> "", "action" -> "import.files")
            .withCSRFToken)
          .get
        status(script) === UNAUTHORIZED
        probed(commons) must beEmpty
        jobs(contest) === 0
      }
    }
  }

  "Update monuments while the contest's import or its monument lists' update runs [A-09]" should {

    /** The jobs of a kind, of any contest. */
    def jobsOf(kind: String): Int = {
      import scalikejdbc._
      sql"SELECT COUNT(*) FROM job WHERE kind = $kind".map(_.int(1)).single().getOrElse(0)
    }

    def update(job: Long, status: String, state: JsObject): Unit =
      DB.localTx(implicit s => JobJdbc.update(job, status, state, Progress(), None))

    def filesPage(app: Application, contest: ContestJury, user: User): Document =
      Jsoup.parse(contentAsString(route(app,
        FakeRequest(GET, s"/contest/${contest.getId}/images")
          .withSession(Secured.UserName -> user.email).withCSRFToken)
        .get))

    /** The button, which the page must have, and the ids of the reasons it is disabled for (none: usable). */
    def heldBy(doc: Document, id: String): Seq[String] = {
      doc.select(s"#$id").size === 1
      val button = doc.select(s"#$id").first
      val reasons = button.attr("aria-describedby").split(" ").toSeq.filter(_.nonEmpty)
      button.hasAttr("disabled") === reasons.nonEmpty
      // a reload never brings back a disabled state the server did not render (Firefox keeps a form's)
      button.attr("autocomplete") === "off"
      // every reason is on the page and names the button
      reasons.foreach { reason =>
        doc.select(s"#$reason[data-job-wait]").size === 1
        doc.select(s"#$reason").attr("data-buttons").split(" ").toSeq must contain(id)
      }
      reasons
    }

    /** Whether the reason's "reload the page" line shows from the start (a job the page can't follow). */
    def saysReload(doc: Document, reason: String): Boolean = {
      doc.select(s"#$reason [data-job-wait-unknown]").size === 1
      doc.select(s"#$reason [data-job-wait-unknown]").first.text must contain("reload the page to check")
      !doc.select(s"#$reason [data-job-wait-unknown]").first.hasAttr("hidden")
    }

    "be disabled with its reason while either is queued or running, also for another contest's update of the same lists" in {
      withCommons(new FakeCommonsSource(Seq(file), names = names)) { implicit app =>
        val (contest, admin) = fixture("Wiki Loves Monuments", "Ukraine")
        ownMonumentLists(contest)
        // another year's contest: the same list template, so the same lists
        val otherYear = TestData.insertContest("Wiki Loves Monuments", 2025, "Ukraine")
        val lists = app.injector.instanceOf[MonumentListImportHandler]

        val idle = filesPage(app, contest, admin)
        heldBy(idle, "update-monuments-btn") must beEmpty
        heldBy(idle, "import-btn") must beEmpty
        idle.select("[data-job-wait]").size === 0

        val listJob = DB.localTx(implicit s => JobJdbc.insert(lists.newJob(otherYear, None).get, None))
        forall(Seq(JobStatus.Queued, JobStatus.Running)) { held =>
          update(listJob, held, Json.toJsObject(MonumentImportState()))
          val doc = filesPage(app, contest, admin)
          heldBy(doc, "update-monuments-btn") === Seq("import-busy-lists")
          heldBy(doc, "import-btn") must beEmpty // an import doesn't touch the lists
          val why = doc.select("#import-busy-lists").first
          why.text must contain("The monument lists are being updated.")
          why.attr("data-status") === held
          // another contest's job, which this contest's admin may not read (JobController answers 404
          // and logs a denial): not polled, its id not on the page, and the page says from the start
          // to reload it
          why.hasAttr("data-src") must beFalse
          doc.html must not(contain(s"/admin/jobs/$listJob"))
          saysReload(doc, "import-busy-lists") must beTrue
          doc.select("script[src*=javascripts/job-wait]").size === 1
        }

        // the contest's own import as well: both buttons, the update's for both reasons
        val fileJob = HealthFixtures.importJob(contest, "Category:Nepal", ImportState(), status = JobStatus.Running)
        val both = filesPage(app, contest, admin)
        heldBy(both, "import-btn") === Seq("import-busy-files")
        heldBy(both, "update-monuments-btn") === Seq("import-busy-files", "import-busy-lists")
        both.select("#import-busy-files").attr("data-src") === s"/admin/jobs/$fileJob"
        saysReload(both, "import-busy-files") must beFalse

        // each ended, in any way: its reason is gone
        update(listJob, JobStatus.Cancelled, Json.toJsObject(MonumentImportState()))
        val filesOnly = filesPage(app, contest, admin)
        heldBy(filesOnly, "import-btn") === Seq("import-busy-files")
        heldBy(filesOnly, "update-monuments-btn") === Seq("import-busy-files")
        forall(Seq(JobStatus.Failed, JobStatus.Cancelled, JobStatus.Done)) { ended =>
          update(fileJob, ended, Json.toJsObject(ImportState()))
          val doc = filesPage(app, contest, admin)
          heldBy(doc, "update-monuments-btn") must beEmpty
          heldBy(doc, "import-btn") must beEmpty
        }

        // the contest's own update of the lists: its admin's page polls it
        val ownLists = DB.localTx(implicit s => JobJdbc.insert(lists.newJob(contest, None).get, None))
        val own = filesPage(app, contest, admin)
        heldBy(own, "update-monuments-btn") === Seq("import-busy-lists")
        own.select("#import-busy-lists").attr("data-src") === s"/admin/jobs/$ownLists"
        saysReload(own, "import-busy-lists") must beFalse
      }
    }

    "start neither job when the monument lists are being updated already, and say what is running" in {
      withCommons(new FakeCommonsSource(Seq(file), names = names)) { implicit app =>
        val (contest, admin) = fixture("Wiki Loves Monuments", "Ukraine")
        ownMonumentLists(contest)
        val otherYear = TestData.insertContest("Wiki Loves Monuments", 2025, "Ukraine")
        val lists = app.injector.instanceOf[MonumentListImportHandler]
        val listJob = DB.localTx(implicit s => JobJdbc.insert(lists.newJob(otherYear, None).get, None))

        val refused = send(app, contest, admin, "source" -> "Category:Nepal", "action" -> "update.monuments")
        status(refused) === SEE_OTHER
        flash(refused).get("error") must beSome(contain("Already running: Updating the monument lists of"))
        // no import of the contest's files was queued or run beside the refusal
        jobs(contest) === 0
        jobsOf(ImageImportHandler.Kind) === 0
        jobsOf(MonumentListImportHandler.Kind) === 1
        JobJdbc.findById(listJob).map(_.status) must beSome(JobStatus.Queued)

        // both running: the message names both, and still nothing is queued
        HealthFixtures.importJob(contest, "Category:Other", ImportState(), status = JobStatus.Running)
        val both = send(app, contest, admin, "source" -> "Category:Nepal", "action" -> "update.monuments")
        flash(both).get("error") must beSome(contain("Already running: Updating the monument lists of") and
          contain("Already running: Importing files from Category:Other"))
        jobs(contest) === 1
        jobsOf(MonumentListImportHandler.Kind) === 1
      }
    }

    "start neither job when an import of the contest runs already, and say what is running" in {
      withCommons(new FakeCommonsSource(Seq(file), names = names)) { implicit app =>
        val (contest, admin) = fixture("Wiki Loves Monuments", "Ukraine")
        ownMonumentLists(contest)
        val fileJob = HealthFixtures.importJob(contest, "Category:Other", ImportState(), status = JobStatus.Queued)

        val refused = send(app, contest, admin, "source" -> "Category:Nepal", "action" -> "update.monuments")
        status(refused) === SEE_OTHER
        flash(refused).get("error") must beSome(contain("Already running: Importing files from Category:Other"))
        // the lists' update was not queued or run beside the refusal
        jobsOf(MonumentListImportHandler.Kind) === 0
        jobs(contest) === 1
        JobJdbc.findById(fileJob).map(_.status) must beSome(JobStatus.Queued)

        // the control: once the import has ended, both start (jobs run inline in the tests)
        update(fileJob, JobStatus.Cancelled, Json.toJsObject(ImportState()))
        val started = send(app, contest, admin, "source" -> "Category:Nepal", "action" -> "update.monuments")
        flash(started).get("error") must beNone
        jobsOf(MonumentListImportHandler.Kind) === 1
        jobs(contest) === 3
      }
    }
  }

  "the import form with the CSRF filter on (as in production)" should {
    "refuse a send without the session's token, before any check or job; take it with the token [S-02]" in {
      // an app of its own with the release's filters (CSRF on) and the stub Commons, so the check
      // can be seen not to run: the shared CSRF app (CsrfTestApp.withCsrfApp) has the real one
      val commons = new FakeCommonsSource(Seq(file), names = names)
      ProductionFilters.withAppWith(Map.empty, bind[CommonsSource].toInstance(commons),
        bind[MonumentListSource].toInstance(new FakeMonumentListSource())) { implicit app =>
        val (contest, admin) = fixture()
        val sessionToken = CsrfTestApp.token(app)
        def post(token: Seq[(String, String)]) = route(app,
          FakeRequest(POST, s"/contest/${contest.getId}/importimages")
            .withHeaders(COOKIE -> "PLAY_SESSION=x", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> admin.email, "csrfToken" -> sessionToken)
            .withFormUrlEncodedBody(
              Seq("source" -> "Only a category", "list" -> "", "action" -> "import.files") ++ token: _*))
          .get
        forall(Seq(post(Nil), post(Seq("csrfToken" -> "forged")))) { refused =>
          status(refused) === FORBIDDEN
          contentAsString(refused) must contain("This page has expired or you were signed out.")
        }
        jobs(contest) === 0
        probed(commons) must beEmpty
        // the control: with the session's token it is checked and queued
        status(post(Seq("csrfToken" -> sessionToken))) === SEE_OTHER
        importSource(contest) must beSome("Category:Only a category")
        probed(commons) === Seq("Only a category")
      }
    }
  }

  "an import that found no files (D-0b) [A-09]" should {
    "say so on the files page; one that found files doesn't" in {
      val empty = new FakeCommonsSource(Nil, names = names)
      withCommons(empty) { implicit app =>
        val (contest, admin) = fixture()
        val (_, logs) = LogCapture.everyThread("services.imports") {
          status(send(app, contest, admin, "source" -> "Category:Empty")) === SEE_OTHER
        }
        logs("services.imports").filter(_.startsWith("import_done ")) must contain(beMatching(
          s"""import_done job=\\d+ contestId=${contest.getId} mode=import source="Category:Empty" titles=0 seen=0 inserted=0 .*"""))
        val page = contentAsString(route(app,
          FakeRequest(GET, s"/contest/${contest.getId}/images")
            .withSession(Secured.UserName -> admin.email).withCSRFToken)
          .get)
        page must contain("import-no-files")
        page must contain("This import found no files to add.")
      }
      val found = new FakeCommonsSource(Seq(file), names = names)
      withCommons(found) { implicit app =>
        val (contest, admin) = fixture()
        status(send(app, contest, admin, "source" -> "Category:Nepal")) === SEE_OTHER
        val page = contentAsString(route(app,
          FakeRequest(GET, s"/contest/${contest.getId}/images")
            .withSession(Secured.UserName -> admin.email).withCSRFToken)
          .get)
        page must not(contain("import-no-files"))
      }
    }
  }
}
