package db.scalikejdbc

import play.api.Application
import play.api.inject.guice.GuiceableModule
import scalikejdbc.{AutoSession, DBSession}
import testkit.{LiveWikimedia, SharedWikimedia}

import scala.concurrent.Await
import scala.concurrent.duration._

/** Mixin for tests that need a running Play application.
  *
  *  == Shared app (default) ==
  *  Call `testDbApp { implicit app => ... }` directly.  On first call the
  *  shared [[SharedPlayApp]] is initialised (reusing [[SharedTestDb]]'s
  *  container) and all tables are truncated for isolation.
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

  /** The session of the spec's own reads and writes outside a transaction: the auto session, which each
    * DAO method once defaulted to (the explicit-sessions plan's `readers-no-default`: the app's methods take
    * the caller's session, a spec passes this one; the maintainer's decision of 2026-12-19). Named `s`, as
    * the specs' own transactions name theirs (`DB.localTx { implicit s => }`): a local `s` shadows this one,
    * where another name would make the two ambiguous.
    */
  protected implicit val s: DBSession = AutoSession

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
      PlayTestDb.noneRefused(body(SharedPlayApp.app))
    } else perTestApp(additionalConfig, Nil)(body)
  }

  /** Run `body` with the shared app (truncated first, as [[testDbApp]]) whose Commons, monument lists
    * and category files answer from `fakes` for this example ([[testkit.SharedWikimedia]], testing
    * practices §2.6): set after the cleanup, and reset when `body` ends (also on a failure), with
    * the app's caches of their answers, so that nothing outlives the example. A source left out of `fakes`
    * refuses ([[testkit.LiveWikimedia]]). For a `sequential` spec only: the setting is JVM-wide.
    */
  def testDbAppFaking[T](fakes: SharedWikimedia.Fakes)(body: Application => T): T = {
    SharedPlayApp.init()
    SharedPlayApp.truncateAll()
    SharedWikimedia.set(fakes)
    try PlayTestDb.noneRefused(body(SharedPlayApp.app))
    finally SharedPlayApp.resetWikimedia()
  }

  /** Run `body` with a fresh Play application whose bindings `overrides` replace (e.g. a
    * fake [[services.imports.CommonsSource]]), on [[SharedTestDb]]'s container, truncated
    * first. The Wikimedia sources it doesn't override refuse ([[SharedWikimedia.under]]).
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
    val perTestApp = PlayTestDb.build(additionalConfig, overrides)
    try PlayTestDb.noneRefused(body(perTestApp))
    finally PlayTestDb.stop(perTestApp)
  }
}

object PlayTestDb {

  /** An app of its own on [[SharedTestDb]]'s container, with `additionalConfig` and `overrides`; the
    * Wikimedia sources that `overrides` leave out refuse without a fake ([[SharedWikimedia.under]]).
    */
  private[scalikejdbc] def build(additionalConfig: Map[String, String], overrides: Seq[GuiceableModule]): Application =
    SharedDbApp.builder()
      .configure(additionalConfig)
      .overrides(SharedMessages.overrides(additionalConfig.keys, SharedWikimedia.under(overrides)): _*)
      .build()

  /** `result`, once the example has returned it, unless it caught a refusal of the live Wikimedia
    * ([[LiveWikimedia.requireNoneRefused]]).
    */
  private[scalikejdbc] def noneRefused[T](result: T): T = {
    LiveWikimedia.requireNoneRefused()
    result
  }

  /** Stops an app of [[build]]. */
  private[scalikejdbc] def stop(app: Application): Unit =
    try Await.result(app.stop(), 30.seconds)
    // the app left the shared pool the default: a no-op unless the app's user registered a pool
    finally SharedTestDb.reregisterDefault()
}
