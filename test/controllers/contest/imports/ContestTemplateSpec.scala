package controllers
package contest.imports

import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import services.imports.ImageImportHandler
import services.jobs.JobJdbc
import testkit.ScopedAppDbSpec
import testkit.SharedWikimedia.Fakes
import testkit.{TestData, Unique}

/** A contest's monument id template: the admin's, else its campaign config's, read when it
  * is used, never written for it.
  */
class ContestTemplateSpec extends ScopedAppDbSpec with ContestTemplateRequests {

  "a contest's monument id template [A-13]" should {

    "show an admin's own template as it is" in {
      testDbApp { implicit app =>
        val user = root()
        // a type of the example's own: root's contests page of it lists only its contest; a name no contest type
        // has, so the campaign is named (its config has a template, the note the page must not show)
        val kind = Unique.name("Wiki Loves Monuments")
        TestData.insertContest(kind, 2025, "Ukraine", monumentIdTemplate = Some("Custom template"),
          campaign = Some("wlm-ua"))
        val page = get(s"/contests?contestType=${kind.replace(' ', '+')}&year=2025", user)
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
