package controllers
package account.signin

import db.scalikejdbc.SessionUpgradeWindowJdbc
import modules.{SessionLifetimeFilter, SessionUpgradeWindow}
import org.apache.pekko.stream.Materializer
import play.api.mvc.{DefaultActionBuilder, Results}
import play.api.mvc.{Result, SessionCookieBaker}
import play.api.test.FakeRequest
import scalikejdbc.SQL
import security.ProductionFilters
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.{AccountTestSupport, AppDbSpec, LogCapture, SerialGroup}

import java.sql.SQLTransientConnectionException
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

/** The pre-S3 upgrade window (V80, M1): a session from before S3 upgraded again only within it, signed out once it
  * is over or its table is gone, and left as sent while it can't be read. Its one row is moved and its table renamed
  * on apps of their own, which read it afresh; a refused old cookie's line names no account. [[SessionsSpec]] has
  * the other examples of sessions.
  */
class SessionUpgradeWindowSpec extends AppDbSpec with AccountTestSupport with SessionsRequests with SerialGroup {
  override protected def serialReason: String =
    "renames the upgrade window's table and moves its one row on apps of its own, and captures every thread's lines"

  /** Moves the pre-S3 upgrade window's end (V80) to `days` from now. */
  private def setWindow(days: Int): Unit =
    SQL(s"UPDATE session_upgrade_window SET until_at = NOW(3) + INTERVAL $days DAY WHERE id = 1")
      .update.apply()

  "a session's lifetime" should {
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
  }
}
