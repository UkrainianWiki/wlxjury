package controllers
package account.signin

import db.scalikejdbc.{ApiTokenJdbc, User}
import play.api.test.FakeRequest
import scalikejdbc.DB
import services.ApiTokenService
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.Fixtures.verifiedRoot
import testkit.{AccountTestSupport, LogCapture, ScopedAppDbSpec, TestData}

/** Security batch S3 (O3, N2): sessions end on the server. Through the router and the filters,
  * the CSRF filter on, as in production: an account's session version ends every session of it
  * ("sign out everywhere", a password change, root's "end sessions"); a session ends past its
  * absolute or idle limit; a session from before S3 is upgraded in place; "Keep me signed in"
  * makes the cookie persistent; API tokens survive a password change and are revoked together on
  * the profile. The pre-S3 upgrade window's examples that move its row or rename its table are
  * [[SessionUpgradeWindowSpec]]'s (the serial group, testing practices §2.7).
  */
class SessionsSpec extends ScopedAppDbSpec with AccountTestSupport with SessionsRequests {

  "sign out everywhere [J-06]" should {

    "end every session of the account, this one and a second browser's" in {
      withCsrfApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror")
        val csrf = token(app)
        val here = withToken(signedIn(juror), csrf)
        val elsewhere = signedIn(juror, issuedAgo = 3600)
        signedInAs(app, juror, elsewhere) must beTrue

        val (result, lines) = accountLog(LogCapture.ids(accounts = Seq(juror.getId))) {
          val r = send(app, POST, "/logout/everywhere", here, Some(csrf)); status(r); r
        }
        status(result) === SEE_OTHER
        redirectLocation(result) === Some(routes.LoginController.login(None).url)
        session(result).get(Secured.UserName) must beNone
        lines must contain(s"sessions_ended accountId=${juror.getId} by=self")

        signedInAs(app, juror, here) must beFalse
        signedInAs(app, juror, elsewhere) must beFalse
        User.findById(juror.getId).get.authVersion !== juror.authVersion
      }
    }

    "need the CSRF token" in {
      withCsrfApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror")
        val csrf = token(app)
        status(send(app, POST, "/logout/everywhere", withToken(signedIn(juror), csrf))) === FORBIDDEN
        status(send(app, POST, "/logout/everywhere", withToken(signedIn(juror), csrf), Some("forged"))) === FORBIDDEN
        User.findById(juror.getId).get.authVersion === juror.authVersion
        signedInAs(app, juror, signedIn(juror)) must beTrue
      }
    }

    "be offered on the own profile as a POST form with the token" in {
      withCsrfApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror")
        val html = contentAsString(send(app, GET, s"/users/edit/${juror.getId}", signedIn(juror)))
        html must contain("""<form action="/logout/everywhere" method="POST"""")
        html must contain("Sign out everywhere")
      }
    }
  }

  "root's end sessions [R-05]" should {

    "end every session of the account, not root's" in {
      withCsrfApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror")
        val root = verifiedRoot()
        val csrf = token(app)
        val jurorSession = signedIn(juror)
        val rootSession = withToken(signedIn(root), csrf)
        signedInAs(app, juror, jurorSession) must beTrue

        val (result, lines) = accountLog(LogCapture.ids(accounts = Seq(juror.getId))) {
          val r = send(app, POST, s"/users/${juror.getId}/sessions/end", rootSession, Some(csrf)); status(r); r
        }
        status(result) === SEE_OTHER
        redirectLocation(result) === Some(routes.UserController.editUser(juror.getId).url)
        lines must contain(s"sessions_ended accountId=${juror.getId} byAccountId=${root.getId}")

        signedInAs(app, juror, jurorSession) must beFalse
        signedInAs(app, root, rootSession) must beTrue
        // root's edit page of another account offers it
        contentAsString(send(app, GET, s"/users/edit/${juror.getId}", rootSession)) must
          contain(s"""action="/users/${juror.getId}/sessions/end"""")
      }
    }

    "be refused to anyone but root (403), and without the CSRF token" in {
      withCsrfApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror")
        val admin = contestMember(contest, "admin", role = "admin")
        val root = verifiedRoot()
        val csrf = token(app)

        status(send(app, POST, s"/users/${juror.getId}/sessions/end", withToken(signedIn(admin), csrf), Some(csrf))) ===
          FORBIDDEN
        status(send(app, POST, s"/users/${juror.getId}/sessions/end", withToken(signedIn(juror), csrf), Some(csrf))) ===
          FORBIDDEN
        status(send(app, POST, s"/users/${juror.getId}/sessions/end", withToken(signedIn(root), csrf))) === FORBIDDEN
        User.findById(juror.getId).get.authVersion === juror.authVersion
        signedInAs(app, juror, signedIn(juror)) must beTrue

        // an admin's edit page of a member has no such button
        contentAsString(send(app, GET, s"/users/edit/${juror.getId}", signedIn(admin))) must
          not(contain("/sessions/end"))
        // no such account: not found
        status(send(app, POST, "/users/999999/sessions/end", withToken(signedIn(root), csrf), Some(csrf))) === NOT_FOUND
      }
    }
  }

  "one's own password change [J-32]" should {

    "end the account's other sessions, keep this one with the new version, and keep the API tokens" in {
      withCsrfApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror", password = "old-password")
        val tool = TestData.createApiToken(juror.getId, "tool", None)
        val csrf = token(app)
        val here = withToken(signedIn(juror), csrf)
        val elsewhere = signedIn(juror)

        val form = Seq("id" -> juror.getId.toString, "fullname" -> juror.fullname, "email" -> juror.email,
          "wikiAccount" -> "", "password" -> "new-password", "currentPassword" -> "old-password")
        val (result, lines) = accountLog(LogCapture.ids(accounts = Seq(juror.getId))) {
          val r = send(app, POST, "/users/save", here, Some(csrf), form); status(r); r
        }
        status(result) === SEE_OTHER
        lines must contain(s"password_changed accountId=${juror.getId} by=self sessionsEnded=true")

        val newVersion = User.findById(juror.getId).get.authVersion
        newVersion !== juror.authVersion
        session(result).get(Secured.AuthVersion) === Some(newVersion.toString)
        signedInAs(app, juror, session(result).data.toSeq) must beTrue
        signedInAs(app, juror, elsewhere) must beFalse
        signedInAs(app, juror, here) must beFalse

        ApiTokenService.authenticate(tool) must beSome
      }
    }
  }

  "revoke all tokens" should {

    "revoke every token of the user only, with the CSRF token" in {
      withCsrfApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror")
        val other = contestMember(contest, "other")
        val first = TestData.createApiToken(juror.getId, "one", None)
        val second = TestData.createApiToken(juror.getId, "two", Some(30))
        val others = TestData.createApiToken(other.getId, "theirs", None)
        val csrf = token(app)
        val here = withToken(signedIn(juror), csrf)

        // the profile's form is root's only for now (ApiTokenPageSpec); the action itself still
        // ends anyone's own tokens, so a token made before that can still be ended

        status(send(app, POST, "/users/tokens/revoke-all", here)) === FORBIDDEN
        ApiTokenService.authenticate(first) must beSome

        val result = send(app, POST, "/users/tokens/revoke-all", here, Some(csrf))
        status(result) === SEE_OTHER
        redirectLocation(result) === Some(routes.UserController.editUser(juror.getId).url)
        flash(result).get("api-tokens-revoked-all") === Some("2")
        ApiTokenService.authenticate(first) must beNone
        ApiTokenService.authenticate(second) must beNone
        ApiTokenJdbc.findByUser(juror.getId).forall(_.revoked) must beTrue
        ApiTokenService.authenticate(others) must beSome
      }
    }
  }

  "keep me signed in" should {

    "be a checkbox on the sign-in form, checked by default" in {
      withCsrfApp { implicit app =>
        val html = contentAsString(route(app, FakeRequest(GET, "/auth")).get)
        html must contain("""name="remember" id="keep-signed-in" value="true" checked""")
      }
    }

    "make a persistent cookie when checked, a browser-session cookie when not" in {
      withCsrfApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror")
        // the sign-in page's token: every POST needs it, cookies or not (S7, N6)
        val csrf = token(app)
        def signIn(fields: (String, String)*) =
          route(app,
            FakeRequest(POST, "/auth").withSession("csrfToken" -> csrf)
              .withFormUrlEncodedBody(Seq("login" -> juror.email, "password" -> "secret",
                "returnTo" -> s"/users/edit/${juror.getId}", "csrfToken" -> csrf) ++ fields: _*))
            .get

        val kept = signIn("remember" -> "true")
        status(kept) === SEE_OTHER
        val keptCookie = setCookie(app, kept)
        keptCookie must contain("PLAY_SESSION=")
        keptCookie must contain(s"Max-Age=${30 * day}")
        val keptSession = sessionCookie(app, kept)
        keptSession.get(SessionLifetime.Keep) === Some("1")
        keptSession.get(Secured.AccountId) === Some(juror.getId.toString)
        keptSession.get(SessionLifetime.IssuedAt).map(_.toLong) must beSome(beCloseTo(nowSec, 5L))

        val browser = signIn()
        status(browser) === SEE_OTHER
        val browserCookie = setCookie(app, browser)
        browserCookie must contain("PLAY_SESSION=")
        browserCookie must not(contain("Max-Age"))
        browserCookie must not(contain("Expires"))
        val browserSession = sessionCookie(app, browser)
        browserSession.get(SessionLifetime.Keep) must beNone
        browserSession.get(SessionLifetime.IssuedAt) must beSome
      }
    }
  }

  "a session's lifetime" should {

    "end a session past the absolute limit, keeping the CSRF token" in {
      withCsrfApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror")
        val csrf = token(app)
        val old = withToken(signedIn(juror, issuedAgo = 366 * day, seenAgo = 60), csrf)
        val result = send(app, GET, s"/users/edit/${juror.getId}", old)
        status(result) === SEE_OTHER
        redirectLocation(result).get must startWith("/auth")
        session(result).get(Secured.UserName) must beNone
        session(result).get(Secured.AccountId) must beNone
        session(result).get("csrfToken") === Some(csrf)
        signedInAs(app, juror, signedIn(juror, issuedAgo = 364 * day, seenAgo = 60)) must beTrue
      }
    }

    "end a session idle past the limit" in {
      withCsrfApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror")
        signedInAs(app, juror, signedIn(juror, issuedAgo = 40 * day, seenAgo = 31 * day)) must beFalse
        signedInAs(app, juror, signedIn(juror, issuedAgo = 40 * day, seenAgo = 29 * day)) must beTrue
      }
    }

    "refresh the last request time only once it is a few minutes old" in {
      withCsrfApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror")
        val csrf = token(app)
        val recent = withToken(signedIn(juror, seenAgo = 60), csrf)
        val recentSeen = recent.toMap.apply(SessionLifetime.LastSeen)
        session(send(app, GET, s"/users/edit/${juror.getId}", recent)).get(SessionLifetime.LastSeen) must
          beNone.or(beSome(recentSeen))

        val stale = withToken(signedIn(juror, seenAgo = 600), csrf)
        session(send(app, GET, s"/users/edit/${juror.getId}", stale)).get(SessionLifetime.LastSeen)
          .map(_.toLong) must beSome(beCloseTo(nowSec, 5L))
      }
    }

    "refresh a persistent session's cookie with Max-Age, never past the absolute limit" in {
      withCsrfApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror")
        val young = send(app, GET, s"/users/edit/${juror.getId}", signedIn(juror, seenAgo = 600, keep = true))
        status(young) === OK
        cookies(young).get("PLAY_SESSION").flatMap(_.maxAge).map(_.toLong) must beSome(beCloseTo(30 * day, 5L))
        sessionCookie(app, young).get(SessionLifetime.LastSeen).map(_.toLong) must beSome(beCloseTo(nowSec, 5L))

        val old = send(app, GET, s"/users/edit/${juror.getId}",
          signedIn(juror, issuedAgo = 364 * day, seenAgo = 600,
            keep = true))
        cookies(old).get("PLAY_SESSION").flatMap(_.maxAge).map(_.toLong) must beSome(beCloseTo(day, 5L))
      }
    }

    "upgrade a session from before S3 in place: still signed in, its fields stamped" in {
      withCsrfApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror")
        juror.authVersion === 0
        val old = Seq(Secured.UserName -> juror.email, Secured.CurrentContestId -> contest.getId.toString)
        val result = send(app, GET, s"/users/edit/${juror.getId}", old)
        status(result) === OK
        val upgraded = session(result)
        upgraded.get(Secured.AccountId) === Some(juror.getId.toString)
        upgraded.get(Secured.AuthVersion) === Some("0")
        upgraded.get(SessionLifetime.IssuedAt).map(_.toLong) must beSome(beCloseTo(nowSec, 5L))
        upgraded.get(SessionLifetime.LastSeen).map(_.toLong) must beSome(beCloseTo(nowSec, 5L))
        upgraded.get(SessionLifetime.Keep) must beNone
        signedInAs(app, juror, upgraded.data.toSeq) must beTrue
      }
    }

    "refuse a session from before S3 of another account or an older version" in {
      withCsrfApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror")
        val other = contestMember(contest, "other")
        val csrf = token(app)
        val mismatch = withToken(Seq(Secured.UserName -> juror.email, Secured.AccountId -> other.getId.toString), csrf)
        val refused = send(app, GET, s"/users/edit/${juror.getId}", mismatch)
        status(refused) === SEE_OTHER
        session(refused).get(Secured.UserName) must beNone
        session(refused).get("csrfToken") === Some(csrf)

        DB.localTx(implicit s => User.endSessionsIn(juror.getId))
        signedInAs(app, juror, Seq(Secured.UserName -> juror.email)) must beFalse
      }
    }
    "write an upgrade or a refresh only from a page or a POST, not a script's request (L1)" in {
      withCsrfApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror")
        def script(session: Seq[(String, String)]) =
          route(app,
            FakeRequest(GET, s"/users/edit/${juror.getId}")
              .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", "X-Requested-With" -> "XMLHttpRequest")
              .withSession(session: _*))
            .get

        // the profile itself puts its form's nonce in the session: that write keeps last_seen as sent
        val staleSession = withToken(signedIn(juror, seenAgo = 600), token(app))
        val stale = script(staleSession)
        status(stale) === OK
        sessionCookie(app, stale).get(SessionLifetime.LastSeen) must
          beNone.or(beSome(staleSession.toMap.apply(SessionLifetime.LastSeen)))

        val keptSession = withToken(signedIn(juror, seenAgo = 600, keep = true), token(app))
        val kept = script(keptSession)
        status(kept) === OK
        sessionCookie(app, kept).get(SessionLifetime.LastSeen) must
          beNone.or(beSome(keptSession.toMap.apply(SessionLifetime.LastSeen)))

        val old = script(Seq(Secured.UserName -> juror.email, "csrfToken" -> token(app)))
        status(old) === OK
        session(old).get(SessionLifetime.IssuedAt) must beNone

        // a sign-out for the limits is written by any response
        val expired = script(withToken(signedIn(juror, issuedAgo = 400 * day), token(app)))
        status(expired) === UNAUTHORIZED
        session(expired).get(Secured.UserName) must beNone
      }
    }

    "refuse a session of an older version" in {
      withCsrfApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror")
        val before = signedIn(juror)
        DB.localTx(implicit s => User.endSessionsIn(juror.getId))
        signedInAs(app, juror, before) must beFalse
        signedInAs(app, juror, signedIn(User.findById(juror.getId).get)) must beTrue
      }
    }
  }
}
