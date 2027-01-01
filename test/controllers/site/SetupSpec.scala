package controllers
package site

import db.scalikejdbc.PasswordUse
import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.User
import modules.SignInExecutionContext
import org.apache.pekko.stream.Materializer
import play.api.Application
import play.api.Configuration
import play.api.mvc.{ControllerComponents, Result, SessionCookieBaker}
import play.api.test.CSRFTokenHelper._
import play.api.test._
import services.PasswordHasher
import services.UserService
import testkit.CleanTablesEachExample
import testkit.{AccountTestSupport, AppDbSpec, LogCapture, PasswordSignIns, RecordingMail, SerialGroup, TestData}

import java.util.concurrent.{Callable, Executors}
import scala.concurrent.Future

/** P20: the first account of an empty installation is created on /setup with the configured
  * setup token, never by a public form; once an account exists, or without a token, there is
  * no such page; of two concurrent setups only one creates root.
  */
// Fixed emails kept (testing practices §1.9a): /setup creates root only on an empty database, so these examples run
// alone (no example beside them has an account), and the emails' case and spaces are what the examples test.
class SetupSpec extends AppDbSpec with AccountTestSupport with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "builds and stops a Play app of its own, runs its work on threads of its own and empties the tables before each example"

  override protected def cleanTablesReason: String =
    "/setup creates root only on a database without accounts, and its examples count them all"

  private val SetupToken = "s" * 40

  private def post(fields: (String, String)*)(implicit app: Application) =
    route(app, FakeRequest(POST, "/setup").withFormUrlEncodedBody(fields: _*).withCSRFToken).get

  private def form(token: String = SetupToken, email: String = "Root@Example.com", password: String = "root-password") =
    Seq("token" -> token, "login" -> email, "password" -> password, "repeat.password" -> password)

  "without a setup token [R-02]" should {
    "have no setup page, even on an empty database, and the login page say so" in {
      testDbApp { implicit app =>
        status(route(app, FakeRequest(GET, "/setup")).get) === NOT_FOUND
        status(post(form(): _*)) === NOT_FOUND
        User.count() === 0L
        contentAsString(route(app, FakeRequest(GET, "/auth").withCSRFToken).get) must contain(
          "This installation has no accounts yet.")
      }
    }
  }

  "with a setup token [R-02]" should {
    implicit val config: Map[String, String] = Map("wlxjury.setup.token" -> SetupToken)

    "create root once with the right token, verified, and then be gone" in {
      testDbApp { implicit app =>
        status(route(app, FakeRequest(GET, "/setup").withCSRFToken).get) === OK

        val wrong = post(form(token = "x" * 40): _*)
        status(wrong) === BAD_REQUEST
        contentAsString(wrong) must contain("The setup token is not correct.")
        status(post(form(password = "a" * 73): _*)) === BAD_REQUEST
        User.count() === 0L

        val created = post(form(): _*)
        status(created) === SEE_OTHER
        // kept signed in (no checkbox here): modules.SessionLifetimeFilter sends the session as its own
        // persistent cookie, so it is read from the cookie, not session(created)
        val baker = app.injector.instanceOf[SessionCookieBaker]
        val createdSession = baker.decodeFromCookie(cookies(created).get(baker.COOKIE_NAME))
        createdSession.get(Secured.UserName) === Some("root@example.com")
        createdSession.get(SessionLifetime.Keep) === Some("1")
        val root = User.findByEmail("root@example.com").head
        root.isRoot must beTrue
        root.emailVerified must beTrue
        PasswordSignIns.login("root@example.com", "root-password", PasswordUse.On).flatMap(_.id) === root.id

        status(route(app, FakeRequest(GET, "/setup")).get) === NOT_FOUND
        status(post(form(email = "second@example.com"): _*)) === NOT_FOUND
        User.count() === 1L
      }
    }

    "refuse to make a root who couldn't sign in while the installation's passwords are switched off" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val off = new LoginController(userServiceWith(new RecordingMail, app.configuration),
          app.injector.instanceOf[ControllerComponents], app.injector.instanceOf[SignInExecutionContext],
          passwords = PasswordUse.Off, tx = PoolTxRunner, hasher = PasswordSignIns.hasherFor(PasswordUse.Off))
        def refused(result: Future[Result]) =
          (status(result) === CONFLICT) and (contentAsString(result) must contain(
            "Switch passwords on (wlxjury.auth.passwords) to set up the first account."))

        refused(call(off.setupView(), FakeRequest(GET, "/setup").withCSRFToken))
        refused(call(off.setup(),
          FakeRequest(POST, "/setup").withFormUrlEncodedBody(form(): _*).withCSRFToken))
        User.count() === 0L

        // once an account exists there is no such page, as with passwords on
        TestData.createRoot()
        status(call(off.setupView(), FakeRequest(GET, "/setup").withCSRFToken)) === NOT_FOUND
      }
    }

    "create root from an email pasted with a tab and non-breaking spaces, stored clean" in {
      testDbApp { implicit app =>
        // inside the address a non-breaking space is no email
        status(post(form(email = "root\u00a0@example.com"): _*)) === BAD_REQUEST
        User.count() === 0L

        status(post(form(email = "\u00a0Root@Example.com\t\u00a0"): _*)) === SEE_OTHER
        User.findByEmail("root@example.com").map(_.isRoot) === Seq(true)
        PasswordSignIns.login("root@example.com", "root-password", PasswordUse.On).flatMap(_.id) must beSome
      }
    }

    "never put root's password hash in the SQL log, ScalikeJDBC's statement and failure logs on" in {
      testDbApp { implicit app =>
        val (created, lines) = LogCapture.everyThread.sql(status(post(form(): _*)))
        created === SEE_OTHER
        val hash = User.findByEmail("root@example.com").flatMap(_.password)
        (hash must haveSize(1)) and
          // the logs were on: the setup's other statements are there
          (lines.exists(_.contains("users")) must beTrue) and
          (lines.filter(l => hash.exists(l.contains)) must beEmpty)
      }
    }

    "create one root of two concurrent setups" in {
      testDbApp { implicit app =>
        val hash = PasswordHasher.default.hash("root-password")
        val pool = Executors.newFixedThreadPool(2)
        try {
          val results = Seq("first@example.com", "second@example.com")
            .map(email =>
              pool.submit(new Callable[Option[User]] {
                def call() = PoolTxRunner.quiet.autoCommit(implicit s => User.createFirstRoot(email, hash))
              }))
            .map(_.get())
          results.count(_.isDefined) === 1
          User.findAll().count(_.isRoot) === 1
        } finally pool.shutdown()
      }
    }

    "refuse a short token from the configuration" in {
      def tokenOf(value: String) =
        new UserService(new RecordingMail, Configuration("wlxjury.setup.token" -> value),
          passwords = PasswordUse.On, tx = PoolTxRunner, links = new RouteAccountLinks).setupToken
      (tokenOf(SetupToken) must beSome(SetupToken)) and (tokenOf("short") must beNone) and
        (tokenOf(" " * 40) must beNone)
    }
  }
}
