package testkit

import ch.qos.logback.classic.spi.ThrowableProxyUtil
import controllers.RouteAccountLinks
import controllers.{LoginController, UserController}
import db.scalikejdbc.PasswordUse
import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.User
import modules.{BlockingExecutionContext, SignInExecutionContext}
import play.api.Application
import play.api.Configuration
import play.api.i18n.{Lang, MessagesApi, MessagesImpl}
import play.api.mvc.{ControllerComponents, Result, Session, SessionCookieBaker}
import play.api.test.Helpers
import play.api.test.Helpers.defaultAwaitTimeout
import services.{PasswordHasher, SMTPOrWikiMail, UserService}

import java.time.ZonedDateTime
import scala.collection.mutable.ArrayBuffer
import scala.concurrent.Future

/** A mailer that keeps what it is given (or fails, with `failing`): specs read the links in
  * the mails it got. Never sends anything.
  */
class RecordingMail extends SMTPOrWikiMail(null) {
  val sent: ArrayBuffer[(User, User, String, String)] = ArrayBuffer.empty
  @volatile var failing = false

  override def sendMail(from: User, to: User, subject: String, message: String): Unit = {
    if (failing) throw new RuntimeException("mail server down")
    sent += ((from, to, subject, message))
  }

  def recipients: Seq[String] = sent.map(_._2.email).toSeq

  /** The token of the last link in the last mail (an invitation, a password or an email link). */
  def lastToken: String =
    RecordingMail.Link.findAllMatchIn(sent.last._4).toSeq.last.group(2)
}

/** The mailer of an installation without mail ([[services.SendMail.Off]]), which keeps what it is given all the same: a
  * mail somebody asked it for, where its error might be caught and logged, is in `sent`, which specs expect empty.
  */
class RecordingMailOff extends RecordingMail {
  override def switchedOff: Boolean = true
}

object RecordingMail {
  val Link = """https?://[^\s/]+/(invitation|email/confirm)/([A-Za-z0-9_-]{43})""".r
}

/** A users page whose members' wiki accounts all exist and take email, read from no Commons
  * ([[UserController.wikiAccountInfo]] asks the live one): for a spec's own [[UserController]].
  */
trait OfflineWikiAccounts extends UserController {
  override def wikiAccountInfo(users: Seq[User]): Seq[User] =
    users.map(u => if (u.wikiAccount.isEmpty) u else u.copy(hasWikiEmail = true, accountValid = true))
}

/** Controllers and helpers for the account specs: the app's messages, a recording mailer. */
trait AccountTestSupport {

  /** The session the response of a whole application sets: S3's persistent cookie (the session filter's), or Play's. */
  def sessionSet(result: Future[Result])(implicit app: Application): Session = {
    val baker = app.injector.instanceOf[SessionCookieBaker]
    Helpers.cookies(result).get(baker.COOKIE_NAME).map(c => baker.decodeFromCookie(Some(c)))
      .getOrElse(Helpers.session(result))
  }

  def messagesOf(implicit app: Application): MessagesImpl =
    MessagesImpl(Lang("en"), app.injector.instanceOf[MessagesApi])

  /** With the mails that go out after the answer sent at once, for the specs to read. */
  def userService(mail: RecordingMail)(implicit app: Application): UserService =
    userServiceWith(mail, app.configuration)

  def userServiceWith(mail: RecordingMail, configuration: Configuration,
      passwords: PasswordUse = PasswordUse.On): UserService =
    new UserService(mail, configuration, passwords = passwords, tx = PoolTxRunner, links = new RouteAccountLinks) {
      override protected def mailInBackground(send: => Unit): Unit = send
    }

  /** The users page's look-up of the members' wiki accounts reads Commons: here every wiki account
    * exists and takes email, and nothing is asked (testing practices §5.3).
    */
  def userController(mail: RecordingMail)(implicit app: Application): UserController =
    new UserController(app.injector.instanceOf[ControllerComponents], userService(mail),
      app.injector.instanceOf[BlockingExecutionContext], passwords = PasswordUse.On, tx = PoolTxRunner,
      hasher = PasswordHasher.default)
      with OfflineWikiAccounts

  def loginController(mail: RecordingMail)(implicit app: Application) =
    new LoginController(userService(mail), app.injector.instanceOf[ControllerComponents],
      app.injector.instanceOf[SignInExecutionContext], passwords = PasswordUse.On, tx = PoolTxRunner,
      hasher = PasswordHasher.default)

  /** A valid hash of `password`, made once per JVM ([[TestPasswords]]): not for a spec of hashing itself. */
  def hash(password: String): String = TestPasswords.hash(password)

  /** A member of the contest with the role, a password, and the email verified or not. */
  def account(email: String, contestId: Option[Long], role: String, password: Option[String] = Some("secret"),
      verified: Boolean = false, wikiAccount: Option[String] = None, root: Boolean = false): User =
    TestData.createAccount(User(email, email, None, if (root) Set(User.ROOT_ROLE) else Set(role), password.map(hash),
      contestId,
      wikiAccount = wikiAccount, isRoot = root,
      emailVerifiedAt = if (verified) Some(ZonedDateTime.now) else None))

  /** A person: an account with the name and email, a member of the contest with the role if a contest is given, a
    * password, the email verified unless `verified` is false, a wiki account (verified only if `wikiVerified`), or
    * root.
    */
  def person(name: String, email: String, contestId: Option[Long], role: String = "jury", verified: Boolean = true,
      password: Option[String] = Some("secret"), wiki: Option[String] = None, wikiVerified: Boolean = false,
      root: Boolean = false): User =
    TestData.createAccount(User(name, email, None, if (root) Set(User.ROOT_ROLE) else Set(role), password.map(hash),
      contestId,
      wikiAccount = wiki, isRoot = root, emailVerifiedAt = if (verified) Some(ZonedDateTime.now) else None,
      wikiAccountVerifiedAt = if (wikiVerified) Some(ZonedDateTime.now) else None))

  /** Every thread's lines a `security.account` logger wrote while `f` ran, read by the values of the example's own
    * they name ([[LogCapture.byValues]]): for a check that no line names its emails, names or tokens.
    */
  def accountLines[T](f: => T): (T, LogCapture.NamingLines) = LogCapture.byValues.lines("security.account")(f)

  /** [[accountLog]] by `whose` (the example's ids) and [[accountLines]] of one run of `f`. */
  def accountLogNaming[T](whose: LogCapture.Capture)(f: => T): (T, Seq[String], LogCapture.NamingLines) = {
    val ((result, named), lines) = accountLog(whose)(accountLines(f))
    (result, lines, named)
  }

  /** The lines a `security.account` logger wrote while `f` ran, kept by `whose` ([[LogCapture]]: the example's ids,
    * or every thread's in a serial spec).
    */
  def accountLog[T](whose: LogCapture.Capture)(f: => T): (T, Seq[String]) = {
    val (result, entries) = accountLogWithThrowables(whose)(f)
    (result, entries.map(_._1))
  }

  /** The lines a `security.account` logger wrote while `f` ran, each with the exception logged
    * with it as the log file shows it (its stack trace, causes and suppressed ones), if any.
    */
  def accountLogWithThrowables[T](whose: LogCapture.Capture)(f: => T): (T, Seq[(String, Option[String])]) = {
    val (result, events) = whose.events("security.account")(f)
    (result,
      events.map(e =>
        e.getFormattedMessage -> Option(e.getThrowableProxy).map(ThrowableProxyUtil.asString)))
  }
}
