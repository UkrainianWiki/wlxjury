package db.scalikejdbc

import play.api.Application
import play.api.inject.guice.GuiceableModule

import scala.concurrent.Await
import scala.concurrent.duration._

/** Mixin for tests that need a running Play application.
 *
 *  == Shared app (default) ==
 *  Call `testDbApp { implicit app => ... }` directly.  On first call the
 *  shared [[SharedPlayApp]] is initialised (reusing [[SharedTestDb]]'s
 *  container) and all tables are truncated for isolation.
 *
 *  == Per-spec lifecycle (e.g. RoundUsersSpec) ==
 *  Call `startPlayApp()` in `beforeAll` and `stopPlayApp()` in `afterAll`.
 *  `protected var app` is then the shared application.
 *
 *  == Per-test with custom config (e.g. ImageProxyControllerSpec) ==
 *  Place `implicit val cfg: Map[String, String] = Map(...)` in scope before
 *  calling `testDbApp { implicit app => ... }`.  A fresh Play app is started
 *  on top of the shared container and stopped after the call; built by
 *  [[SharedDbApp]], it leaves the shared ScalikeJDBC pool the default.  It
 *  binds the shared app's `Langs` and `MessagesApi` rather than
 *  loading the messages again, unless the config changes them ([[SharedMessages]]).
 */
trait PlayTestDb extends TestDb {

  // Used by startPlayApp / stopPlayApp pattern (e.g. RoundUsersSpec)
  protected var app: Application = _

  /** Run `body` with a Play application.
   *
   *  With an empty `additionalConfig` (the common case), uses [[SharedPlayApp]]
   *  and truncates all tables first.
   *
   *  With a non-empty `additionalConfig`, starts a fresh Play app for this
   *  single call (sharing [[SharedTestDb]]'s container but with extra config).
   */
  def testDbApp[T](
      body: Application => T
  )(implicit additionalConfig: Map[String, String] = Map.empty): T = {
    if (additionalConfig.isEmpty) {
      SharedPlayApp.init()
      SharedPlayApp.truncateAll()
      body(SharedPlayApp.app)
    } else perTestApp(additionalConfig, Nil)(body)
  }

  /** Run `body` with a fresh Play application whose bindings `overrides` replace (e.g. a
    * fake [[services.imports.CommonsSource]]), on [[SharedTestDb]]'s container, truncated
    * first.
    */
  def testDbAppWith[T](overrides: GuiceableModule*)(
      body: Application => T
  )(implicit additionalConfig: Map[String, String] = Map.empty): T = {
    SharedTestDb.init()
    SharedTestDb.truncateAll()
    perTestApp(additionalConfig, overrides)(body)
  }

  private def perTestApp[T](additionalConfig: Map[String, String], overrides: Seq[GuiceableModule])(
      body: Application => T
  ): T = {
    val perTestApp = SharedDbApp.builder()
      .configure(additionalConfig)
      .overrides(SharedMessages.overrides(additionalConfig.keys, overrides): _*)
      .build()
    try {
      body(perTestApp)
    } finally {
      Await.result(perTestApp.stop(), 30.seconds)
      // the app left the shared pool the default: a no-op unless `body` registered a pool
      SharedTestDb.reregisterDefault()
    }
  }

  // -------------------------------------------------------------------------
  // Per-spec lifecycle (used by RoundUsersSpec)
  // -------------------------------------------------------------------------

  def startPlayApp(additionalConfig: Map[String, String] = Map.empty): Unit = {
    SharedPlayApp.init()
    SharedPlayApp.truncateAll()
    app = SharedPlayApp.app
    roundDao.usersRef
  }

  def stopPlayApp(): Unit = {
    // The shared app lives until JVM shutdown — nothing to stop here.
    // Truncate data so subsequent AutoRollback tests see an empty database.
    SharedPlayApp.truncateAll()
    SharedTestDb.reregisterDefault()
  }
}
