package modules

import db.scalikejdbc.{AccountTokenJdbc, ContestJuryJdbc, PasswordUse, TxRunner}
import play.api.inject.ApplicationLifecycle
import play.api.{Environment, Logger, Mode}
import services.oauth.OAuthSettings
import services.{SendMail, SignInWays}

import java.util.concurrent.{ExecutorService, Executors}
import javax.inject.{Inject, Singleton}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

/** What the log says at start of the password and mail switches (modularization P2,
  * docs/plans/2026-12-30-password-switches-plan.md): the installation's, the number of contests that are off, and of
  * accounts with no way to sign in without a password ([[SignInWays.leftOutOfInstallation]], with the providers
  * offered on any host; root's page counts with its own host's). Numbers only, nobody's id. On `security.account`,
  * which production writes at INFO; WARN where somebody can't sign in: accounts are counted while the installation is
  * off, or contests are off while no provider is configured any more (the start goes on: root's password still works).
  * While the installation sends no mail (`wlxjury.auth.mail`), one line more says so, with the number of invitations
  * mailed before that still work.
  */
class PasswordUseReport(passwords: PasswordUse, oauth: OAuthSettings, tx: TxRunner, mail: SendMail) {

  private val logger = Logger("security.account")

  /** One report; a failure is logged with the error's class only. */
  def run(): Unit =
    try {
      val offered = oauth.configured
      val (contestsOff, accounts) = tx.read { implicit s =>
        (ContestJuryJdbc.passwordsOff().size, SignInWays.leftOutOfInstallation(offered))
      }
      val state = if (passwords.installation) "on" else "off"
      val line = s"password_use installation=$state contestsOff=$contestsOff accountsWithoutSignIn=$accounts"
      if (passwords.installation || accounts == 0) logger.info(line) else logger.warn(line)
      if (contestsOff > 0 && offered.isEmpty) logger.warn(s"password_use_no_provider contestsOff=$contestsOff")
      if (mail.switchedOff) {
        val invitations = tx.read(implicit s => AccountTokenJdbc.countLiveMailedInvitations())
        logger.info(s"mail_use installation=off mailedInvitationsLive=$invitations")
      }
    } catch {
      case NonFatal(e) => logger.warn(s"password_use_report_failed error=${e.getClass.getSimpleName}")
    }
}

/** [[PasswordUseReport]] once when the app starts (bound eagerly in [[AppModule]]), after the migrations (`migrations`
  * is injected for that: modules.MigrationOrderSpec). In the background, on a thread of its own stopped with the app:
  * neither the start nor readiness waits for it. Not in Mode.Test, where each of the tests' apps would count the
  * accounts of the specs beside it.
  */
@Singleton
class PasswordUseStartupReport @Inject() (
    migrations: DatabaseMigrations,
    passwords: PasswordUse,
    oauth: OAuthSettings,
    tx: TxRunner,
    mail: SendMail,
    environment: Environment,
    lifecycle: ApplicationLifecycle
) {

  private val executor: Option[ExecutorService] = Option.when(environment.mode != Mode.Test) {
    Executors.newSingleThreadExecutor { (r: Runnable) =>
      val thread = new Thread(r, "password-use-report")
      thread.setDaemon(true)
      thread
    }
  }
  lifecycle.addStopHook(() => Future.successful(executor.foreach(_.shutdownNow())))

  /** Done once the report is logged; at once where there is none. */
  val done: Future[Unit] = executor.fold(Future.unit) { e =>
    Future(new PasswordUseReport(passwords, oauth, tx, mail).run())(ExecutionContext.fromExecutorService(e))
  }
}
