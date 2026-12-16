package db.scalikejdbc

import play.api.Application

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
 *  (provided by [[PlayTestDb]]).  `truncateAll()` is called before each test
 *  for data isolation.
 */
object SharedPlayApp {

  private var _app: Application = _

  lazy val initialized: Boolean = {
    // the shared DB container is up and its pool is the default (SharedDbApp.builder)
    _app = SharedDbApp.builder().build()

    // Warm up the hasManyThrough actor ref used by Round.addUsers / usersRef.
    db.scalikejdbc.Round.usersRef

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

  /** Cleans the tables so each test starts with an empty database: [[SharedTestDb.truncateAll]]. */
  def truncateAll(): Unit = {
    require(initialized, "SharedPlayApp must be initialized before truncateAll()")
    SharedTestDb.cleanTables()
  }
}
