package controllers
package account.own

import controllers.account.signin.FakeOAuth
import db.scalikejdbc.{ContestJuryJdbc, PasswordUse, PoolTxRunner, TxRunner, User, UserIdentity, UserIdentityJdbc}
import modules.BlockingExecutionContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.mvc.{ControllerComponents, Result, Session}
import play.api.test.CSRFTokenHelper._
import play.api.test._
import play.api.{Application, Configuration}
import services.PasswordHasher
import services.oauth.{ExternalProfile, OAuthProvider, OAuthProviders, OAuthSettings}
import testkit.{AppDbSpecBase, OfflineWikiAccounts, RecordingMail, TestData, Unique}

import java.time.ZonedDateTime
import scala.concurrent.Future

/** The own profile's page and save, and accounts with linked identities, for the specs of a profile without a password
  * to use. Each example has providers and subjects of its own, as examples at once sign in as accounts of their own.
  */
trait OwnProfileRequests extends FakeOAuth { this: AppDbSpecBase =>

  protected val Secret = "secret"

  /** The settings of an installation that offers only Google. */
  protected val googleOnly = new OAuthSettings(Configuration.from(Map(
    "oauth.google.clientId" -> "google-client",
    "oauth.google.clientSecret" -> "google-secret",
    "oauth.google.hosts" -> Seq(Host))))

  protected def contestWith(passwordsOn: Boolean): Long = {
    val id = newContest().getId
    ContestJuryJdbc.setPasswordsOn(id, passwordsOn): Unit
    id
  }

  /** A juror of a new contest with passwords on or off, their email verified. */
  protected def juror(password: Option[String] = None, passwordsOn: Boolean = true): User =
    account(Unique.email("juror"), Some(contestWith(passwordsOn)), "jury", password, verified = true)

  /** A juror whose legacy password was retired: a hash is stored, but none that signs in. */
  protected def retired(hash: String): User = {
    val user = TestData.createAccount(User("Retired", Unique.email("retired"), password = Some(hash),
      emailVerifiedAt = Some(ZonedDateTime.now)))
    TestData.addMembership(user.getId, contestWith(passwordsOn = true), "jury")
    stored(user)
  }

  protected def stored(user: User): User = User.findById(user.getId).get

  /** Links a new identity of the provider to the account; its subject. */
  protected def link(user: User, provider: String): String = {
    val subject = s"$provider${Unique.tag()}"
    UserIdentityJdbc.create(UserIdentity(provider, subject, user.getId))
    subject
  }

  protected def linked(provider: String, subject: String): Boolean =
    UserIdentityJdbc.find(provider, subject).nonEmpty

  /** A controller whose `profile.provider` signs in as `profile`. */
  protected def signingIn(profile: ExternalProfile)(implicit app: Application): OAuthController = {
    val fake = new FakeProvider(profile.provider)
    fake.profile = profile
    controllerWith(new OAuthProviders(Seq[OAuthProvider](fake)))
  }

  protected def profiles(mail: RecordingMail = new RecordingMail, offered: OAuthSettings = settings,
      tx: TxRunner = PoolTxRunner)(implicit app: Application): UserController =
    new UserController(app.injector.instanceOf[ControllerComponents], userService(mail),
      app.injector.instanceOf[BlockingExecutionContext], ThemeCookies.default, offered, passwords = PasswordUse.On,
      tx = tx, hasher = PasswordHasher.default) with OfflineWikiAccounts

  protected def open(user: User, session: Session, offered: OAuthSettings = settings)(implicit
      app: Application): Future[Result] =
    call(profiles(offered = offered).editUser(user.getId),
      get(s"/users/${user.getId}", session = session).withCSRFToken)

  protected def pageOf(result: Future[Result]): Document = {
    status(result): Unit
    Jsoup.parse(contentAsString(result))
  }

  /** The own profile's form of `user` with `changes`, sent with `session`. */
  protected def save(user: User, session: Session, to: UserController, changes: (String, String)*)(implicit
      app: Application): Future[Result] =
    call(to.saveUser(),
      FakeRequest(POST, "/users/save").withHeaders(HOST -> Host).withSession(session.data.toSeq: _*)
        .withFormUrlEncodedBody((Map("id" -> user.getId.toString, "fullname" -> user.fullname,
          "email" -> user.email, "wikiAccount" -> user.wikiAccount.getOrElse("")) ++ changes).toSeq: _*)
        .withCSRFToken)

  /** The browser's session after `result`: the one it sent, unless `result` sets another. */
  protected def after(result: Future[Result], before: Session): Session =
    await(result).newSession.getOrElse(before)
}
