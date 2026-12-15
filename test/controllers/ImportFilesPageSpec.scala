package controllers

import db.scalikejdbc.{PlayTestDb, User}
import org.intracer.wmua.ContestJury
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.{Application, Configuration}
import play.api.inject.bind
import play.api.libs.json.Json
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc.{AutoSession, DB}
import services.diagnostics.HealthFixtures
import services.imports.{CommonsSource, FakeCommonsSource, ImageImportHandler, ImportParams, ImportState}
import services.jobs.{JobJdbc, JobStatus, Progress}

/** The contest files page: its imports start background jobs and show their status. Over a
  * fake Commons with no files (nothing to import), never the live one (testing §5.3).
  */
class ImportFilesPageSpec extends PlaySpecification with PlayTestDb {

  sequential

  private val source = "Category:Wlxjury test category that does not exist"

  /** An app whose imports read a fake Commons: the shared app's is the live one. */
  private def withFakeCommons[T](body: Application => T): T =
    testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(Nil)))(body)

  private def fixture(): (ContestJury, User) = {
    val contest = contestDao.create(None, "WLE", 2024, "Ukraine")
    val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
    (contest, admin)
  }

  private def importFiles(contestId: Long, user: User) =
    FakeRequest(POST, s"/contest/$contestId/importimages")
      .withSession(Secured.UserName -> user.email)
      .withFormUrlEncodedBody("source" -> source, "list" -> "", "action" -> "import.files")
      .withCSRFToken

  private def filesPage(contestId: Long, user: User) =
    FakeRequest(GET, s"/contest/$contestId/images").withSession(Secured.UserName -> user.email).withCSRFToken

  "the files page [A-09]" should {

    "start an import job and show it" in {
      withFakeCommons { implicit app =>
        val (contest, admin) = fixture()
        val result = route(app, importFiles(contest.getId, admin)).get
        status(result) must_== SEE_OTHER
        redirectLocation(result) must beSome(s"/contest/${contest.getId}/images")
        flash(result).get("error") must beNone

        val job = JobJdbc.latestBySubjects(ImageImportHandler.Kind, "contest", Seq(contest.getId)).get(contest.getId)
        job.map(_.status) must beSome(JobStatus.Done) // jobs run inline in tests
        contestDao.findById(contest.getId).get.images must beSome(source)

        val page = contentAsString(route(app, filesPage(contest.getId, admin)).get)
        page must contain(s"Importing files from $source")
        page must contain(s"/admin/jobs/${job.get.id}")
      }
    }

    "say that an import left behind a list the contest shared with others" in {
      withFakeCommons { implicit app =>
        val (contest, admin) = fixture()
        val other = contestDao.create(None, "WLE", 2024, "Armenia")
        // the two contests' list is one category, as a source set by title once made it
        val shared = db.scalikejdbc.CategoryJdbc.findOrInsert("Category:Shared")
        Seq(contest, other).foreach(c => contestDao.setCategory(c.getId, shared))

        val result = route(app, importFiles(contest.getId, admin)).get
        status(result) must_== SEE_OTHER
        flash(result).get(ImageController.ListNotCopiedFlash) must beSome("1")
        contestDao.findById(contest.getId).get.categoryId must not(beSome(shared))
        // a second import has its own list to add to: nothing to say
        val second = flash(route(app, importFiles(contest.getId, admin)).get)
        second.get("error") must beNone // started, not refused as running
        second.get(ImageController.ListNotCopiedFlash) must beNone

        val withNotice = FakeRequest(GET, s"/contest/${contest.getId}/images").withSession(Secured.UserName -> admin.email)
          .withFlash(ImageController.ListNotCopiedFlash -> "1").withCSRFToken
        val page = contentAsString(route(app, withNotice).get)
        page must contain("id=\"import-list-not-copied\"")
        page must contain("was not copied into the contest")
      }
    }

    "not start a second import while one is running" in {
      testDbApp { implicit app =>
        val (contest, admin) = fixture()
        val handler = new ImageImportHandler(new FakeCommonsSource(Nil), Configuration.empty)
        val running = JobJdbc.insert(
          handler.newJob(ImportParams(contest.getId, ImageImportHandler.Mode.Import, "Category:Other"), None),
          owner = None)(AutoSession)

        val result = route(app, importFiles(contest.getId, admin)).get
        status(result) must_== SEE_OTHER
        flash(result).get("error") must beSome(contain("Already running: Importing files from Category:Other"))
        JobJdbc.findById(running).map(_.status) must beSome(JobStatus.Queued)
        contestDao.findById(contest.getId).get.images must beNone // the source is unchanged
      }
    }

    "disable Import files, with the reason beside it, while an import of the contest is queued or running, and only then" in {
      testDbApp { implicit app =>
        val (contest, admin) = fixture()
        // another contest's import holds its own button, never this contest's
        val other = contestDao.create(None, "WLE", 2024, "Armenia")
        HealthFixtures.importJob(other, source, ImportState(), status = JobStatus.Running)

        def page(): Document = Jsoup.parse(contentAsString(route(app, filesPage(contest.getId, admin)).get))
        def setStatus(job: Long, status: String): Unit =
          DB.localTx(implicit s => JobJdbc.update(job, status, Json.toJsObject(ImportState()), Progress(), None))
        def usable(doc: Document) = {
          doc.select("#import-btn").size === 1
          val button = doc.select("#import-btn").first
          // autocomplete off: a reload never restores a disabled state the server did not render (Firefox)
          (button.hasAttr("disabled") must beFalse) and (button.hasAttr("aria-describedby") must beFalse) and
            (button.attr("autocomplete") === "off") and (doc.select("[data-job-wait]").size === 0)
        }

        usable(page())
        forall(Seq(JobStatus.Done, JobStatus.Failed, JobStatus.Cancelled)) { ended =>
          HealthFixtures.importJob(contest, source, ImportState(), status = ended)
          usable(page())
        }

        val job = HealthFixtures.importJob(contest, source, ImportState(), status = JobStatus.Queued)
        forall(Seq(JobStatus.Queued, JobStatus.Running)) { held =>
          setStatus(job, held)
          val doc = page()
          doc.select("#import-btn").size === 1
          val button = doc.select("#import-btn").first
          button.hasAttr("disabled") must beTrue
          // the reason, tied to the button, and what job-wait.js polls to give the button back
          button.attr("aria-describedby") === "import-busy-files"
          doc.select("#import-busy-files").size === 1
          val why = doc.select("#import-busy-files").first
          why.text must contain("An import of this contest is queued or running.")
          why.hasAttr("data-job-wait") must beTrue
          why.attr("data-src") === s"/admin/jobs/$job"
          why.attr("data-status") === held
          why.attr("data-buttons").split(" ").toSeq must contain("import-btn")
          why.hasAttr("data-reload") must beFalse // the form stays as typed
          doc.select("script[src*=javascripts/job-wait]").size === 1
        }

        forall(Seq(JobStatus.Failed, JobStatus.Cancelled, JobStatus.Done)) { ended =>
          setStatus(job, ended)
          usable(page())
        }
      }
    }
  }
}
