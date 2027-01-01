package controllers
package account.signin

import db.scalikejdbc.AccountTokenJdbc
import db.scalikejdbc.PasswordUse
import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.User
import modules.{BlockingExecutionContext, LegacyPasswordRetirement, SignInExecutionContext}
import org.apache.pekko.stream.Materializer
import org.mockito.{ArgumentMatchersSugar, IdiomaticMockito}
import play.api.Application
import play.api.mvc.{ControllerComponents, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test._
import services.{PasswordHasher, SMTPOrWikiMail, UserService}
import testkit.{AppDbSpecBase, TestData, Unique}

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import scala.concurrent.Future

/** The sign-in, profile and link requests and the stored hashes the password specs share ([[PasswordStorageSpec]],
  * [[LegacyPasswordRetirementSpec]], [[PasswordHasherBusySpec]], [[PasswordWritePathsSpec]]).
  */
trait PasswordStorageRequests { this: AppDbSpecBase with IdiomaticMockito with ArgumentMatchersSugar =>

  protected val Bcrypt4 = """\$2b\$04\$[./A-Za-z0-9]{53}"""
  protected val Legacy = "[0-9a-f]{40}"

  protected def legacy(password: String): String =
    MessageDigest.getInstance("SHA-1").digest(password.getBytes(UTF_8)).map(b => f"${b & 0xff}%02x").mkString

  protected def userService(implicit app: Application) =
    new UserService(mock[SMTPOrWikiMail], app.configuration, passwords = PasswordUse.On, tx = PoolTxRunner,
      links = new RouteAccountLinks)

  protected def loginController(implicit app: Application) =
    new LoginController(userService, app.injector.instanceOf[ControllerComponents],
      app.injector.instanceOf[SignInExecutionContext], passwords = PasswordUse.On, tx = PoolTxRunner,
      hasher = PasswordHasher.default)

  protected def userController(implicit app: Application) =
    new UserController(app.injector.instanceOf[ControllerComponents], userService,
      app.injector.instanceOf[BlockingExecutionContext], passwords = PasswordUse.On, tx = PoolTxRunner,
      hasher = PasswordHasher.default)

  protected def signIn(login: String, password: String)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(loginController.auth(),
      FakeRequest(POST, "/auth").withFormUrlEncodedBody("login" -> login, "password" -> password).withCSRFToken)
  }

  protected def signedIn(result: Future[Result]): Boolean = session(result).get(Secured.UserName).isDefined

  protected def stored(id: Long): Option[String] = User.findById(id).flatMap(_.password)

  protected def as[A](user: User, contestId: Option[Long] = None)(request: FakeRequest[A]): FakeRequest[A] =
    request.withSession(Seq(Secured.UserName -> user.email) ++ contestId.map(Secured.CurrentContestId -> _.toString): _*)

  /** The own profile with a new password, and the current one (N2: needed for it). */
  protected def saveProfile(user: User, password: String, current: String = "strong")(
      implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController.saveUser(),
      as(user)(FakeRequest(POST, "/users/save")).withFormUrlEncodedBody(
        "id" -> user.getId.toString,
        // an invited account has no name yet; the form needs one
        "fullname" -> Some(user.fullname).filter(_.nonEmpty).getOrElse("Name"), "email" -> user.email,
        "password" -> password,
        "currentPassword" -> current
      ).withCSRFToken)
  }

  /** Accepts an invitation (or a password link: the same form) for the account with `password`. */
  protected def acceptLink(user: User, password: String)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    val (_, token) =
      TestData.createLink(user.getId, AccountTokenJdbc.Invitation, user.email)
    call(loginController.acceptInvitation(),
      FakeRequest(POST, "/invitation").withFormUrlEncodedBody(
        "token" -> token, "password" -> password, "repeat.password" -> password).withCSRFToken)
  }

  protected def root(email: String = Unique.email("root"), hash: String = PasswordHasher.default.hash("strong")) =
    TestData.createAccount(User("Root", email, password = Some(hash), roles = Set(User.ROOT_ROLE)))

  protected def retireNow(): Int = new LegacyPasswordRetirement().runOnce()
}
