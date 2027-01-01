package controllers
package account.signin

import db.scalikejdbc.{AccountChangeJdbc, AccountTokenJdbc, User, UserContestJdbc, UserIdentity, UserIdentityJdbc}
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.inject.bind
import play.api.mvc.{Result, Session}
import play.api.test.FakeRequest
import security.ProductionFilters
import services.oauth.{ExternalProfile, OAuthProviders}
import services.{Passwords, SendMail}
import testkit.{CsrfTestApp, RecordingMailOff, ScopedAppDbSpec, SerialGroup, Unique}

import scala.concurrent.Future

/** The application of an installation with Wikimedia's sign-in alone, as Toolforge needs it: nobody needs a password,
  * whose hash would be an error ([[services.Passwords.Off]]), and nothing asks for a mail. The requests go through the
  * application's router and filters; the provider is a fake, and the mailer keeps what it is asked for. What the
  * application itself binds is [[SignInBindingsSpec]]'s, and that nothing but the root's wiring knows bcrypt, the SMTP
  * mailer and Google's provider is `security.access.AccountModulesSpec`'s.
  */
class WithoutPasswordsAndMailSpec extends ScopedAppDbSpec with FakeOAuth with SerialGroup {

  override protected def serialReason: String =
    "starts an application of its own, with passwords and mail off, on the shared database"

  private val OnlyWikimedia = Map[String, Any](
    "wlxjury.allowedHosts" -> Host,
    "wlxjury.auth.passwords" -> "off",
    "wlxjury.auth.mail" -> "off",
    "oauth.wikimedia.clients" -> Seq(Map("host" -> Host, "clientId" -> "wm-client", "clientSecret" -> "wm-secret")))

  private def visit(path: String, session: Session)(implicit app: Application): Future[Result] =
    route(app, get(path, session = session)).get

  private def send(path: String, session: Session, form: (String, String)*)(implicit
      app: Application): Future[Result] = {
    val token = CsrfTestApp.token(app)
    route(app,
      FakeRequest(POST, path).withHeaders(HOST -> Host)
        .withSession((session.data + ("csrfToken" -> token)).toSeq: _*)
        .withFormUrlEncodedBody(form :+ ("csrfToken" -> token): _*))
      .get
  }

  private def page(result: Future[Result]): Document = Jsoup.parse(contentAsString(result))

  /** From a page's link to Wikimedia and back; the session after it. */
  private def throughWikimedia(link: String, session: Session)(implicit app: Application): Session = {
    val left = sessionSet(visit(link, session))
    sessionSet(visit(s"/oauth/wikimedia/callback?${good(left.data)}", left))
  }

  "an installation without passwords and mail" should {

    "sign a person in with Wikimedia, who adds another and lets them in by a link to share" in {
      val wikimedia = new FakeProvider(OAuthProviders.Wikimedia)
      val mail = new RecordingMailOff
      ProductionFilters.withAppWith(OnlyWikimedia, bind[SendMail].toInstance(mail),
        bind[OAuthProviders].toInstance(new OAuthProviders(Seq(wikimedia)))) { implicit app =>
        val contest = newContest()
        val admin = person("Admin", Unique.email("admin"), contest.id, "admin", password = None,
          wiki = Some(Unique.wikiName("Admin")))
        val adminSubject = Unique.tag()
        UserIdentityJdbc.create(UserIdentity(OAuthProviders.Wikimedia, adminSubject, admin.getId)): Unit
        wikimedia.profile = ExternalProfile(OAuthProviders.Wikimedia, adminSubject, username = admin.wikiAccount)

        val signInPage = page(visit("/auth", Session()))
        val adminSession = throughWikimedia(signInPage.select("#oauth-wikimedia").attr("href"), Session())

        actsAs(adminSession) === Some(admin.getId)
        val email = Unique.email("new")
        val added = send(routes.UserController.saveUser().url, adminSession, "id" -> "0", "fullname" -> "New",
          "email" -> email, "contest" -> contest.getId.toString, "roles" -> "jury", "sendInvitation" -> "true")
        // answered before the account is looked for
        status(added) === SEE_OTHER
        val juror = User.findByEmail(email).head
        val shared = page(send(routes.UserController.shareInvitation(juror.getId, contest.getId).url, adminSession))
        val link = shared.select("#shared-link").attr("value")

        val subject = Unique.tag()
        wikimedia.profile =
          ExternalProfile(OAuthProviders.Wikimedia, subject, username = Some(Unique.wikiName("New")))
        val opened = visit(link.stripPrefix(s"https://$Host"), Session())
        val invitation = page(opened)
        val jurorSession =
          throughWikimedia(invitation.select("#oauth-wikimedia").attr("href"), sessionSet(opened))

        (app.injector.instanceOf[Passwords] must beAnInstanceOf[Passwords.Off]) and
          (signInPage.select("input[type=password]").size === 0) and
          (link must startWith(s"https://$Host/invitation/")) and
          (invitation.select("input[type=password]").size === 0) and
          (actsAs(jurorSession) === Some(juror.getId)) and
          (jurorSession.get(Secured.CurrentContestId) === Some(contest.getId.toString)) and
          (UserIdentityJdbc.find(OAuthProviders.Wikimedia, subject).map(_.userId) === Some(juror.getId)) and
          (UserContestJdbc.find(juror.getId, contest.getId) must beSome) and
          (AccountTokenJdbc.findByUser(juror.getId).filter(_.live) must beEmpty) and
          (User.findById(juror.getId).flatMap(_.password) must beNone) and
          (AccountChangeJdbc.findByUser(juror.getId, None, 10).flatMap(_.mailSent).filter(identity) must beEmpty) and
          (mail.sent must beEmpty)
      }
    }
  }
}
