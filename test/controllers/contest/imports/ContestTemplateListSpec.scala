package controllers
package contest.imports

import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.AppDbSpec
import testkit.CleanTablesEachExample
import testkit.SerialGroup

/** A contest saved by root's form with an empty monument id template: found by its name among every contest, as the
  * form's redirect names none, and its type and country must be its campaign's (Wiki Loves Earth in Ukraine), not
  * the example's own. The other examples, on the example's own contests: [[ContestTemplateSpec]].
  */
class ContestTemplateListSpec extends AppDbSpec with SerialGroup with CleanTablesEachExample
    with ContestTemplateRequests {
  override protected def serialReason: String =
    "empties the tables before each example (CleanTablesEachExample)"

  override protected def cleanTablesReason: String =
    "the contest root's form saved is found by its name among every contest, a campaign's type and country"

  "a contest's monument id template saved by root's form [A-13]" should {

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
  }
}
