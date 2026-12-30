package controllers
package contest

import controllers.account.own.OwnProfileRequests
import db.scalikejdbc.{PasswordUse, PoolTxRunner, User}
import modules.BlockingExecutionContext
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.{ControllerComponents, Result, Session}
import play.api.test.CSRFTokenHelper._
import play.api.test._
import services.oauth.{OAuthProviders, OAuthSettings}
import testkit.SignIn.sessionFor
import testkit.{AppDbSpec, AuthzCast, CleanTablesEachExample, SerialGroup, TestData, Unique}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** Root's page of the installation's password switch ([[SignInSwitchController.installation]]): its state, the number of
  * accounts that depend on a password, and each contest's. Read only, and root's only. The counts' own rules are
  * `services.SignInWaysSpec`'s and `services.SignInWaysInstallationSpec`'s.
  */
class InstallationSignInSpec extends AppDbSpec with SerialGroup with CleanTablesEachExample with OwnProfileRequests {
  override protected def serialReason: String =
    "counts every account of the installation, and empties the tables before each example"

  override protected def cleanTablesReason: String =
    "the page lists every contest and counts every account"

  // the cleanup, and the example's own tag (FakeOAuth)
  override protected def before: Any = {
    super[CleanTablesEachExample].before
    super[OwnProfileRequests].before
  }

  private def installation(by: Session, passwords: PasswordUse = PasswordUse.On, offered: OAuthSettings = settings)(
      implicit app: Application): Future[Result] = {
    val controller = new SignInSwitchController(app.injector.instanceOf[ControllerComponents],
      app.injector.instanceOf[BlockingExecutionContext], offered, passwords, PoolTxRunner)
    call(controller.installation(), get("/admin/sign-in", session = by).withCSRFToken)
  }

  private def session(by: User, current: Option[Long] = None): Session = Session(sessionFor(by, current).toMap)

  private def accounts(page: Document): String = page.select("#installation-left-out").text

  "root's page of the installation's passwords [R-07]" should {

    "show the state, the setting, the number of accounts, and each contest's state, number and link" in testDbApp {
      implicit app =>
        val root = TestData.createRoot()
        link(root, OAuthProviders.Google): Unit
        val (on, off) = (contestWith(passwordsOn = true), contestWith(passwordsOn = false))
        val both = account(Unique.email("both"), Some(on), "jury", Some(Secret))
        TestData.addMembership(both.getId, off, "jury")
        account(Unique.email("off"), Some(off), "jury", Some(Secret)): Unit
        val linked = account(Unique.email("linked"), Some(off), "jury", Some(Secret))
        link(linked, OAuthProviders.Wikimedia): Unit

        val result = installation(session(root))
        val page = pageOf(result)
        def row(id: Long) = page.select(s"#installation-contests tr[data-contest=$id]").first
        def cells(id: Long) = row(id).select("td").asScala.map(_.text).toList
        (status(result) === OK) and (header(CACHE_CONTROL, result) === Some("no-store")) and
          (page.select("#installation-state").text must startWith("Passwords are switched on for the installation")) and
          (page.select("#installation-setting").text must contain("wlxjury.auth.passwords")) and
          (accounts(page) === "Accounts with no way to sign in without a password: 2") and
          (page.select("#installation-counted").text must contain(
            "root accounts, series admins and the active members")) and
          // "both" keeps a password through the contest that is on, were the other's off
          (cells(off) === List("Off", "1")) and (cells(on) === List("On", "1")) and
          (row(off).select("a").attr("href") === s"/admin/contests/$off/sign-in") and
          (page.select("main form[method=post], #installation-contests form").size === 0) and
          (page.text must not(contain("installation.sign.in"))) and
          (page.select("#pages-menu #menu-passwords[aria-current=page]").size === 1)
    }

    "say that the installation is off" in testDbApp { implicit app =>
      pageOf(installation(session(TestData.createRoot()), PasswordUse.Off)).select("#installation-state").text must
        startWith("Passwords are switched off for the whole installation")
    }

    "count everybody, and say so, where the host offers no provider" in testDbApp { implicit app =>
      val root = TestData.createRoot()
      link(root, OAuthProviders.Google): Unit
      val page = pageOf(installation(session(root), offered = OAuthSettings.disabled))
      (accounts(page) must endWith(": 1")) and (page.select("#installation-no-provider").size === 1) and
        (page.select("#installation-may").size === 0)
    }

    "be root's only" in testDbApp { implicit app =>
      val Seq(id, other) = Seq.fill(2)(contestWith(passwordsOn = true))
      val cast = AuthzCast(id, other, inactive = AuthzCast.Inactive.NoRoleHere("admin"), tag = Unique.tag()).create()
      val denied = Seq(cast.otherAdmin -> other, cast.organizer -> id, cast.juror -> id, cast.inactive.get -> other,
        account(Unique.email("admin"), Some(id), "admin") -> id)
      forall(denied) { case (user, current) =>
        status(installation(session(user, Some(current)))) === FORBIDDEN
      } and (redirectLocation(installation(Session())) must beSome(startWith("/auth"))) and
        (status(route(app, get("/admin/sign-in", "localhost", session(TestData.createRoot())).withCSRFToken).get) === OK)
    }
  }
}
