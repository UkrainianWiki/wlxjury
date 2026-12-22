package controllers
package account.signin

import db.scalikejdbc.SessionUpgradeWindowJdbc
import db.scalikejdbc.{ApiTokenJdbc, User}
import modules.{SessionLifetimeFilter, SessionUpgradeWindow}
import org.apache.pekko.stream.Materializer
import org.intracer.wmua.ContestJury
import play.api.Application
import play.api.http.HeaderNames
import play.api.mvc.{CookieHeaderEncoding, FlashCookieBaker, Result, SessionCookieBaker}
import play.api.mvc.{DefaultActionBuilder, Results}
import play.api.test.FakeRequest
import scalikejdbc.DB
import scalikejdbc.SQL
import security.ProductionFilters
import services.ApiTokenService
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.Fixtures.verifiedRoot
import testkit.{AccountTestSupport, AppDbSpec, LogCapture, SerialGroup, TestData, Unique}

import java.sql.SQLTransientConnectionException
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

/** Security batch S3 (O3, N2): sessions end on the server. Through the router and the filters,
  * the CSRF filter on, as in production: an account's session version ends every session of it
  * ("sign out everywhere", a password change, root's "end sessions"); a session ends past its
  * absolute or idle limit; a session from before S3 is upgraded in place; "Keep me signed in"
  * makes the cookie persistent; API tokens survive a password change and are revoked together on
  * the profile.
  */
class SessionsSpec extends AppDbSpec with AccountTestSupport with SerialGroup {
  override protected def serialReason: String =
    "runs DDL or locks tables and builds and stops a Play app of its own"

  private val day = 24 * 3600L

  private def nowSec: Long = SessionLifetime.nowSeconds()

  /** A session of `user` as a sign-in since S3 makes it, with its times `issuedAgo` and
    * `seenAgo` seconds ago.
    */
  private def signedIn(user: User, issuedAgo: Long = 0, seenAgo: Long = 0, keep: Boolean = false,
      version: Option[Int] = None): Seq[(String, String)] =
    Seq(Secured.UserName -> user.email, Secured.AccountId -> user.getId.toString,
      Secured.AuthVersion -> version.getOrElse(user.authVersion).toString,
      SessionLifetime.IssuedAt -> (nowSec - issuedAgo).toString,
      SessionLifetime.LastSeen -> (nowSec - seenAgo).toString) ++
      Option.when(keep)(SessionLifetime.Keep -> "1")

  /** A browser's request with `session` (and a session cookie, which makes the CSRF filter
    * check a POST); the form's CSRF token if `csrf`.
    */
  private def send(app: Application, method: String, path: String, session: Seq[(String, String)],
      csrf: Option[String] = None, body: Seq[(String, String)] = Nil): Future[Result] =
    route(app,
      FakeRequest(method, path)
        .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
        .withSession(session: _*)
        .withFormUrlEncodedBody(body ++ csrf.map("csrfToken" -> _): _*))
      .get

  /** Whether `session` is signed in as `user`: their own profile opens. */
  private def signedInAs(app: Application, user: User, session: Seq[(String, String)]): Boolean = {
    val page = send(app, GET, s"/users/edit/${user.getId}", session)
    status(page) match {
      case OK        => true
      case SEE_OTHER => redirectLocation(page).exists(_.startsWith("/auth")) must beTrue; false
      case other     => failure(s"unexpected status $other"); false
    }
  }

  /** A session with the CSRF token as the browser has it. */
  private def withToken(session: Seq[(String, String)], csrf: String) = session :+ ("csrfToken" -> csrf)

  /** A verified member of the contest with the role and password, at `<name>-<n>@example.com`. */
  private def contestMember(contest: ContestJury, name: String, role: String = "jury", password: String = "secret")
      : User =
    account(Unique.email(name), contest.id, role, password = Some(password), verified = true)

  /** The Set-Cookie header the server would send for the result. */
  private def setCookie(app: Application, result: Future[Result]): String =
    Await.result(result, 10.seconds).bakeCookies(app.injector.instanceOf[CookieHeaderEncoding],
      app.injector.instanceOf[SessionCookieBaker], app.injector.instanceOf[FlashCookieBaker])
      .header.headers.getOrElse(HeaderNames.SET_COOKIE, "")

  /** The session the result's session cookie holds (the filter's persistent one, or Play's). */
  private def sessionCookie(app: Application, result: Future[Result]): Map[String, String] = {
    val baker = app.injector.instanceOf[SessionCookieBaker]
    cookies(result).get(baker.COOKIE_NAME).fold(session(result).data)(c => baker.decodeFromCookie(Some(c)).data)
  }

  /** Moves the pre-S3 upgrade window's end (V80) to `days` from now. */
  private def setWindow(days: Int): Unit =
    SQL(s"UPDATE session_upgrade_window SET until_at = NOW(3) + INTERVAL $days DAY WHERE id = 1")
      .update.apply()

  "sign out everywhere [J-06]" should {

    "end every session of the account, this one and a second browser's" in {
      withCsrfApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror")
        val csrf = token(app)
        val here = withToken(signedIn(juror), csrf)
        val elsewhere = signedIn(juror, issuedAgo = 3600)
        signedInAs(app, juror, elsewhere) must beTrue

        val (result, lines) = accountLog(LogCapture.everyThread) {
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

        val (result, lines) = accountLog(LogCapture.everyThread) {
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
        val (result, lines) = accountLog(LogCapture.everyThread) {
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

    "upgrade the same pre-S3 cookie again when it is replayed, but only within the window (M1)" in {
      withCsrfApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror")
        val old = Seq(Secured.UserName -> juror.email, Secured.CurrentContestId -> contest.getId.toString)
        // the cookie as the browser had it before S3, sent twice (never the upgraded value)
        status(send(app, GET, s"/users/edit/${juror.getId}", old)) === OK
        status(send(app, GET, s"/users/edit/${juror.getId}", old)) === OK
      }
      // after the window (a fresh app reads it, not the shared one, which has read it open): the
      // old cookie is signed out, an S3 one is not
      ProductionFilters.withApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror")
        setWindow(-1)
        try {
          val old = Seq(Secured.UserName -> juror.email, Secured.CurrentContestId -> contest.getId.toString,
            "csrfToken" -> token(app))
          val (refused, lines) = LogCapture.everyThread.lines("security.auth") {
            val r = send(app, GET, s"/users/edit/${juror.getId}", old); status(r); r
          }
          status(refused) === SEE_OTHER
          redirectLocation(refused).get must startWith("/auth")
          session(refused).get(Secured.UserName) must beNone
          lines must contain("session_expired reason=old_cookie_expired accountId=none")
          signedInAs(app, juror, signedIn(juror)) must beTrue
        } finally setWindow(30)
      }
    }

    "sign out a pre-S3 cookie once V80 is undone by dropping its table (R229-1)" in {
      // a fresh app reads the window afresh; the table is renamed away and back (other specs use it)
      def rename(from: String, to: String): Unit =
        SQL(s"RENAME TABLE $from TO $to").execute.apply()
      ProductionFilters.withApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror")
        rename("session_upgrade_window", "session_upgrade_window_away")
        try {
          SessionUpgradeWindowJdbc.secondsLeft() must beNone
          val old = Seq(Secured.UserName -> juror.email, Secured.CurrentContestId -> contest.getId.toString,
            "csrfToken" -> token(app))
          val (refused, lines) = LogCapture.everyThread.lines("security.auth") {
            val r = send(app, GET, s"/users/edit/${juror.getId}", old); status(r); r
          }
          status(refused) === SEE_OTHER
          redirectLocation(refused).get must startWith("/auth")
          session(refused).get(Secured.UserName) must beNone
          lines must contain("session_expired reason=old_cookie_expired accountId=none")
          lines.exists(_.contains("session_upgrade_window_unreadable")) must beFalse
        } finally rename("session_upgrade_window_away", "session_upgrade_window")
      }
    }

    "leave a pre-S3 cookie as sent while the window can't be read, and upgrade it once it can" in {
      withCsrfApp { implicit app =>
        val contest = newContest()
        val juror = contestMember(contest, "juror")
        @volatile var down = true
        val window = new SessionUpgradeWindow(() =>
          if (down) throw new SQLTransientConnectionException("pool warming up") else Some(3600L))
        implicit val mat: Materializer = app.materializer
        import scala.concurrent.ExecutionContext.Implicits.global
        val filter = new SessionLifetimeFilter(app.injector.instanceOf[SessionCookieBaker],
          SessionLifetime.default, () => SessionLifetime.nowSeconds(), window)
        // the session the action sees, and whether it is signed in by Secured's rules
        val actions = app.injector.instanceOf[DefaultActionBuilder]
        val echo = filter(actions { request =>
          Results.Ok(Seq(request.session.get(Secured.UserName).getOrElse("-"),
            request.session.get(SessionLifetime.IssuedAt).fold("no-times")(_ => "times"),
            Secured.sessionUserOf(request).fold("signed-out")(_ => "signed-in")).mkString(" "))
        })
        val old = FakeRequest(GET, "/").withSession(Secured.UserName -> juror.email)

        val (during, lines) = LogCapture.everyThread.lines("security.auth") {
          val r: Future[Result] = call(echo, old); status(r); r
        }
        contentAsString(during) === s"${juror.email} no-times signed-in"
        Await.result(during, 10.seconds).newSession must beNone
        cookies(during).get("PLAY_SESSION") must beNone
        lines.exists(_.contains("session_expired")) must beFalse

        down = false
        val after = call(echo, old)
        contentAsString(after) === s"${juror.email} times signed-in"
        session(after).get(Secured.AccountId) === Some(juror.getId.toString)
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
