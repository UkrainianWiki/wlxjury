package controllers
package site.assets

import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.{PasswordUse, User, UserContestJdbc}
import modules.BlockingExecutionContext
import org.apache.pekko.stream.Materializer
import org.mockito.{ArgumentMatchersSugar, IdiomaticMockito}
import play.api.Application
import play.api.mvc.{ControllerComponents, Cookie, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import services.{PasswordHasher, SMTPOrWikiMail, UserService}
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.ScopedAppDbSpec
import testkit.TestData
import testkit.TestPasswords
import testkit.Unique

import scala.concurrent.Future

/** The colour mode switch (UserController.setTheme, `POST /theme`): a POST with the CSRF
  * token, through the router and the filters as in production, that stores light, dark or
  * auto in the signed-in user's own row and in the theme cookie, and goes back to a local
  * page. Signing in and saving the own profile set the cookie from the user's row.
  */
class ThemeSwitchSpec extends ScopedAppDbSpec with IdiomaticMockito with ArgumentMatchersSugar {

  /** What [[setUp]] built: the two contests' ids and the accounts' emails, each the example's own. */
  private final case class World(ten: Long, twenty: Long, email: String, otherEmail: String, rootEmail: String,
      loneEmail: String)

  /** Tina, a juror of the first contest and organizer of the second (the session in the first); Omar, a juror of
    * the first; a root user without a contest; and a user who is in no contest.
    */
  private def setUp(): World = {
    val Seq(ten, twenty) = newContests(2).map(_.getId)
    val w = World(ten, twenty, Unique.email("tina"), Unique.email("omar"), Unique.email("root"), Unique.email("lone"))
    val tina =
      TestData.createAccount(User(w.email, w.email, None, Set("jury"), Some(TestPasswords.secretHash), Some(ten)))
    TestData.addMembership(tina.getId, twenty, "organizer")
    TestData.createAccount(
      User(w.otherEmail, w.otherEmail, None, Set("jury"), Some(TestPasswords.secretHash), Some(ten)))
    TestData.createAccount(User(w.rootEmail, w.rootEmail, password = Some(TestPasswords.secretHash), isRoot = true))
    TestData.createAccount(User(w.loneEmail, w.loneEmail, password = Some(TestPasswords.secretHash)))
    w
  }

  private def themeOf(userEmail: String): Option[String] = User.findByEmail(userEmail).head.theme

  /** A signed-in browser's POST: a session cookie (which makes the CSRF filter check it), the
    * session's CSRF token and, if given, the contest (Tina in the first unless given).
    */
  private def post(app: Application, path: String, sessionToken: String, w: World)(as: String = w.email,
      contest: Option[String] = Some(w.ten.toString), body: Seq[(String, String)]): Future[Result] =
    route(app,
      FakeRequest(POST, path)
        .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
        .withSession(Seq(Secured.UserName -> as, "csrfToken" -> sessionToken) ++
          contest.map(Secured.CurrentContestId -> _): _*)
        .withFormUrlEncodedBody(body: _*))
      .get

  private def themeCookie(result: Future[Result]): Option[Cookie] = cookies(result).get(Theme.CookieName)

  "the theme switch [J-30]" should {

    "be refused without the CSRF token, or with a forged one, changing nothing" in {
      withCsrfApp { app =>
        val w = setUp()
        val missing = post(app, "/theme", token(app), w)(body = Seq("theme" -> "dark"))
        status(missing) === FORBIDDEN
        themeCookie(missing) must beNone
        val forged = post(app, "/theme", token(app), w)(body = Seq("theme" -> "dark", "csrfToken" -> "forged"))
        status(forged) === FORBIDDEN
        themeCookie(forged) must beNone
        themeOf(w.email) must beNone
      }
    }

    "treat a signed-out POST as other POSTs, changing nothing" in {
      withCsrfApp { app =>
        val w = setUp()
        def signedOut(path: String) =
          route(app,
            FakeRequest(POST, path).withHeaders(ACCEPT -> "text/html")
              .withFormUrlEncodedBody("theme" -> "dark"))
            .get
        val theme = signedOut("/theme")
        val switch = signedOut(s"/switch-contest/${w.twenty}")
        status(theme) === status(switch)
        redirectLocation(theme) === redirectLocation(switch)
        themeCookie(theme) must beNone
        // signed out, no account's theme is stored: none of the example's
        Seq(w.email, w.otherEmail, w.rootEmail, w.loneEmail).flatMap(themeOf) must beEmpty
      }
    }

    "store the mode in the user's own row and the cookie, and go back to the local page" in {
      withCsrfApp { app =>
        val w = setUp()
        val sessionToken = token(app)
        val result = post(app, "/theme", sessionToken, w)(body = Seq("theme" -> "dark", "csrfToken" -> sessionToken,
          "returnTo" -> s"/contest/${w.ten}/files?page=2",
          // a user id in the form changes nothing: only the session's user is updated
          "id" -> User.findByEmail(w.otherEmail).head.getId.toString))
        status(result) === SEE_OTHER
        redirectLocation(result) === Some(s"/contest/${w.ten}/files?page=2")
        themeOf(w.email) === Some("dark")
        themeOf(w.otherEmail) must beNone

        val cookie = themeCookie(result)
        cookie.map(_.value) === Some("dark")
        cookie.map(_.path) === Some("/")
        cookie.flatMap(_.sameSite) === Some(Cookie.SameSite.Lax)
        cookie.map(_.httpOnly) === Some(false)
        cookie.exists(_.maxAge.exists(_ >= 30 * 24 * 3600)) must beTrue
        // the test config's session cookie is not secure, so neither is this one
        cookie.map(_.secure) === Some(false)

        // the session's contest stays as it was
        session(result).get(Secured.CurrentContestId) must beNone.or(beSome(w.ten.toString))

        val auto = post(app, "/theme", sessionToken, w)(body = Seq("theme" -> "auto", "csrfToken" -> sessionToken))
        status(auto) === SEE_OTHER
        themeOf(w.email) === Some("auto")
        themeCookie(auto).map(_.value) === Some("auto")
      }
    }

    "go to the start page for an external, protocol-relative or missing returnTo" in {
      withCsrfApp { app =>
        val w = setUp()
        val sessionToken = token(app)
        forall(Seq(Some("https://evil.example/"), Some("//evil.example/x"), Some("/\\evil.example"), None)) {
          returnTo =>
            val result = post(app, "/theme", sessionToken, w)(
              body = Seq("theme" -> "light", "csrfToken" -> sessionToken) ++ returnTo.map("returnTo" -> _))
            status(result) === SEE_OTHER
            redirectLocation(result) === Some(routes.LoginController.index.url)
            themeCookie(result).map(_.value) === Some("light")
        }
      }
    }

    "change nothing for a value other than light, dark or auto" in {
      withCsrfApp { app =>
        val w = setUp()
        val sessionToken = token(app)
        User.updateTheme(User.findByEmail(w.email).head.getId, Theme.Dark)
        forall(Seq(Some("purple"), Some("\"><script>alert(1)</script>"), Some("DARK"), Some(""), None)) { value =>
          val result = post(app, "/theme", sessionToken, w)(
            body = Seq("csrfToken" -> sessionToken, "returnTo" -> s"/contest/${w.ten}/files") ++ value.map("theme" -> _))
          status(result) === SEE_OTHER
          redirectLocation(result) === Some(s"/contest/${w.ten}/files")
          themeCookie(result) must beNone
          themeOf(w.email) === Some("dark")
        }
      }
    }

    "work for root without a contest and for a user in no contest" in {
      withCsrfApp { app =>
        val w = setUp()
        val sessionToken = token(app)
        val root = post(app, "/theme", sessionToken, w)(as = w.rootEmail, contest = None,
          body = Seq("theme" -> "dark", "csrfToken" -> sessionToken))
        status(root) === SEE_OTHER
        themeOf(w.rootEmail) === Some("dark")
        themeCookie(root).map(_.value) === Some("dark")
        session(root).get(Secured.CurrentContestId) must beNone

        val lone = post(app, "/theme", sessionToken, w)(as = w.loneEmail, contest = None,
          body = Seq("theme" -> "light", "csrfToken" -> sessionToken, "returnTo" -> "/users/edit/1"))
        status(lone) === SEE_OTHER
        redirectLocation(lone) === Some("/users/edit/1")
        themeOf(w.loneEmail) === Some("light")
      }
    }

    "be offered by the navbar as a POST form with the token and this page to come back to" in {
      withCsrfApp { app =>
        val w = setUp()
        val page = route(app,
          FakeRequest(GET, "/users/edit/" + User.findByEmail(w.email).head.getId)
            .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> w.email, Secured.CurrentContestId -> w.ten.toString,
              "csrfToken" -> token(app))
            .withCookies(Cookie(Theme.CookieName, "dark")))
          .get
        status(page) === OK
        val html = contentAsString(page)
        val form = html.substring(html.indexOf("""id="theme-switch""""))
        html must contain("""<form method="post" action="/theme"""")
        form must contain("""name="csrfToken"""")
        form must contain("""name="returnTo" value="/users/edit/""")
        form must contain("""name="theme" value="light" class="dropdown-item">""")
        form must contain("""name="theme" value="dark" class="dropdown-item active" aria-current="true">""")
        form must contain("""name="theme" value="auto" class="dropdown-item">""")
        html.split("""name="theme" value=""").length === 4
      }
    }

    "be an icon button left of the profile menu, the current mode's, not in the profile menu" in {
      withCsrfApp { app =>
        val w = setUp()
        forall(Seq("light" -> "sun-fill", "dark" -> "moon-stars-fill", "auto" -> "circle-half")) { case (mode, icon) =>
          val page = route(app,
            FakeRequest(GET, "/users/edit/" + User.findByEmail(w.email).head.getId)
              .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
              .withSession(Secured.UserName -> w.email, Secured.CurrentContestId -> w.ten.toString,
                "csrfToken" -> token(app))
              .withCookies(Cookie(Theme.CookieName, mode)))
            .get
          val html = contentAsString(page)
          val toggle = html.substring(html.indexOf("""id="theme-menu""""),
            html.indexOf("</button>", html.indexOf("""id="theme-menu"""")))
          // the Appearance menu: the mode and the set the page shows (the contest is no WLM or WLE: Codex)
          val label = "Appearance: " + Map("light" -> "Light", "dark" -> "Dark", "auto" -> "System")(mode) +
            ", Wikimedia Codex"
          toggle must contain(s"""title="$label"""")
          toggle must contain(
            s"""<i class="bi bi-$icon" aria-hidden="true"></i><span class="visually-hidden">$label</span>""")
          html must contain("""<ul class="dropdown-menu dropdown-menu-end" aria-labelledby="theme-menu">""")
          // the switch, then the profile menu with the profile link and signing out only
          val profileMenu = html.substring(html.indexOf("bi-person-fill"))
          html.indexOf("""id="theme-switch"""") must be_<(html.indexOf("bi-person-fill"))
          profileMenu must contain("/logout")
          profileMenu must not(contain("""action="/theme""""))
        }
      }
    }
  }

  "signing in [J-30]" should {

    "set the theme cookie from the user's row" in {
      testDbApp { implicit app =>
        val w = setUp()
        User.updateTheme(User.findByEmail(w.email).head.getId, Theme.Dark)
        val result = route(app,
          FakeRequest(POST, "/auth")
            .withFormUrlEncodedBody("login" -> w.email, "password" -> "secret"))
          .get
        status(result) must be_<(400)
        themeCookie(result).map(_.value) === Some("dark")
      }
    }

    "keep the browser's cookie when the user never chose a mode" in {
      testDbApp { implicit app =>
        val w = setUp()
        val result = route(app,
          FakeRequest(POST, "/auth")
            .withFormUrlEncodedBody("login" -> w.email, "password" -> "secret"))
          .get
        status(result) must be_<(400)
        themeCookie(result) must beNone
      }
    }
  }

  "saving a profile [J-30]" should {

    def save(app: Application, contest: Long, as: String, user: User, theme: Option[String]) =
      route(app,
        FakeRequest(POST, "/users/save")
          .withSession(Secured.UserName -> as, Secured.CurrentContestId -> contest.toString)
          .withFormUrlEncodedBody(Seq(
            "id" -> user.getId.toString,
            "fullname" -> user.fullname,
            "email" -> user.email,
            "contest" -> contest.toString
          ) ++ theme.map("theme" -> _): _*))
        .get

    "store the own profile's mode and set the cookie" in {
      testDbApp { implicit app =>
        val w = setUp()
        val tina = User.findByEmail(w.email).head
        val result = save(app, w.ten, w.email, tina, Some("light"))
        status(result) === SEE_OTHER
        themeOf(w.email) === Some("light")
        themeCookie(result).map(_.value) === Some("light")
      }
    }

    "change nothing for another value, or without the field" in {
      testDbApp { implicit app =>
        val w = setUp()
        val tina = User.findByEmail(w.email).head
        User.updateTheme(tina.getId, Theme.Dark)
        forall(Seq(Some("purple"), None)) { value =>
          val result = save(app, w.ten, w.email, tina, value)
          status(result) === SEE_OTHER
          themeOf(w.email) === Some("dark")
          themeCookie(result) must beNone
        }
      }
    }

    "not touch another user's mode, nor the admin's cookie, when an admin saves their profile" in {
      testDbApp { implicit app =>
        val w = setUp()
        val adminEmail = Unique.email("admin")
        val admin =
          TestData.createAccount(User(adminEmail, adminEmail, None, Set("admin"), Some("hash"), Some(w.ten)))
        val omar = User.findByEmail(w.otherEmail).head
        val result = save(app, w.ten, admin.email, omar, Some("dark"))
        status(result) === SEE_OTHER
        themeOf(w.otherEmail) must beNone
        themeOf(admin.email) must beNone
        themeCookie(result) must beNone
      }
    }

    "drop another value when an admin creates a user, with no error" in {
      testDbApp { implicit app =>
        val w = setUp()
        val adminEmail = Unique.email("admin")
        val admin =
          TestData.createAccount(User(adminEmail, adminEmail, None, Set("admin"), Some("hash"), Some(w.ten)))
        val newEmail = Unique.email("new")
        implicit val mat: Materializer = app.materializer
        // a mailer that sends nothing: a new member may get the contest's greeting
        val controller = new UserController(app.injector.instanceOf[ControllerComponents],
          new UserService(mock[SMTPOrWikiMail], app.configuration, passwords = PasswordUse.On, tx = PoolTxRunner,
            links = new RouteAccountLinks),
          app.injector.instanceOf[BlockingExecutionContext], passwords = PasswordUse.On, tx = PoolTxRunner,
          hasher = PasswordHasher.default)
        val result = call(controller.saveUser(),
          FakeRequest(POST, "/users/save")
            .withSession(Secured.UserName -> admin.email, Secured.CurrentContestId -> w.ten.toString)
            .withFormUrlEncodedBody(
              "id" -> "0", "fullname" -> "New Juror", "email" -> newEmail, "roles" -> "jury",
              "contest" -> w.ten.toString, "theme" -> "a-much-too-long-bogus-theme").withCSRFToken)
        status(result) === SEE_OTHER
        User.findByEmail(newEmail).map(_.theme) === Seq(None)
        themeCookie(result) must beNone
      }
    }

    "show the own profile's mode in its radio buttons, the default with none, and none on another user's" in {
      testDbApp { implicit app =>
        val w = setUp()
        val tina = User.findByEmail(w.email).head
        val own = route(app,
          FakeRequest(GET, "/users/edit/" + tina.getId)
            .withSession(Secured.UserName -> w.email, Secured.CurrentContestId -> w.ten.toString)
            .withCookies(Cookie(Theme.CookieName, "dark")).withCSRFToken)
          .get
        status(own) === OK
        val html = contentAsString(own)
        // a group of its own in the Appearance fieldset, named by its legend
        html must contain("""<legend class="form-label small mb-1">Brightness</legend>""")
        html.indexOf("""<fieldset class="mb-3" id="appearance">""") must be_<(html.indexOf(">Brightness</legend>"))
        html must contain(
          """<input type="radio" class="btn-check" name="theme" id="theme-light" value="light" autocomplete="off">""")
        html must contain(
          """<input type="radio" class="btn-check" name="theme" id="theme-dark" value="dark" autocomplete="off" checked>""")
        html must contain(
          """<input type="radio" class="btn-check" name="theme" id="theme-auto" value="auto" autocomplete="off">""")
        html must contain(
          """<label class="btn btn-outline-secondary" for="theme-auto"><i class="bi bi-circle-half" aria-hidden="true"></i> System</label>""")
        html must not(contain("""<select id="theme""""))

        // none stored and no cookie: the default, dark; the stored mode over the cookie
        def ownPage(cookies: Cookie*) = contentAsString(route(app,
          FakeRequest(GET, "/users/edit/" + tina.getId)
            .withSession(Secured.UserName -> w.email, Secured.CurrentContestId -> w.ten.toString)
            .withCookies(cookies: _*).withCSRFToken)
          .get)
        ownPage() must contain("""id="theme-dark" value="dark" autocomplete="off" checked>""")
        User.updateTheme(tina.getId, Theme.Auto)
        ownPage(Cookie(Theme.CookieName, "light")) must contain(
          """id="theme-auto" value="auto" autocomplete="off" checked>""")

        val adminEmail = Unique.email("admin")
        val admin =
          TestData.createAccount(User(adminEmail, adminEmail, None, Set("admin"), Some("hash"), Some(w.ten)))
        val other = route(app,
          FakeRequest(GET, "/users/edit/" + tina.getId)
            .withSession(Secured.UserName -> admin.email, Secured.CurrentContestId -> w.ten.toString).withCSRFToken)
          .get
        status(other) === OK
        // (the admin's own user menu still has its switch)
        contentAsString(other) must not(contain("""class="btn-check" name="theme""""))
      }
    }
  }

  "the theme cookie [J-30]" should {
    "be Secure when the session cookie is" in {
      implicit val cfg: Map[String, String] = Map("play.http.session.secure" -> "true")
      testDbApp { implicit app =>
        val w = setUp()
        val result = route(app,
          FakeRequest(POST, "/theme")
            .withSession(Secured.UserName -> w.email, Secured.CurrentContestId -> w.ten.toString)
            .withFormUrlEncodedBody("theme" -> "dark"))
          .get
        status(result) === SEE_OTHER
        themeCookie(result).map(_.secure) === Some(true)
      }
    }
  }
}
