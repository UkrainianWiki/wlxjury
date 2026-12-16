package db.scalikejdbc

import play.api.Application
import scalikejdbc.{DB, SQL}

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

  /** Truncate all data tables so each spec/test starts with an empty database. */
  def truncateAll(): Unit = {
    require(initialized, "SharedPlayApp must be initialized before truncateAll()")
    // never under a lock spec's operation that may still write (HeldRoundLock)
    HeldRoundLock.requireNoStuckOperation()
    DB.autoCommit { implicit session =>
      SQL("SET FOREIGN_KEY_CHECKS=0").execute.apply()
      SharedTestDb.dataTables.foreach(t => SQL(s"TRUNCATE TABLE `$t`").execute.apply())
      // the catalogue keeps the criteria V83 ships, which no test adds
      SQL(s"DELETE FROM criterion WHERE id > ${org.intracer.wmua.Criterion.Shipped.size}").execute.apply()
      SQL("SET FOREIGN_KEY_CHECKS=1").execute.apply()
    }
    // TRUNCATE resets AUTO_INCREMENT, so round ids are reused
    RoundImageCounts.clear()
    RegionCountCache.clear()
  }
}
