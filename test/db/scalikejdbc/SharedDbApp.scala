package db.scalikejdbc

import play.api.inject.guice.GuiceApplicationBuilder
import play.api.inject.{Binding, Module, bind}
import play.api.{Configuration, Environment}
import scalikejdbc.config.{DBs, TypesafeConfig, TypesafeConfigReader}
import scalikejdbc.{GlobalSettings, PlayDBApiAdapterModule}

import javax.inject.{Inject, Singleton}

/** A test app on [[SharedTestDb]]'s database that keeps the shared pool as ScalikeJDBC's default.
  *
  * Production's `scalikejdbc.PlayDBApiAdapterModule` registers Play's pool as ScalikeJDBC's default
  * at each app's start, and ScalikeJDBC's `ConnectionPool.add` sleeps a fixed 100 ms on every
  * registration ("wait a little because rarely NPE occurs", scalikejdbc-core 4.3.5). Stopping the
  * app then closed that pool, and `SharedTestDb.reregisterDefault()` registered the shared one
  * again: another 100 ms. A full run in one fork slept 50.6 s so (plan
  * 2026-11-30-test-framework-evaluation.md §12, "Where the run's time goes"). On the shared
  * container both pools reach the same database, so an app built here leaves the shared pool
  * registered: the module is replaced by [[SharedDbSettingsModule]], which applies the same
  * `scalikejdbc.global.*` settings and registers nothing. The app's own Play pool (`DBApi`,
  * which the readiness check and the job scheduler's lifecycle use) is still built and stopped
  * with it.
  *
  * An app on another database (the Gatling fixture, `SchemaBaselineSpec`'s container) and one
  * that tests production's module list (`ConnectionPoolConfigSpec`, `MigrationOrderSpec`) keep
  * the module, and call `SharedTestDb.reregisterDefault()` after their stop (testing practices §2.4).
  */
object SharedDbApp {

  /** Play's settings of the shared container's database. */
  def dbConfig: Map[String, Any] = Map(
    "db.default.driver"   -> SharedTestDb.driverClassName,
    "db.default.username" -> SharedTestDb.username,
    "db.default.password" -> SharedTestDb.password,
    "db.default.url"      -> SharedTestDb.jdbcUrl
  )

  /** A builder of an app on the shared container's database, with the shared pool as
    * ScalikeJDBC's default; `configure` and `overrides` add to it as to any builder.
    */
  def builder(): GuiceApplicationBuilder = {
    SharedTestDb.init()
    new GuiceApplicationBuilder()
      .configure(dbConfig)
      .disable[PlayDBApiAdapterModule]
      .bindings(new SharedDbSettingsModule)
  }
}

/** `PlayDBApiAdapterModule` without its pool: the app's `scalikejdbc.global.*` settings only. */
final class SharedDbSettingsModule extends Module {
  def bindings(environment: Environment, configuration: Configuration): Seq[Binding[_]] =
    Seq(bind[SharedDbSettings].toSelf.eagerly())
}

/** What `scalikejdbc.PlayDBApiAdapter` does at the app's start, but the pool's registration. */
@Singleton
final class SharedDbSettings @Inject() (configuration: Configuration) {
  private val dbs = new DBs with TypesafeConfigReader with TypesafeConfig {
    override val config = configuration.underlying
  }
  dbs.loadGlobalSettings()
  GlobalSettings.loggingSQLErrors =
    configuration.getOptional[Boolean]("scalikejdbc.global.loggingSQLErrors").getOrElse(true)
}
