package db.scalikejdbc

import play.api.Application
import services.distribution.RoundDistributionHandler
import services.imports.CommonsFileCheck
import testkit.{FakesRegistry, SharedWikimedia}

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
  *  (provided by [[PlayTestDb]]), which resets its id-keyed caches before each
  *  ([[SharedTestDb.beforeExample]]); the tables are emptied once per JVM (testing practices §2.1a). Its Wikimedia
  *  answers by key, from the fakes of the example that owns each ([[testkit.SharedWikimedia]]).
  */
object SharedPlayApp {

  @volatile private var _app: Application = _

  lazy val initialized: Boolean = {
    // the shared DB container is up and its pool is the default (SharedDbApp.builder); its Commons,
    // monument lists and category files are those each example sets (testkit.SharedWikimedia)
    _app = SharedDbApp.builder().overrides(SharedWikimedia.bindings: _*).build()
    val app = _app
    SharedWikimedia.registry.forgettingWith(forgetting => forgetAnswers(app, forgetting))

    Runtime.getRuntime.addShutdownHook(new Thread((() => {
          Try(Await.result(_app.stop(), 30.seconds))
        }): Runnable))

    true
  }

  def init(): Unit = { val _ = initialized }

  def app: Application = {
    require(initialized, "SharedPlayApp must be initialized before accessing app")
    _app
  }

  /** What `app`'s singletons keep of Wikimedia's answers, forgotten: the category files of the cut picker
    * and "Count new files", and the file checks' answers. An [[OwnDbApp]]'s and `security.ProductionFilters`'
    * own apps' before each example, whose examples share them, one at a time or at once (then each example's start
    * forgets the answers of those beside it too).
    */
  def forgetAnswers(app: Application): Unit = {
    app.injector.instanceOf[RoundDistributionHandler].forgetCategoryIds()
    app.injector.instanceOf[CommonsFileCheck].forget()
  }

  /** [[forgetAnswers]] for the keys `forgetting` names only (an example's, and those no running example owns): the
    * shared app's, and `security.ProductionFilters`' shared app's, as an example's fakes start and end
    * ([[testkit.FakesRegistry.forgettingWith]]), leaving the running examples theirs.
    */
  def forgetAnswers(app: Application, forgetting: FakesRegistry.Forgetting): Unit = {
    app.injector.instanceOf[RoundDistributionHandler].forgetCategoryIds(forgetting.name)
    app.injector.instanceOf[CommonsFileCheck].forget(forgetting.pageId)
  }

  /** Empties the tables: [[SharedTestDb.truncateAll]] (a [[testkit.ReadOnlyFixtureSpec]]'s build). */
  def truncateAll(): Unit = {
    require(initialized, "SharedPlayApp must be initialized before truncateAll()")
    SharedTestDb.cleanTables()
  }
}
