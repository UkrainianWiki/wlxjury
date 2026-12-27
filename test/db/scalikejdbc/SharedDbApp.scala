package db.scalikejdbc

import play.api.inject.guice.GuiceApplicationBuilder
import play.api.inject.{Binding, Module, bind}
import play.api.{Configuration, Environment, LoggerConfigurator}
import scalikejdbc.config.{DBs, TypesafeConfig, TypesafeConfigReader}
import scalikejdbc.{GlobalSettings, PlayDBApiAdapterModule}
import testkit.SpecGate

import java.net.URL
import java.util.{Collections, Enumeration => JEnumeration}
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
  *
  * It also leaves logback as it is: Play's builder configures logging at every app's start
  * (`GuiceApplicationBuilder.configureLoggerFactory`, the `LoggerConfigurator` that play-logback's
  * `logger-configurator.properties` names), which resets logback's context (every logger's level,
  * appender and turbo filter, `LoggerContext.reset`) beside the specs in flight. An app built here
  * runs in an [[Environment]] whose class loader doesn't find that resource, so Play takes the
  * JVM's logger factory as it is; Play's configuration of it (the test config, `logback-test.xml`,
  * with Play's JUL bridge) is applied once in the JVM, before the first app built here
  * ([[playLogging]]). The plan's `own-app-spike` (docs/plans/2026-12-23-parallel-tests-next.md §3).
  */
object SharedDbApp {

  /** The resource by which Play finds its logging configurator (`play.api.LoggerConfigurator.apply`). */
  private[scalikejdbc] val LoggerConfiguratorResource = "logger-configurator.properties"

  /** The test classes' loader without [[LoggerConfiguratorResource]]: classes and every other resource are the
    * parent's.
    */
  private final class KeptLogging(parent: ClassLoader) extends ClassLoader(parent) {
    override def getResource(name: String): URL =
      if (name == LoggerConfiguratorResource) null else super.getResource(name)

    override def getResources(name: String): JEnumeration[URL] =
      if (name == LoggerConfiguratorResource) Collections.emptyEnumeration() else super.getResources(name)
  }

  /** The environment of the apps built here: Play's builder's default (`Environment.simple()`, `Mode.Test`), its
    * class loader without Play's logging configurator.
    */
  private[scalikejdbc] lazy val environment: Environment = {
    val simple = Environment.simple()
    simple.copy(classLoader = new KeptLogging(simple.classLoader))
  }

  /** Play's configuration of logback, as the builder applies it at an app's start, once in the JVM: the first app
    * built here waits for it, and no app built here applies it again.
    */
  private lazy val playLogging: Unit = {
    val simple = Environment.simple()
    LoggerConfigurator(simple.classLoader).foreach(_.configure(simple, Configuration.empty, Map.empty))
  }

  /** Play's settings of the shared container's database. */
  def dbConfig: Map[String, Any] = Map(
    "db.default.driver" -> SharedTestDb.driverClassName,
    "db.default.username" -> SharedTestDb.username,
    "db.default.password" -> SharedTestDb.password,
    "db.default.url" -> SharedTestDb.jdbcUrl
  )

  /** A builder of an app on the shared container's database, with the shared pool as
    * ScalikeJDBC's default; `configure` and `overrides` add to it as to any builder.
    */
  def builder(): GuiceApplicationBuilder = {
    SharedTestDb.init()
    playLogging
    GuiceApplicationBuilder(environment = environment)
      .configure(dbConfig)
      .disable[PlayDBApiAdapterModule]
      .bindings(new SharedDbSettingsModule)
  }

  /** The settings of `config` whose effect at an app's start is the JVM's or the whole database's, not the app's:
    * a job scheduler started (`jobs.mode` other than inline: its poll claims every queued job), the round counts'
    * timer (`roundCounts.mode` other than manual: it recounts every round), the legacy passwords' timer
    * (`wlxjury.legacyPasswords.retire`: every account), the slow-statement threshold
    * ([[SqlLogging.SlowMillisKey]], the JVM's) and ScalikeJDBC's settings (`scalikejdbc.global.*`, the JVM's), and the
    * timing filter (`modules.RequestTimingFilter`, which wraps ScalikeJDBC's JVM-wide statement listener and puts
    * back, at its stop, the one it found).
    */
  def jvmWide(config: Map[String, Any]): Seq[String] = config.toSeq.collect {
    case (k @ "jobs.mode", v) if String.valueOf(v) != "inline"                                => k
    case (k @ "roundCounts.mode", v) if String.valueOf(v) != "manual"                         => k
    case (k @ "wlxjury.legacyPasswords.retire", v) if String.valueOf(v) != "false"            => k
    case (k, _) if k == SqlLogging.SlowMillisKey || k.startsWith("scalikejdbc.global")        => k
    case (k @ "play.filters.enabled", v) if String.valueOf(v).contains("RequestTimingFilter") => k
  }.sorted

  /** Refuses an app with a setting of [[jvmWide]] while specs run beside one another (`besideOthers`: a spec outside
    * the serial group holds the JVM's gate shared, [[testkit.SpecGate]]): only a spec of the serial group, alone in
    * its JVM, builds one (testing practices §2.7).
    */
  def requireAppScoped(config: Map[String, Any], besideOthers: => Boolean = SpecGate.jvm.heldShared > 0): Unit = {
    val wide = jvmWide(config)
    require(wide.isEmpty || !besideOthers,
      s"an app with ${wide.mkString(", ")} beside other specs: its effect is the JVM's or every row's, so the spec " +
        "is one of the serial group (testing practices §2.7)")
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
