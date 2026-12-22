package db.scalikejdbc

import play.api.Application
import services.distribution.RoundDistributionHandler
import services.imports.CommonsFileCheck
import testkit.SharedWikimedia

import scala.concurrent.Await
import scala.concurrent.duration._
import scala.util.Try

/** JVM-wide singleton Play application for controller/service tests.
  *
  *  Reuses [[SharedTestDb]]'s MariaDB container — there is only one container
  *  per test JVM.  Built by [[SharedDbApp]], it leaves `SharedTestDb`'s pool
  *  ScalikeJDBC's default: its own Play pool serves only what injects `DBApi`.
  *
  *  Tests that need a Play `Application` call `testDbApp { implicit app => … }`
  *  (provided by [[PlayTestDb]]), which resets its caches and Wikimedia before each
  *  ([[SharedTestDb.beforeExample]]); the tables are emptied once per JVM (testing practices §2.1a).
  */
object SharedPlayApp {

  @volatile private var _app: Application = _

  lazy val initialized: Boolean = {
    // the shared DB container is up and its pool is the default (SharedDbApp.builder); its Commons,
    // monument lists and category files are those each example sets (testkit.SharedWikimedia)
    _app = SharedDbApp.builder().overrides(SharedWikimedia.bindings: _*).build()

    Runtime.getRuntime.addShutdownHook(new Thread(() => {
      Try(Await.result(_app.stop(), 30.seconds))
    }))

    true
  }

  def init(): Unit = { val _ = initialized }

  def app: Application = {
    require(initialized, "SharedPlayApp must be initialized before accessing app")
    _app
  }

  /** Before each example ([[SharedTestDb.beforeExample]]): the example's Wikimedia reset to the app's own
    * ([[testkit.SharedWikimedia]], testing practices §2.6), and, once the app is built, what its singletons
    * kept of the last example's answers forgotten: the category files of the cut picker and "Count new files"
    * and the file checks' answers.
    */
  private[scalikejdbc] def resetWikimedia(): Unit = {
    SharedWikimedia.reset()
    val app = _app
    if (app != null) forgetAnswers(app)
  }

  /** What `app`'s singletons keep of Wikimedia's answers, forgotten: the category files of the cut picker
    * and "Count new files", and the file checks' answers. The shared app's before each example, and an
    * [[OwnDbApp]]'s and `security.ProductionFilters`' apps', whose examples share them.
    */
  def forgetAnswers(app: Application): Unit = {
    app.injector.instanceOf[RoundDistributionHandler].forgetCategoryIds()
    app.injector.instanceOf[CommonsFileCheck].forget()
  }

  /** Empties the tables: [[SharedTestDb.truncateAll]] (a [[testkit.ReadOnlyFixtureSpec]]'s build). */
  def truncateAll(): Unit = {
    require(initialized, "SharedPlayApp must be initialized before truncateAll()")
    SharedTestDb.cleanTables()
  }
}
