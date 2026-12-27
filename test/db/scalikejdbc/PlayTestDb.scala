package db.scalikejdbc

import play.api.Application
import play.api.inject.guice.GuiceableModule
import scalikejdbc.{AutoSession, DBSession}
import testkit.{ExampleScope, SharedWikimedia}

import scala.concurrent.Await
import scala.concurrent.duration._

/** Mixin for tests that need a running Play application.
  *
  *  == Shared app (default) ==
  *  Call `testDbApp { implicit app => ... }` directly.  On first call the
  *  shared [[SharedPlayApp]] is initialised (reusing [[SharedTestDb]]'s
  *  container); each call resets the id-keyed caches ([[SharedTestDb.beforeExample]]). The tables are emptied once per JVM, not per
  *  call: an example's rows sit beside those of the examples before it (testing
  *  practices §2.1a).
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
    *  ([[SharedTestDb.beforeExample]] first).
    *
    *  With a non-empty `additionalConfig`, starts a fresh Play app for this
    *  single call (sharing [[SharedTestDb]]'s container but with extra config; [[SharedTestDb.beforeExample]]
    *  first too).
    */
  def testDbApp[T](
      body: Application => T
  )(implicit additionalConfig: Map[String, String] = Map.empty): T = {
    if (additionalConfig.isEmpty) {
      SharedPlayApp.init()
      SharedTestDb.beforeExample()
      ExampleScope.checked(body(SharedPlayApp.app))
    } else perTestApp(additionalConfig, Nil)(body)
  }

  /** Run `body` with the shared app (as [[testDbApp]]) whose Commons, monument lists
    * and category files answer from `fakes` the keys they own ([[testkit.SharedWikimedia]], testing
    * practices §2.6): registered after [[SharedTestDb.beforeExample]] for `body`, and ended with it (also on a
    * failure), with what the app keeps of their answers for those keys, so that nothing outlives the example. A
    * source left out of `fakes`, and a key no example owns, refuses ([[testkit.LiveWikimedia]]). Examples that run
    * at once each have their own, their keys being their own.
    */
  def testDbAppFaking[T](fakes: SharedWikimedia.Fakes)(body: Application => T): T = {
    SharedPlayApp.init()
    SharedTestDb.beforeExample()
    ExampleScope.checked(SharedWikimedia.faking(fakes)(body(SharedPlayApp.app)))
  }

  /** Run `body` with a fresh Play application whose bindings `overrides` replace (e.g. a
    * fake [[services.imports.CommonsSource]]), on [[SharedTestDb]]'s container
    * ([[SharedTestDb.beforeExample]] first). The Wikimedia sources it doesn't override refuse ([[SharedWikimedia.under]]).
    */
  def testDbAppWith[T](overrides: GuiceableModule*)(
      body: Application => T
  )(implicit additionalConfig: Map[String, String] = Map.empty): T = {
    perTestApp(additionalConfig, overrides)(body)
  }

  private def perTestApp[T](additionalConfig: Map[String, String], overrides: Seq[GuiceableModule])(
      body: Application => T
  ): T = {
    // the container first, and the caches reset, as for the shared app
    SharedTestDb.init()
    SharedTestDb.beforeExample()
    ExampleScope.checked {
      val perTestApp = PlayTestDb.build(additionalConfig, overrides)
      try body(perTestApp)
      finally PlayTestDb.stop(perTestApp)
    }
  }
}

object PlayTestDb {

  /** An app of its own on [[SharedTestDb]]'s container, with `additionalConfig` and `overrides`; the
    * Wikimedia sources that `overrides` leave out refuse without a fake ([[SharedWikimedia.under]]).
    */
  private[scalikejdbc] def build(additionalConfig: Map[String, String], overrides: Seq[GuiceableModule])
      : Application = {
    // a setting whose effect is the JVM's or every row's only when the spec runs alone (SharedDbApp.jvmWide)
    SharedDbApp.requireAppScoped(additionalConfig)
    SharedDbApp.builder()
      .configure(additionalConfig)
      .overrides(SharedMessages.overrides(additionalConfig.keys, SharedWikimedia.under(overrides)): _*)
      .build()
  }

  /** Stops an app of [[build]]. */
  private[scalikejdbc] def stop(app: Application): Unit =
    try Await.result(app.stop(), 30.seconds)
    // the app left the shared pool the default: a no-op unless the app's user registered a pool
    finally SharedTestDb.reregisterDefault()
}
