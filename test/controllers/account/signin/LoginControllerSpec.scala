package controllers
package account.signin

import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.{User, UserContestJdbc}
import modules.SignInExecutionContext
import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import org.specs2.mock.Mockito
import play.api.Application
import play.api.i18n.Messages
import play.api.i18n.{Lang, MessagesApi}
import play.api.mvc._
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc.SQL
import services.PasswordHasher
import services.{SMTPOrWikiMail, UserService}
import testkit.AppDbSpec
import testkit.CleanTablesEachExample
import testkit.SerialGroup
import testkit.TestData
import testkit.Unique

import java.net.URLEncoder
import scala.concurrent.Future

class LoginControllerSpec extends AppDbSpec with Results with Mockito with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "empties the tables before each example (CleanTablesEachExample)"

  override protected def cleanTablesReason: String =
    "the login page's text for an installation without accounts is shown only on a database without any"

  private def userService(implicit app: Application) =
    new UserService(mock[SMTPOrWikiMail], app.configuration, tx = PoolTxRunner)
  private def signIn(implicit app: Application) = app.injector.instanceOf[SignInExecutionContext]

  private def login(implicit app: Application) =
    new LoginController(userService, Helpers.stubControllerComponents(), signIn, tx = PoolTxRunner)

  /** With the app's messages, for the pages' text. */
  private def appLogin(implicit app: Application) =
    new LoginController(userService, app.injector.instanceOf[ControllerComponents], signIn, tx = PoolTxRunner)

  /** The start page in the session a sign-in made: a sign-in always redirects (303) to it, or to
    * its returnTo, never answering its POST with a page (a reload posted it again).
    */
  private def startPage(signedIn: Future[Result])(implicit app: Application) = {
    redirectLocation(signedIn) must beSome("/")
    route(app,
      FakeRequest(GET, "/").withHeaders(ACCEPT -> "text/html")
        .withSession(session(signedIn).data.toSeq: _*))
      .get
  }

  "auth [J-02]" should {
    "fail empty request" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val result = login.auth().apply(FakeRequest().withCSRFToken)
        status(result) === BAD_REQUEST
      }
    }

    "fail when no users" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val result = login
          .auth()
          .apply(
            FakeRequest()
              .withHeaders(
                "login" -> "qwerty",
                "password" -> "1234"
              )
              .withCSRFToken)

        status(result) === BAD_REQUEST
      }
    }

    "keep the login page, with its error, for a wrong password [J-03]" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val email = Unique.email("qwerty", "dot.com")
        TestData.createAccount(
          User("name", email, password = Some(PasswordHasher.default.hash("strong"))))

        val result = login
          .auth()
          .apply(
            FakeRequest()
              .withFormUrlEncodedBody(
                "login" -> email,
                "password" -> "1234"
              )
              .withCSRFToken)

        status(result) === BAD_REQUEST
        val page = contentAsString(result)
        // this controller renders message keys (no messages file): the form's error, in its alert
        page must contain("role=\"alert\"")
        page must contain("invalid.user.or.password")
        page must contain("name=\"password\"")
        session(result).get(Secured.UserName) must beNone
      }
    }

    "no rights" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val email = Unique.email("qwerty", "dot.com")
        TestData.createAccount(
          User("name", email, password = Some(PasswordHasher.default.hash("strong"))))
        val result = appLogin
          .auth()
          .apply(
            FakeRequest()
              .withFormUrlEncodedBody(
                "login" -> email,
                "password" -> "strong"
              )
              .withCSRFToken)

        session(result).get(Secured.UserName) === Some(email)
        // the denial page, saying whom to ask, not a redirect to /error
        val start = startPage(result)
        status(start) === FORBIDDEN
        contentAsString(start) must contain("If you need access, ask your contest admin.")
      }
    }

    "root rights" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val email = Unique.email("qwerty", "dot.com")
        TestData.createAccount(
          User("name",
            email,
            password = Some(PasswordHasher.default.hash("strong")),
            isRoot = true)
        )
        val result = login
          .auth()
          .apply(
            FakeRequest()
              .withFormUrlEncodedBody(
                "login" -> email,
                "password" -> "strong"
              )
              .withCSRFToken)

        status(result) === SEE_OTHER
        redirectLocation(startPage(result)) === Some("/contests")
      }
    }

    "return to the requested local page after signing in [J-07]" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val email = Unique.email("return", "dot.com")
        TestData.createAccount(
          User("name", email, password = Some(PasswordHasher.default.hash("strong"))))

        val result = login.auth().apply(
          FakeRequest()
            .withFormUrlEncodedBody(
              "login" -> email,
              "password" -> "strong",
              "returnTo" -> "/contest/628/files"
            )
            .withCSRFToken
        )

        status(result) === SEE_OTHER
        header(LOCATION, result) === Some("/contest/628/files")
        session(result).get(Secured.UserName) === Some(email)
      }
    }

    // a regression test: inCurrentContest picks an active membership, so it also passes
    // without auth's permitted fallback
    "(regression) start in the contest where the user is an active member, never a deactivated one" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val Seq(contest, other) = newContests(2)
        val juror = TestData.createAccount(User("Juror", Unique.email("juror", "dot.com"), None, Set("jury"),
          Some(PasswordHasher.default.hash("strong")), contest.id))
        TestData.addMembership(juror.getId, other.getId, User.NO_ROLE)

        val result = appLogin.auth().apply(
          FakeRequest().withFormUrlEncodedBody("login" -> juror.email, "password" -> "strong").withCSRFToken
        )

        // a juror of the first contest without a round yet: the page saying so, not a denial
        session(result).get(Secured.CurrentContestId) === Some(contest.getId.toString)
        val start = startPage(result)
        status(start) === OK
        contentAsString(start) must contain("No round configured yet.")
      }
    }

    "deny a user whose memberships are all deactivated, saying so" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val Seq(contest, other) = newContests(2)
        val former = TestData.createAccount(User("Former", Unique.email("former", "dot.com"), None, Set(User.NO_ROLE),
          Some(PasswordHasher.default.hash("strong")), contest.id))
        TestData.addMembership(former.getId, other.getId, User.NO_ROLE)

        val result = appLogin.auth().apply(
          FakeRequest().withFormUrlEncodedBody("login" -> former.email, "password" -> "strong").withCSRFToken
        )

        val start = startPage(result)
        status(start) === FORBIDDEN
        contentAsString(start) must contain("Your membership in this contest has been deactivated.")
        val signedIn = Secured.inCurrentContest(User.findById(former.getId).get, None)
        Secured.denialLogLine(signedIn, FakeRequest(POST, "/auth"),
          Secured.denialOf(Secured.RolePermission(Secured.ViewerRoles)), "0a1b2c3d") must
          endWith("reason=membership_inactive")
      }
    }

    "ignore an external return URL after signing in [J-07]" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val email = Unique.email("root-return", "dot.com")
        TestData.createAccount(
          User(
            "root",
            email,
            password = Some(PasswordHasher.default.hash("strong")),
            roles = Set(User.ROOT_ROLE)
          )
        )

        val result = login.auth().apply(
          FakeRequest()
            .withFormUrlEncodedBody(
              "login" -> email,
              "password" -> "strong",
              "returnTo" -> "https://evil.example/"
            )
            .withCSRFToken
        )

        status(result) === SEE_OTHER
        redirectLocation(startPage(result)) === Some("/contests")
      }
    }

  }

  "a request without a session [J-07]" should {
    "go to the login page, which comes back to a GET's page" in {
      testDbApp { implicit app =>
        val page = route(app, FakeRequest(GET, "/contest/628/files?page=2")).get
        status(page) === SEE_OTHER
        redirectLocation(page) === Some(routes.LoginController.login(Some("/contest/628/files?page=2")).url)
        redirectLocation(page) === Some("/auth?returnTo=%2Fcontest%2F628%2Ffiles%3Fpage%3D2")

        val post = route(app, FakeRequest(POST, "/admin/setround").withHeaders("Csrf-Token" -> "nocheck")).get
        status(post) === SEE_OTHER
        redirectLocation(post) === Some("/auth")
      }
    }
  }

  "the error page [S-05]" should {
    "show only known messages, never the link's text" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val juror =
          TestData.createAccount(
            User("Juror", Unique.email("juror", "dot.com"), None, Set("jury"), Some("hash"), contest.id))

        def errorPage(message: String) = {
          val result = route(app,
            FakeRequest(GET, s"/error?message=${URLEncoder.encode(message, "UTF-8")}")
              .withSession(Secured.UserName -> juror.email))
            .get
          (status(result), contentAsString(result))
        }

        val (arbitraryStatus, arbitrary) = errorPage("Your account is suspended, call +1 555 0100")
        arbitraryStatus === OK
        arbitrary must not(contain("suspended"))
        arbitrary must contain("Something went wrong.")

        errorPage("no.round.yet")._2 must contain("No round configured yet.")
      }
    }

    "keep the apostrophes of a French message (MessageFormat drops a single one)" in {
      testDbApp { implicit app =>
        val messages = app.injector.instanceOf[MessagesApi]
        messages("no.round.yet")(Lang("fr")) must contain("l'administrateur du concours configure l'outil")
      }
    }

    "send a juror without an active round to a page saying so [J-08]" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val juror =
          TestData.createAccount(
            User("Juror", Unique.email("juror", "dot.com"), None, Set("jury"), Some("hash"), contest.id))

        val result = route(app, FakeRequest(GET, "/").withSession(Secured.UserName -> juror.email)).get
        status(result) === OK
        contentAsString(result) must contain("No round configured yet.")
      }
    }
  }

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

  "signing in [J-02]" should {
    "put the account's auth version in the session, which a later version refuses" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val email = Unique.email("versioned", "dot.com")
        val root = TestData.createAccount(User("root", email,
          password = Some(PasswordHasher.default.hash("strong")), isRoot = true))
        SQL("UPDATE users SET auth_version = 3 WHERE id = ?").bind(root.getId).update.apply()
        val result = login.auth().apply(
          FakeRequest().withFormUrlEncodedBody("login" -> email, "password" -> "strong").withCSRFToken)
        session(result).get(Secured.AuthVersion) === Some("3")
        Secured.sessionUser(email, None, Some("3"), None) must beSome
        Secured.sessionUser(email, None, None, None) must beNone
      }
    }
  }

  "the sign-in page" should {
    "name the product WLX Jury, one name untranslated, in its title and heading, the wordmark above the form" in {
      testDbApp { implicit app =>
        val messages = app.injector.instanceOf[MessagesApi]
        val doc = Jsoup.parse(contentAsString(route(app, FakeRequest(GET, "/auth").withCSRFToken).get))
        forall(Seq("en", "fr", "uk", "ru"))(l => messages("application.name")(Lang(l)) === "WLX Jury") and
          (doc.title === "WLX Jury") and
          // the title's second word is the translated one, as the wordmark's
          forall(Seq("en", "fr", "uk", "ru"))(l =>
            messages("application.title")(Lang(l)) === "WLX " + messages("application.brand.suffix")(Lang(l))) and
          (doc.select("h1").size === 1) and
          (doc.select("nav .wlx-wordmark").size === 0) and
          // the wordmark: its mark is named "WLX" for a screen reader, the name's second word follows
          (doc.select("h1 .wlx-wordmark .wlx-wm-mark[role=img]").attr("aria-label") === "WLX") and
          (doc.select("h1 .wlx-wordmark .wlx-wm-name").text === "Jury") and
          (doc.select("h1 .wlx-wordmark svg[aria-hidden=true]").size === 3) and
          // sentence case, as the other buttons
          (doc.select("button#submit").text === "Sign in")
      }
    }

    "carry the one wordmark h1, translated, and no brand in the navbar, on every signed-out page" in {
      testDbApp { implicit app =>
        val messagesApi = app.injector.instanceOf[MessagesApi]
        val lc = login
        implicit val flash: Flash = Flash()
        implicit val req: RequestHeader = FakeRequest(GET, "/").withCSRFToken
        forall(Seq("en", "uk")) { l =>
          implicit val messages: Messages = messagesApi.preferred(Seq(Lang(l)))
          val suffix = messages("application.brand.suffix")
          val pages = Seq(
            "sign-in" -> views.html.login(lc.loginForm),
            "invitation" -> views.html.invitation(lc.setPasswordForm, hadPassword = false, purpose = "invitation"),
            "setup" -> views.html.setup(lc.setupForm),
            "invalid link" -> views.html.accountLinkInvalid(),
            "email change" -> views.html.emailConfirm(Some("t"), "a@example.org"))
          forall(pages) { case (name, html) =>
            val doc = Jsoup.parse(html.body)
            (doc.select("h1").size aka s"$name h1s in $l" must_== 1) and
              (doc.select("h1 .wlx-wordmark .wlx-wm-mark[role=img]").attr("aria-label") aka name must_== "WLX") and
              (doc.select("h1 .wlx-wordmark .wlx-wm-name").text aka name must_== suffix) and
              (doc.select("nav .wlx-wordmark").size aka s"$name navbar brand" must_== 0) and
              // no empty bar (a lone border) above the wordmark: the theme switch is the page's own
              (doc.select("nav").size aka s"$name navbar" must_== 0) and
              (name != "sign-in" || doc.select(
                "#theme-switch button").size == 3 aka s"$name theme switch" must beTrue) and
              (doc.title aka s"$name title in $l" must_== "WLX " + suffix)
          }
        }
      }
    }

    "name the product in the account mails, as plain text with the link on a line of its own" in {
      testDbApp { implicit app =>
        val messages = app.injector.instanceOf[MessagesApi]
        val link = "https://jury.example.org/invitation/abc"
        val mails = Seq("invitation.subject.tool" -> Nil, "invitation.body.tool" -> Seq(link, 7, "Anna Admin"),
          "password.link.subject" -> Nil, "password.link.body" -> Seq(link, 7),
          "email.change.subject" -> Nil, "email.change.body" -> Seq(link, 24, "jury.example.org"),
          "email.changed.subject" -> Nil, "email.changed.body" -> Seq("new@example.org"),
          "email.changed.by.admin.body" -> Seq("n***@example.org", "Anna Admin", "jury.example.org"))
        forall(for (l <- Seq("en", "fr", "uk", "ru"); (key, args) <- mails) yield (l, key, args)) {
          case (l, key, args) =>
            val text = messages(key, args: _*)(Lang(l))
            (text must contain("WLX Jury")) and (text must not(contain("<"))) and
              ((!args.headOption.contains(link) || text.split("\n").contains(link)) must beTrue)
        }
      }
    }
  }
}
