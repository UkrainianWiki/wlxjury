package controllers
package account.members.passwords

import controllers.account.signin.FakeOAuth
import db.scalikejdbc.{AccountTokenJdbc, ContestJuryJdbc, LockWaits, PasswordUse, PoolTxRunner, User, UserContestJdbc}
import modules.SignInExecutionContext
import org.jsoup.Jsoup
import play.api.mvc.ControllerComponents
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc._
import services.PasswordHasher
import testkit.Fixtures.verifiedRoot
import testkit.{AppDbSpec, RecordingMail, SerialGroup, TestData, Unique}

import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/** A contest's passwords switched off while an invitee's password is being set ([[LoginController.acceptInvitation]]):
  * the link's own check has passed, and the acceptance, waiting for the account's row, decides again.
  */
class PasswordSwitchLinkLockSpec extends AppDbSpec with FakeOAuth with SerialGroup {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root and runs its work on threads of its own"

  "a password sent with an invitation" should {

    "be refused under the account's lock, the switch gone off since the check: the link unused, no role given" in
      testDbApp { implicit app =>
        implicit val ec: ExecutionContext = ExecutionContext.global
        val contest = newContest()
        val user = TestData.createAccount(User("Ivy", Unique.email("ivy")))
        val (linkId, token) = TestData.createLink(user.getId, AccountTokenJdbc.Invitation, user.email, contest.id,
          Some("jury"), Some(verifiedRoot().getId))
        val login = new LoginController(userService(new RecordingMail), app.injector.instanceOf[ControllerComponents],
          app.injector.instanceOf[SignInExecutionContext], oauthSettings = settings, passwords = PasswordUse.On,
          tx = PoolTxRunner, hasher = PasswordHasher.default)
        val (held, go) = (new CountDownLatch(1), new CountDownLatch(1))

        val holder = Future(DB.localTx { implicit s =>
          sql"SELECT id FROM users WHERE id = ${user.getId} FOR UPDATE".map(_.long(1)).single()
          held.countDown()
          go.await(30, TimeUnit.SECONDS): Unit
        })
        held.await(30, TimeUnit.SECONDS) must beTrue
        val sent = call(login.acceptInvitation(),
          FakeRequest(POST, "/invitation").withHeaders(HOST -> Host).withFormUrlEncodedBody("token" -> token,
            "password" -> "a-new-password", "repeat.password" -> "a-new-password").withCSRFToken)
        try {
          LockWaits.rowLockWaits("users", user.getId, Seq("X"), sent) === "LOCK WAIT"
          ContestJuryJdbc.setPasswordsOn(contest.getId, on = false) must beTrue
        } finally go.countDown()
        Await.result(holder, 30.seconds): Unit

        val page = Jsoup.parse(contentAsString(sent))
        status(sent) === CONFLICT
        page.select("[role=alert]").text === "Passwords are switched off here. Sign in with one of the buttons."
        page.select("input[type=password]").size === 0
        page.select("a#oauth-google, a#oauth-wikimedia").size === 2
        session(sent).get(Secured.AccountId) must beNone
        AccountTokenJdbc.find(linkId).exists(_.live) must beTrue
        User.findById(user.getId).flatMap(_.password) must beNone
        UserContestJdbc.findByUser(user.getId) must beEmpty
      }
  }
}
