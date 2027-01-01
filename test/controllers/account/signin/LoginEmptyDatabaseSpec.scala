package controllers
package account.signin

import org.mockito.{ArgumentMatchersSugar, IdiomaticMockito}
import play.api.mvc._
import play.api.test.CSRFTokenHelper._
import play.api.test._
import testkit.AppDbSpec
import testkit.CleanTablesEachExample
import testkit.SerialGroup

/** The login page of an installation without accounts, on a database without any. The rest of the login controller:
  * [[LoginControllerSpec]].
  */
class LoginEmptyDatabaseSpec extends AppDbSpec with Results with IdiomaticMockito with ArgumentMatchersSugar
    with LoginControllers with SerialGroup
    with CleanTablesEachExample {
  override protected def serialReason: String =
    "empties the tables before each example (CleanTablesEachExample)"

  override protected def cleanTablesReason: String =
    "the login page's text for an installation without accounts is shown only on a database without any"

  "the login page [J-02]" should {
    "show the sign-in form on an empty database, never a sign-up (S2, P20)" in {
      testDbApp { implicit app =>
        val page = appLogin.login().apply(FakeRequest(GET, "/auth").withCSRFToken)
        status(page) === OK
        val html = contentAsString(page)
        html must contain("""action="/auth"""")
        html must not(contain("/signup"))
        html must contain("This installation has no accounts yet.")
      }
    }
  }
}
