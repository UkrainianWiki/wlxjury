package controllers
package account.signin

import db.scalikejdbc.User
import play.api.Application
import play.api.mvc.Result
import play.api.test.FakeRequest
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.ScopedAppDbSpec
import testkit.TestData
import testkit.Unique

import scala.concurrent.Future

/** Signing out and switching the session's contest change the session, so they are POSTs
  * with the CSRF token, through the router and the filters as in production: a link or a
  * GET another site opens does neither.
  */
class SignOutAndSwitchSpec extends ScopedAppDbSpec {

  /** Gina, a juror of one contest and an organizer of another, the session in the first. */
  private final case class Gina(email: String, contest: Long, other: Long)

  private def setUp(): Gina = {
    val Seq(contest, other) = newContests(2)
    val email = Unique.email("gina")
    val gina = TestData.createAccount(User(email, email, None, Set("jury"), Some("hash"), contest.id))
    TestData.addMembership(gina.getId, other.getId, "organizer")
    Gina(email, contest.getId, other.getId)
  }

  /** A signed-in browser's request: a session cookie (which makes the filter check it), the
    * session's CSRF token and Gina's first contest.
    */
  private def send(app: Application, g: Gina, method: String, path: String, sessionToken: String,
      body: (String, String)*): Future[Result] =
    route(app,
      FakeRequest(method, path)
        .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
        .withSession(Secured.UserName -> g.email, Secured.CurrentContestId -> g.contest.toString,
          "csrfToken" -> sessionToken)
        .withFormUrlEncodedBody(body: _*))
      .get

  "signing out [J-06, S-02]" should {

    "not happen on a GET, which shows a button that signs out" in {
      withCsrfApp { app =>
        val g = setUp()
        val page = send(app, g, GET, s"/logout?returnTo=%2Fcontest%2F${g.contest}%2Ffiles", token(app))
        status(page) === OK
        session(page).get(Secured.UserName) must beNone.or(beSome(g.email))
        val html = contentAsString(page)
        html must contain("""<form method="post" action="/logout">""")
        html must contain(s"""name="returnTo" value="/contest/${g.contest}/files"""")
        html must contain("""name="csrfToken"""")
      }
    }

    "be refused without the CSRF token, or with a forged one" in {
      withCsrfApp { app =>
        val g = setUp()
        status(send(app, g, POST, "/logout", token(app))) === FORBIDDEN
        status(send(app, g, POST, "/logout", token(app), "csrfToken" -> "forged")) === FORBIDDEN
      }
    }

    "happen on a POST with the token, back to a local returnTo after signing in" in {
      withCsrfApp { app =>
        val g = setUp()
        val sessionToken = token(app)
        val result = send(app, g, POST, "/logout", sessionToken,
          "csrfToken" -> sessionToken, "returnTo" -> s"/contest/${g.contest}/files?page=2")
        status(result) === SEE_OTHER
        redirectLocation(result) === Some(routes.LoginController.login(Some(s"/contest/${g.contest}/files?page=2")).url)
        session(result).get(Secured.UserName) must beNone

        val elsewhere = send(app, g, POST, "/logout", sessionToken,
          "csrfToken" -> sessionToken, "returnTo" -> "https://evil.example/")
        redirectLocation(elsewhere) === Some(routes.LoginController.login(None).url)
      }
    }

    "be offered by the user menu and the access-denied page as POST forms with the token" in {
      withCsrfApp { app =>
        val g = setUp()
        // a page of the other contest only an admin may open: denied, with a way back here
        val denied = send(app, g, GET, s"/admin/users?contestId=${g.other}", token(app))
        status(denied) === FORBIDDEN
        val html = contentAsString(denied)
        html must not(contain("href=\"/logout"))
        html must not(contain("href=\"/switch-contest"))
        """<form method="post" action="/logout"""".r.findAllMatchIn(html).size === 2
        html must contain(s"""name="returnTo" value="/admin/users?contestId=${g.other}"""")
        html must contain(s"""<form method="post" action="/switch-contest/${g.other}"""")
        html must contain("""name="csrfToken"""")
      }
    }
  }

  "switching the contest [J-11, S-02]" should {

    "not happen on a GET, which goes to the start page" in {
      withCsrfApp { app =>
        val g = setUp()
        val result = send(app, g, GET, s"/switch-contest/${g.other}", token(app))
        status(result) === SEE_OTHER
        redirectLocation(result) === Some(routes.LoginController.index.url)
        session(result).get(Secured.CurrentContestId) must not(beSome(g.other.toString))
      }
    }

    "be refused without the CSRF token" in {
      withCsrfApp { app =>
        val g = setUp()
        val result = send(app, g, POST, s"/switch-contest/${g.other}", token(app))
        status(result) === FORBIDDEN
        session(result).get(Secured.CurrentContestId) must not(beSome(g.other.toString))
      }
    }

    "happen on a POST with the token, to one of the user's contests only" in {
      withCsrfApp { app =>
        val g = setUp()
        val sessionToken = token(app)
        val result = send(app, g, POST, s"/switch-contest/${g.other}", sessionToken, "csrfToken" -> sessionToken)
        status(result) === SEE_OTHER
        session(result).get(Secured.CurrentContestId) === Some(g.other.toString)

        val third = newContest()
        status(send(app, g, POST, s"/switch-contest/${third.getId}", sessionToken,
          "csrfToken" -> sessionToken)) === FORBIDDEN
      }
    }
  }
}
