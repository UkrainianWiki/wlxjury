package controllers
package contest.imports

import db.scalikejdbc.User
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.libs.json.Json
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import play.api.{Application, Configuration}
import scalikejdbc.{AutoSession, DB}
import services.diagnostics.HealthFixtures
import services.imports.{FakeCommonsSource, ImageImportHandler, ImportParams, ImportState}
import services.jobs.{JobJdbc, JobStatus, Progress}
import testkit.ScopedAppDbSpec
import testkit.SharedWikimedia.Fakes
import testkit.{TestData, Unique}
import ua.org.wikimedia.wlx.jury.ContestJury

/** The contest files page: its imports start background jobs and show their status. Over a
  * fake Commons with no files (nothing to import), never the live one (testing §5.3).
  */
class ImportFilesPageSpec extends ScopedAppDbSpec {

  /** The example's source: a category of its own, which no file is in. */
  private def newSource(): String = Unique.name("Category:Wlxjury test category that does not exist")

  /** An app whose imports read a fake Commons, empty, which answers the example's `source`. */
  private def withFakeCommons[T](source: String)(body: Application => T): T =
    testDbAppFaking(Fakes.offline.owning(source))(body)

  private def fixture(): (ContestJury, User) = {
    val contest = TestData.insertContest("WLE", 2024, "Ukraine")
    val admin = TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = contest.id))
    (contest, admin)
  }

  private def importFiles(contestId: Long, user: User, source: String) =
    FakeRequest(POST, s"/contest/$contestId/importimages")
      .withSession(Secured.UserName -> user.email)
      .withFormUrlEncodedBody("source" -> source, "list" -> "", "action" -> "import.files")
      .withCSRFToken

  private def filesPage(contestId: Long, user: User) =
    FakeRequest(GET, s"/contest/$contestId/images").withSession(Secured.UserName -> user.email).withCSRFToken

  "the files page [A-09]" should {

    "start an import job and show it" in {
      val source = newSource()
      withFakeCommons(source) { implicit app =>
        val (contest, admin) = fixture()
        val result = route(app, importFiles(contest.getId, admin, source)).get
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
      val source = newSource()
      withFakeCommons(source) { implicit app =>
        val (contest, admin) = fixture()
        val other = TestData.insertContest("WLE", 2024, "Armenia")
        // the two contests' list is one category, as a source set by title once made it
        val shared = TestData.findOrInsertCategory("Category:Shared")
        Seq(contest, other).foreach(c => TestData.setContestCategory(c.getId, shared))

        val result = route(app, importFiles(contest.getId, admin, source)).get
        status(result) must_== SEE_OTHER
        flash(result).get(ImageController.ListNotCopiedFlash) must beSome("1")
        contestDao.findById(contest.getId).get.categoryId must not(beSome(shared))
        // a second import has its own list to add to: nothing to say
        val second = flash(route(app, importFiles(contest.getId, admin, source)).get)
        second.get("error") must beNone // started, not refused as running
        second.get(ImageController.ListNotCopiedFlash) must beNone

        val withNotice =
          FakeRequest(GET, s"/contest/${contest.getId}/images").withSession(Secured.UserName -> admin.email)
            .withFlash(ImageController.ListNotCopiedFlash -> "1").withCSRFToken
        val page = contentAsString(route(app, withNotice).get)
        page must contain("id=\"import-list-not-copied\"")
        page must contain("was not copied into the contest")
      }
    }

    "not start a second import while one is running" in {
      testDbApp { implicit app =>
        val source = newSource()
        val (contest, admin) = fixture()
        val handler = new ImageImportHandler(new FakeCommonsSource(Nil), Configuration.empty)
        val running = JobJdbc.insert(
          handler.newJob(ImportParams(contest.getId, ImageImportHandler.Mode.Import, "Category:Other"), None),
          owner = None)(AutoSession)

        val result = route(app, importFiles(contest.getId, admin, source)).get
        status(result) must_== SEE_OTHER
        flash(result).get("error") must beSome(contain("Already running: Importing files from Category:Other"))
        JobJdbc.findById(running).map(_.status) must beSome(JobStatus.Queued)
        contestDao.findById(contest.getId).get.images must beNone // the source is unchanged
      }
    }

    "disable Import files, with the reason beside it, while an import of the contest is queued or running, and only then" in {
      testDbApp { implicit app =>
        val source = newSource()
        val (contest, admin) = fixture()
        // another contest's import holds its own button, never this contest's
        val other = TestData.insertContest("WLE", 2024, "Armenia")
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
