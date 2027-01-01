package modules

import controllers.Secured
import db.scalikejdbc.{
  AccountTokenJdbc,
  ContestJuryJdbc,
  PasswordUse,
  PoolTxRunner,
  QuietTxRunner,
  TxRunner,
  User,
  UserIdentity,
  UserIdentityJdbc
}
import play.api.inject.DefaultApplicationLifecycle
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import play.api.{Configuration, Mode}
import scalikejdbc.DBSession
import services.SendMail
import services.oauth.{OAuthProviders, OAuthSettings}
import testkit.{AppDbSpec, CleanTablesEachExample, LogCapture, SerialGroup, TestData, TestPasswords, Unique}
import testkit.{RecordingMail, RecordingMailOff}

import java.sql.SQLTransientConnectionException
import scala.concurrent.Await
import scala.concurrent.duration._

/** The start's line of the password switches ([[PasswordUseStartupReport]]): numbers only, at WARN where somebody can't
  * sign in, and never in the start's way.
  */
class PasswordUseStartupReportSpec extends AppDbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "counts every account and contest of the installation, and empties the tables before each example"

  override protected def cleanTablesReason: String =
    "the report's numbers are of the whole installation"

  private val google = new OAuthSettings(Configuration.from(Map(
    "oauth.google.clientId" -> "google-client",
    "oauth.google.clientSecret" -> "google-secret",
    "oauth.google.hosts" -> Seq("jury.example.org"))))

  private def report(passwords: PasswordUse, oauth: OAuthSettings, tx: TxRunner = PoolTxRunner,
      mail: SendMail = new RecordingMail): Seq[String] =
    LogCapture.onThread.events("security.account")(new PasswordUseReport(passwords, oauth, tx, mail).run())._2
      .map(e => LogCapture.leveled(e) + Option(e.getThrowableProxy).fold("")(_ => " and its exception"))

  private def member(contestId: Long): User = {
    val user = TestData.createAccount(User(Unique.name("Member"), Unique.email("member"),
      password = Some(TestPasswords.secretHash)))
    TestData.addMembership(user.getId, contestId, "jury")
    user
  }

  private def switchedOff(): Long = {
    val id = newContest().getId
    ContestJuryJdbc.setPasswordsOn(id, on = false): Unit
    id
  }

  "the start's report" should {

    "be one INFO line of numbers while the installation is on" in {
      val off = switchedOff()
      val (left, linked) = (member(off), member(newContest().getId))
      UserIdentityJdbc.create(UserIdentity(OAuthProviders.Google, Unique.tag(), linked.getId)): Unit
      val lines = report(PasswordUse.On, google)
      (lines === Seq("INFO password_use installation=on contestsOff=1 accountsWithoutSignIn=1")) and
        (lines.mkString must not(contain(left.email))) and (lines.mkString must not(contain(left.fullname)))
    }

    "be at WARN while the installation is off and somebody can't sign in, else at INFO" in {
      val id = newContest().getId
      val nobody = report(PasswordUse.Off, google)
      member(id): Unit
      (nobody === Seq("INFO password_use installation=off contestsOff=0 accountsWithoutSignIn=0")) and
        (report(PasswordUse.Off, google) ===
          Seq("WARN password_use installation=off contestsOff=0 accountsWithoutSignIn=1"))
    }

    "warn of contests that are off while no provider is configured; root's password still signs in" in testDbApp {
      implicit app =>
        switchedOff(): Unit
        val root = TestData.createAccountIn(User("Root", Unique.email("root"), roles = Set(User.ROOT_ROLE),
          password = Some(TestPasswords.secretHash), isRoot = true))
        val lines = report(PasswordUse.On, OAuthSettings.disabled)
        val signedIn = route(app,
          FakeRequest(POST, "/auth").withHeaders(HOST -> "localhost")
            .withFormUrlEncodedBody("login" -> root.email, "password" -> TestPasswords.Secret).withCSRFToken)
          .get
        (lines === Seq("INFO password_use installation=on contestsOff=1 accountsWithoutSignIn=1",
          "WARN password_use_no_provider contestsOff=1")) and
          (session(signedIn).get(Secured.AccountId) === Some(root.getId.toString))
    }

    "not warn of the providers while every contest is on" in {
      newContest(): Unit
      report(PasswordUse.On, OAuthSettings.disabled) ===
        Seq("INFO password_use installation=on contestsOff=0 accountsWithoutSignIn=0")
    }

    "be one WARN with the error's class only where the database can't be read" in {
      report(PasswordUse.On, google, Unavailable) ===
        Seq("WARN password_use_report_failed error=SQLTransientConnectionException")
    }

    "say with one line more that no mail is sent, and how many mailed invitations still work" in {
      val user = member(newContest().getId)
      def invited(shared: Boolean = false, unsent: Boolean = false): Long = {
        val contestId = newContest().getId
        TestData.createLink(user.getId, AccountTokenJdbc.Invitation, user.email, Some(contestId), Some("jury"),
          shared = shared, unsent = unsent): Unit
        contestId
      }
      // two mailed; not counted: one shared, one never mailed, one revoked, and a link of another purpose
      Seq(invited(), invited(), invited(shared = true), invited(unsent = true)): Unit
      AccountTokenJdbc.revokeUnused(user.getId, Seq(AccountTokenJdbc.Invitation), Some(invited())): Unit
      TestData.createLink(user.getId, AccountTokenJdbc.PasswordReset, user.email): Unit
      val first = "INFO password_use installation=on contestsOff=0 accountsWithoutSignIn=1"
      (report(PasswordUse.On, google, mail = new RecordingMailOff) ===
        Seq(first, "INFO mail_use installation=off mailedInvitationsLive=2")) and
        (report(PasswordUse.On, google) === Seq(first))
    }

    "not be waited for by the start, and not be made by the tests' apps" in testDbApp { implicit app =>
      val lifecycle = new DefaultApplicationLifecycle
      val migrations = app.injector.instanceOf[DatabaseMigrations]
      def start(mode: Mode) = new PasswordUseStartupReport(migrations, PasswordUse.On, google, Unavailable,
        new RecordingMail, app.environment.copy(mode = mode), lifecycle)
      val ((none, some), lines) = LogCapture.everyThread.lines("security.account") {
        val none = start(Mode.Test).done
        val some = start(Mode.Prod).done
        Await.result(some, 30.seconds)
        (none.isCompleted, some.isCompleted)
      }
      Await.result(lifecycle.stop(), 30.seconds): Unit
      (none must beTrue) and (some must beTrue) and (lines.size === 1) and
        (lines.head must contain("password_use_report_failed"))
    }
  }

  /** A database that gives no connection. */
  private object Unavailable extends TxRunner {
    private def refused = throw new SQLTransientConnectionException("no connection for person@example.org")
    def write[A](f: DBSession => A): A = refused
    def localTx[A](f: DBSession => A): A = refused
    def read[A](f: DBSession => A): A = refused
    def autoCommit[A](f: DBSession => A): A = refused
    def quiet: QuietTxRunner = refused
  }
}
