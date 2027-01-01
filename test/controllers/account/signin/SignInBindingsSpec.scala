package controllers
package account.signin

import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import security.ProductionFilters
import services.oauth.OAuthProviders
import services.{PasswordHasher, Passwords}
import testkit.{AccountTestSupport, ScopedAppDbSpec, SerialGroup, TestPasswords, Unique}

/** What `modules.AppModule` binds for signing in, by the installation's configuration. */
class SignInBindingsSpec extends ScopedAppDbSpec with AccountTestSupport with SerialGroup {

  override protected def serialReason: String =
    "starts an application of its own, with passwords off, on the shared database"

  private val Host = "jury.example.org"

  private val WikimediaOnly = Map[String, Any](
    "wlxjury.allowedHosts" -> Host,
    "wlxjury.auth.passwords" -> "off",
    "oauth.wikimedia.clients" -> Seq(Map("host" -> Host, "clientId" -> "wm-client", "clientSecret" -> "wm-secret")))

  "the application" should {

    "have the JVM's one hasher, and no provider without a client" in testDbApp { implicit app =>
      (app.injector.instanceOf[Passwords] must beTheSameAs(PasswordHasher.default: Passwords)) and
        (app.injector.instanceOf[OAuthProviders].all must beEmpty)
    }

    "have no hasher with passwords off, nor Google without its client, and refuse a right password" in {
      ProductionFilters.withAppWith(WikimediaOnly) { implicit app =>
        val user = account(Unique.email("off"), None, "jury", verified = true)
        val page = route(app, FakeRequest(GET, "/auth").withHeaders(HOST -> Host)).get
        implicit val mat: Materializer = app.materializer
        val refused = call(app.injector.instanceOf[LoginController].auth(),
          FakeRequest(POST, "/auth").withHeaders(HOST -> Host)
            .withFormUrlEncodedBody("login" -> user.email, "password" -> TestPasswords.Secret).withCSRFToken)
        (app.injector.instanceOf[Passwords] must beAnInstanceOf[Passwords.Off]) and
          (app.injector.instanceOf[OAuthProviders].all.map(_.id) === Seq(OAuthProviders.Wikimedia)) and
          (Jsoup.parse(contentAsString(page)).select("a[id^=oauth-]").eachAttr("id").toArray.toSeq ===
            Seq("oauth-wikimedia")) and
          (status(refused) === BAD_REQUEST) and (session(refused).get(Secured.AccountId) must beNone)
      }
    }
  }
}
