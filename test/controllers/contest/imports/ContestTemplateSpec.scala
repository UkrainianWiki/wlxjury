package controllers
package contest.imports

import db.scalikejdbc.User
import org.intracer.wmua.ContestJury
import play.api.Application
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import services.imports.ImageImportHandler
import services.jobs.JobJdbc
import testkit.AppDbSpec
import testkit.CleanTablesEachExample
import testkit.SerialGroup
import testkit.SharedWikimedia.Fakes
import testkit.{TestData, Unique}

/** A contest's monument id template: the admin's, else its campaign config's, read when it
  * is used, never written for it.
  */
class ContestTemplateSpec extends AppDbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "empties the tables before each example (CleanTablesEachExample)"

  override protected def cleanTablesReason: String =
    "root's contests page lists every contest of the database, defaulting to the latest year, and an example asserts no row shows a default template"

  private def root(): User =
    TestData.createAccount(User("Root", Unique.email("root"), roles = Set(User.ROOT_ROLE), password = Some("hash")))

  private def admin(contest: ContestJury): User =
    TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = contest.id))

  private def get(path: String, user: User)(implicit app: Application): String =
    contentAsString(route(app, FakeRequest(GET, path).withSession(Secured.UserName -> user.email).withCSRFToken).get)

  "a contest's monument id template [A-13]" should {

    "stay empty when saved empty, and show as the campaign config's" in {
      testDbApp { implicit app =>
        val user = root()
        val saved = route(app,
          FakeRequest(POST, "/contests/save")
            .withSession(Secured.UserName -> user.email)
            .withFormUrlEncodedBody("name" -> "Wiki Loves Earth", "country" -> "Ukraine", "year" -> "2025",
              "monumentIdTemplate" -> "", "useGreeting" -> "true")
            .withCSRFToken)
          .get
        status(saved) === SEE_OTHER

        val contest = contestDao.findAll().find(_.name == "Wiki Loves Earth").get
        contest.monumentIdTemplate must beNone

        val page = get("/contests", user)
        // (the apostrophe of "contest's" is escaped in the page)
        page must beMatching(
          """(?s).*UkrainianNaturalHeritageSite\s*<span class="text-muted">\(the default of this contest\S*s campaign, or of its type and country\)</span>.*""")
      }
    }

    "show an admin's own template as it is" in {
      testDbApp { implicit app =>
        val user = root()
        TestData.insertContest("Wiki Loves Monuments", 2025, "Ukraine",
          monumentIdTemplate = Some("Custom template"))
        val page = get("/contests", user)
        page must contain("Custom template")
        // the row's note, not the add form's help, which says the same in other words
        page must not contain "or of its type and country)</span>"
      }
    }

    "offer Update monuments for a contest whose campaign has a template" in {
      testDbApp { implicit app =>
        val wle = TestData.insertContest("Wiki Loves Earth", 2025, "Ukraine")
        get(s"/contest/${wle.getId}/images", admin(wle)) must contain("update-monuments-btn")
      }
    }

    "not offer Update monuments for a contest of no known campaign" in {
      testDbApp { implicit app =>
        val other = TestData.insertContest("Wiki Loves Earth", 2025, "Ukraine Int")
        get(s"/contest/${other.getId}/images", admin(other)) must not contain "update-monuments-btn"
      }
    }

    "offer round regions for the campaign's country, including country codes" in {
      testDbApp { implicit app =>
        val controller = app.injector.instanceOf[ContestController]
        val coded = TestData.insertContest("Wiki Loves Earth", 2025, "ua")
        val campaign = TestData.insertContest("Custom", 2025, "Custom", campaign = Some("wle-UA"))
        val german = TestData.insertContest("Wiki Loves Monuments", 2025, "Ukraine", campaign = Some("wlm-de"))
        controller.regions(coded.getId) must not(beEmpty)
        controller.regions(campaign.getId) === controller.regions(coded.getId)
        controller.regions(german.getId) must beEmpty
      }
    }

    "be the campaign config's in an import's params" in {
      // the import job runs inline: over a fake Commons, never the live one (testing §5.3)
      // a category of the example's own, which no file is in
      val source = Unique.name("Category:Wlxjury test category that does not exist")
      testDbAppFaking(Fakes.offline.owning(source)) { implicit app =>
        val wlm = TestData.insertContest("Wiki Loves Monuments", 2025, "Ukraine")
        val result = route(app,
          FakeRequest(POST, s"/contest/${wlm.getId}/importimages")
            .withSession(Secured.UserName -> admin(wlm).email)
            .withFormUrlEncodedBody("source" -> source, "list" -> "",
              "action" -> "import.files")
            .withCSRFToken)
          .get
        status(result) === SEE_OTHER

        val job = JobJdbc.latestBySubjects(ImageImportHandler.Kind, "contest", Seq(wlm.getId)).get(wlm.getId)
        job.map(ImageImportHandler.paramsOf(_).monumentIdTemplate) must beSome(Some("Monument Ukraine"))
      }
    }
  }
}
