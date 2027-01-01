package controllers
package account.signin

import db.scalikejdbc.PasswordUse
import db.scalikejdbc.PoolTxRunner
import modules.SignInExecutionContext
import org.mockito.{ArgumentMatchersSugar, IdiomaticMockito}
import play.api.Application
import play.api.mvc.ControllerComponents
import play.api.test.Helpers
import services.{PasswordHasher, SMTPOrWikiMail, UserService}
import testkit.AppDbSpecBase

/** The login controllers of [[LoginControllerSpec]] and [[LoginEmptyDatabaseSpec]]: on stubbed components, or with
  * the app's messages for the pages' text; the user service's mailer a mock.
  */
trait LoginControllers { this: AppDbSpecBase with IdiomaticMockito with ArgumentMatchersSugar =>

  protected def userService(implicit app: Application) =
    new UserService(mock[SMTPOrWikiMail], app.configuration, passwords = PasswordUse.On, tx = PoolTxRunner,
      links = new RouteAccountLinks)
  protected def signIn(implicit app: Application) = app.injector.instanceOf[SignInExecutionContext]

  protected def login(implicit app: Application) =
    new LoginController(userService, Helpers.stubControllerComponents(), signIn, passwords = PasswordUse.On,
      tx = PoolTxRunner, hasher = PasswordHasher.default)

  /** With the app's messages, for the pages' text. */
  protected def appLogin(implicit app: Application) =
    new LoginController(userService, app.injector.instanceOf[ControllerComponents], signIn, passwords = PasswordUse.On,
      tx = PoolTxRunner, hasher = PasswordHasher.default)
}
