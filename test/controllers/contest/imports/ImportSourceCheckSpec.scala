package controllers
package contest.imports

import db.scalikejdbc.User
import org.intracer.wmua.{ContestJury, Image}
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.inject.bind
import play.api.libs.json.Json
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import services.diagnostics.HealthFixtures
import services.imports.{
  CommonsSource,
  FakeCommonsSource,
  FakeFile,
  FakeMonumentListSource,
  ImageImportHandler,
  ImportState,
  MonumentImportState,
  MonumentListImportHandler,
  MonumentListSource,
  NameProbe
}
import services.jobs.{JobJdbc, JobStatus, Progress}
import testkit.SharedWikimedia.Fakes
import testkit.{AppDbSpec, CsrfTestApp, LogCapture}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The files page's check of a source name without a namespace prefix (support diagnostics plan,
  * D-0b, DG11), over a stub Commons ([[FakeCommonsSource]]): the page or the category, whichever
  * exists; both: the choice with both counts, the category preselected; neither: refused; Commons
  * down: said so, and the next send reads the name as a page. A prefixed source and a pasted list
  * are read as before, unchecked. And an import that found no files says so on the page.
  */
class ImportSourceCheckSpec extends AppDbSpec {

  private val names = Map(
    "Only a page" -> NameProbe(page = true, category = false),
    "Only a category" -> NameProbe(page = false, category = true, categoryFiles = 12),
    "Wiki Loves Monuments 2026 in Nepal" ->
      NameProbe(page = true, category = true, categoryFiles = 1234, pageFiles = Some(500), pageFilesCapped = true)
  )

  private val file = FakeFile(Image(9001L, "File:Nepal 1.jpg", None, None, 640, 480, None))

  /** `body` with the shared app, its Commons `commons` (the form's check and the import job's), and
    * no Wikipedia (the monument lists of "Update monuments").
    */
  private def withCommons[T](commons: FakeCommonsSource)(body: Application => T): T =
    testDbAppFaking(Fakes.commons(commons).withMonumentLists(new FakeMonumentListSource()))(body)

  private def fixture(name: String = "Wiki Loves Earth", country: String = "Nepal"): (ContestJury, User) = {
    val contest = contestDao.create(None, name, 2026, country)
    val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
    (contest, admin)
  }

  private def send(app: Application, contest: ContestJury, user: User, fields: (String, String)*): Future[Result] = {
    val form = Map("list" -> "", "action" -> "import.files") ++ fields
    route(app,
      FakeRequest(POST, s"/contest/${contest.getId}/importimages")
        .withSession(Secured.UserName -> user.email)
        .withFormUrlEncodedBody(form.toSeq: _*)
        .withCSRFToken)
      .get
  }

  /** The contest's jobs, of any kind. */
  private def jobs(contest: ContestJury): Int = {
    import scalikejdbc._
    DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM job WHERE contest_id = ${contest.getId}".map(_.int(1)).single())
      .getOrElse(0)
  }

  private def importSource(contest: ContestJury): Option[String] =
    JobJdbc.latestBySubjects(ImageImportHandler.Kind, ImageImportHandler.SubjectType, Seq(contest.getId))
      .get(contest.getId).map(ImageImportHandler.paramsOf(_).source)

  private def probed(commons: FakeCommonsSource) = commons.probed.asScala.toSeq

  "a source name without a namespace prefix (DG11) [A-09]" should {

    "be imported as the page when only the page exists, as the category when only the category does" in {
      val commons = new FakeCommonsSource(Seq(file), names = names)
      withCommons(commons) { implicit app =>
        val (contest, admin) = fixture()
        val page = send(app, contest, admin, "source" -> "Only a page")
        status(page) === SEE_OTHER
        importSource(contest) must beSome("Only a page")

        val category = send(app, contest, admin, "source" -> " Only a category ")
        status(category) === SEE_OTHER
        importSource(contest) must beSome("Category:Only a category")
        contestDao.findById(contest.getId).flatMap(_.images) must beSome("Category:Only a category")
        probed(commons) === Seq("Only a page", "Only a category")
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
        val doc = org.jsoup.Jsoup.parse(page)
        doc.select("#source-choice a[href^=https://commons.wikimedia.org/]").size === 2
        views.ExternalLinksCheck.problems(doc) must beEmpty
        jobs(contest) === 0

        status(send(app, contest, admin, "source" -> name, "sourceAs" -> "category", "sourceFor" -> name)) === SEE_OTHER
        importSource(contest) must beSome(s"Category:$name")
        status(send(app, contest, admin, "source" -> name, "sourceAs" -> "page", "sourceFor" -> name)) === SEE_OTHER
        importSource(contest) must beSome(name)
        // every send asks Commons again: the choice counts only while both exist
        probed(commons) === Seq(name, name, name)
      }
    }

    "take a valid choice even when the page's files can't be counted (its second request fails)" in {
      val commons = new FakeCommonsSource(Seq(file), names = names)
      commons.pageCountFailure = Some(new java.util.concurrent.TimeoutException("slow count"))
      withCommons(commons) { implicit app =>
        val (contest, admin) = fixture()
        val name = "Wiki Loves Monuments 2026 in Nepal"
        // the choice made: the counts aren't asked for
        status(send(app, contest, admin, "source" -> name, "sourceAs" -> "category", "sourceFor" -> name)) === SEE_OTHER
        importSource(contest) must beSome(s"Category:$name")
        // without a choice the counts are needed: Commons couldn't answer, nothing queued
        val down = send(app, contest, admin, "source" -> name)
        status(down) === OK
        contentAsString(down) must contain("id=\"source-unreachable\"")
      }
    }

    "take a choice only for a name Commons still has as both, never instead of the check" in {
      val commons = new FakeCommonsSource(Seq(file), names = names)
      withCommons(commons) { implicit app =>
        val (contest, admin) = fixture()
        // a forged choice for a name that is only a category: the category, not the page
        status(send(app, contest, admin, "source" -> "Only a category", "sourceAs" -> "page",
          "sourceFor" -> "Only a category")) === SEE_OTHER
        importSource(contest) must beSome("Category:Only a category")
        // for a name of nothing: refused all the same
        status(send(app, contest, admin, "source" -> "Wiki Loves Mistakes", "sourceAs" -> "page",
          "sourceFor" -> "Wiki Loves Mistakes")) === BAD_REQUEST
        // a choice given for another name: the choice is asked again
        val name = "Wiki Loves Monuments 2026 in Nepal"
        val asked = send(app, contest, admin, "source" -> name, "sourceAs" -> "page", "sourceFor" -> "Other")
        status(asked) === OK
        contentAsString(asked) must contain("""id="source-choice"""")
        probed(commons) === Seq("Only a category", "Wiki Loves Mistakes", name)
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

    "say when Commons can't be reached, keep the name, and queue nothing, on every send (no page fallback)" in {
      val commons = new FakeCommonsSource(Seq(file), names = names)
      commons.probeFailure = Some(new java.util.concurrent.TimeoutException("Commons is slow"))
      withCommons(commons) { implicit app =>
        val (contest, admin) = fixture()
        val name = "Only a category"
        val (down, logs) = LogCapture("services.imports.SourceName") {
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

        // a second send, with a choice or without: still checked, still nothing queued
        status(send(app, contest, admin, "source" -> name)) === OK
        status(send(app, contest, admin, "source" -> name, "sourceAs" -> "page", "sourceFor" -> name)) === OK
        jobs(contest) === 0
        // a prefixed source still works while Commons is down
        status(send(app, contest, admin, "source" -> "Category:Images from somewhere")) === SEE_OTHER
        importSource(contest) must beSome("Category:Images from somewhere")
        probed(commons) === Seq(name, name, name)
      }
    }

    "leave a prefixed source and a pasted file list as they are, unchecked" in {
      val commons = new FakeCommonsSource(Seq(file), names = names)
      withCommons(commons) { implicit app =>
        val (contest, admin) = fixture()
        status(
          send(app, contest, admin, "source" -> "Category:Images from Wiki Loves Earth 2026 in Nepal")) === SEE_OTHER
        importSource(contest) must beSome("Category:Images from Wiki Loves Earth 2026 in Nepal")
        status(send(app, contest, admin, "source" -> "Template:Monument Nepal")) === SEE_OTHER
        importSource(contest) must beSome("Template:Monument Nepal")
        status(send(app, contest, admin, "source" -> "Commons:Wiki Loves Monuments 2026/Winners")) === SEE_OTHER
        importSource(contest) must beSome("Commons:Wiki Loves Monuments 2026/Winners")
        // a list with a prefix-less source (the contest's own, pre-filled): the list's files, as before
        status(send(app, contest, admin, "source" -> "Wiki Loves Mistakes", "list" -> "File:Nepal 1.jpg")) === SEE_OTHER
        JobJdbc.latestBySubjects(ImageImportHandler.Kind, ImageImportHandler.SubjectType, Seq(contest.getId))
          .get(contest.getId).map(ImageImportHandler.paramsOf(_).titleCount) must beSome(1)
        probed(commons) must beEmpty
      }
    }

    "check the name for Update monuments too" in {
      val commons = new FakeCommonsSource(Seq(file), names = names)
      withCommons(commons) { implicit app =>
        // a contest with a monument id template: the action is offered
        val (contest, admin) = fixture("Wiki Loves Monuments", "Ukraine")
        val refused = send(app, contest, admin, "source" -> "Wiki Loves Mistakes", "action" -> "update.monuments")
        status(refused) === BAD_REQUEST
        jobs(contest) === 0
        status(send(app, contest, admin, "source" -> "Only a category", "action" -> "update.monuments")) === SEE_OTHER
        importSource(contest) must beSome("Category:Only a category")
        JobJdbc.latestBySubjects(MonumentListImportHandler.Kind, ImageImportHandler.SubjectType, Seq(contest.getId))
          .get(contest.getId) must beSome
        probed(commons) === Seq("Wiki Loves Mistakes", "Only a category")
      }
    }

    "be refused to anyone but the contest's admins, before any check or job [S-10]" in {
      val commons = new FakeCommonsSource(Seq(file), names = names)
      withCommons(commons) { implicit app =>
        val (contest, _) = fixture()
        val other = contestDao.create(None, "Wiki Loves Earth", 2026, "Armenia")
        val juror = userDao.create(User("Juror", "juror@example.com", None, Set("jury"), contestId = contest.id))
        val organizer = userDao.create(User("Org", "org@example.com", None, Set("organizer"), contestId = contest.id))
        val otherAdmin = userDao.create(User("Admin B", "adminb@example.com", None, Set("admin"), contestId = other.id))
        forall(Seq(juror, organizer, otherAdmin)) { user =>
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
      DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM job WHERE kind = $kind".map(_.int(1)).single()).getOrElse(0)
    }

    def update(job: Long, status: String, state: play.api.libs.json.JsObject): Unit =
      scalikejdbc.DB.localTx(implicit s => JobJdbc.update(job, status, state, Progress(), None))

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
        // another year's contest: the same list template, so the same lists
        val otherYear = contestDao.create(None, "Wiki Loves Monuments", 2025, "Ukraine")
        val lists = app.injector.instanceOf[MonumentListImportHandler]

        val idle = filesPage(app, contest, admin)
        heldBy(idle, "update-monuments-btn") must beEmpty
        heldBy(idle, "import-btn") must beEmpty
        idle.select("[data-job-wait]").size === 0

        val listJob = scalikejdbc.DB.localTx(implicit s => JobJdbc.insert(lists.newJob(otherYear, None).get, None))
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
        val ownLists = scalikejdbc.DB.localTx(implicit s => JobJdbc.insert(lists.newJob(contest, None).get, None))
        val own = filesPage(app, contest, admin)
        heldBy(own, "update-monuments-btn") === Seq("import-busy-lists")
        own.select("#import-busy-lists").attr("data-src") === s"/admin/jobs/$ownLists"
        saysReload(own, "import-busy-lists") must beFalse
      }
    }

    "start neither job when the monument lists are being updated already, and say what is running" in {
      withCommons(new FakeCommonsSource(Seq(file), names = names)) { implicit app =>
        val (contest, admin) = fixture("Wiki Loves Monuments", "Ukraine")
        val otherYear = contestDao.create(None, "Wiki Loves Monuments", 2025, "Ukraine")
        val lists = app.injector.instanceOf[MonumentListImportHandler]
        val listJob = scalikejdbc.DB.localTx(implicit s => JobJdbc.insert(lists.newJob(otherYear, None).get, None))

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
      security.ProductionFilters.withAppWith(Map.empty, bind[CommonsSource].toInstance(commons),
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
        val (_, logs) = LogCapture("services.imports") {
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
