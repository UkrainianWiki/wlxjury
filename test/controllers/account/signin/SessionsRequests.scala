package controllers
package account.signin

import db.scalikejdbc.User
import play.api.Application
import play.api.http.HeaderNames
import play.api.mvc.{CookieHeaderEncoding, FlashCookieBaker, Result, SessionCookieBaker}
import play.api.test.FakeRequest
import testkit.{AccountTestSupport, AppDbSpecBase, Unique}
import ua.org.wikimedia.wlx.jury.ContestJury

import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

/** Sessions as a browser sends them and the server's answers, shared by [[SessionsSpec]] and
  * [[SessionUpgradeWindowSpec]].
  */
trait SessionsRequests { this: AppDbSpecBase with AccountTestSupport =>

  protected val day = 24 * 3600L

  protected def nowSec: Long = SessionLifetime.nowSeconds()

  /** A session of `user` as a sign-in since S3 makes it, with its times `issuedAgo` and
    * `seenAgo` seconds ago.
    */
  protected def signedIn(user: User, issuedAgo: Long = 0, seenAgo: Long = 0, keep: Boolean = false,
      version: Option[Int] = None): Seq[(String, String)] =
    Seq(Secured.UserName -> user.email, Secured.AccountId -> user.getId.toString,
      Secured.AuthVersion -> version.getOrElse(user.authVersion).toString,
      SessionLifetime.IssuedAt -> (nowSec - issuedAgo).toString,
      SessionLifetime.LastSeen -> (nowSec - seenAgo).toString) ++
      Option.when(keep)(SessionLifetime.Keep -> "1")

  /** A browser's request with `session` (and a session cookie, which makes the CSRF filter
    * check a POST); the form's CSRF token if `csrf`.
    */
  protected def send(app: Application, method: String, path: String, session: Seq[(String, String)],
      csrf: Option[String] = None, body: Seq[(String, String)] = Nil): Future[Result] =
    route(app,
      FakeRequest(method, path)
        .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
        .withSession(session: _*)
        .withFormUrlEncodedBody(body ++ csrf.map("csrfToken" -> _): _*))
      .get

  /** Whether `session` is signed in as `user`: their own profile opens. */
  protected def signedInAs(app: Application, user: User, session: Seq[(String, String)]): Boolean = {
    val page = send(app, GET, s"/users/edit/${user.getId}", session)
    status(page) match {
      case OK        => true
      case SEE_OTHER => redirectLocation(page).exists(_.startsWith("/auth")) must beTrue; false
      case other     => failure(s"unexpected status $other"); false
    }
  }

  /** A session with the CSRF token as the browser has it. */
  protected def withToken(session: Seq[(String, String)], csrf: String) = session :+ ("csrfToken" -> csrf)

  /** A verified member of the contest with the role and password, at `<name>-<n>@example.com`. */
  protected def contestMember(contest: ContestJury, name: String, role: String = "jury", password: String = "secret")
      : User =
    account(Unique.email(name), contest.id, role, password = Some(password), verified = true)

  /** The Set-Cookie header the server would send for the result. */
  protected def setCookie(app: Application, result: Future[Result]): String =
    Await.result(result, 10.seconds).bakeCookies(app.injector.instanceOf[CookieHeaderEncoding],
      app.injector.instanceOf[SessionCookieBaker], app.injector.instanceOf[FlashCookieBaker])
      .header.headers.getOrElse(HeaderNames.SET_COOKIE, "")

  /** The session the result's session cookie holds (the filter's persistent one, or Play's). */
  protected def sessionCookie(app: Application, result: Future[Result]): Map[String, String] = {
    val baker = app.injector.instanceOf[SessionCookieBaker]
    cookies(result).get(baker.COOKIE_NAME).fold(session(result).data)(c => baker.decodeFromCookie(Some(c)).data)
  }
}
