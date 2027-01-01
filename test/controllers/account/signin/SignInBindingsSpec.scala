package controllers
package account.signin

import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import security.ProductionFilters
import services.oauth.OAuthProviders
import services.{PasswordHasher, Passwords, SMTPOrWikiMail, SendMail}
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
        (app.injector.instanceOf[OAuthProviders].all must beEmpty) and
        (app.injector.instanceOf[SendMail] must beAnInstanceOf[SMTPOrWikiMail])
    }

    "have no mailer with mail off, and say on the sign-in page who gives a link" in {
      ProductionFilters.withAppWith(Map("wlxjury.allowedHosts" -> Host, "wlxjury.auth.mail" -> "off")) { implicit app =>
        val page = route(app, FakeRequest(GET, "/auth").withHeaders(HOST -> Host)).get
        (app.injector.instanceOf[SendMail] must beTheSameAs(SendMail.Off: SendMail)) and
          (Jsoup.parse(contentAsString(page)).select(".not-a-member").text must endWith(
            "created by contest admins, who give you a link to sign in."))
      }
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
