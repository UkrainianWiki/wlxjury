package security

import com.typesafe.config.{Config, ConfigFactory, ConfigResolveOptions}
import db.scalikejdbc.{SharedDbApp, SharedMessages, SharedPlayApp, SharedTestDb}
import play.api.inject.guice.GuiceableModule
import play.api.{Application, Configuration}
import play.filters.csp.CSPConfig
import testkit.{ExampleScope, LiveWikimedia, SharedWikimedia}

import java.io.File
import scala.concurrent.Await
import scala.concurrent.duration.Duration
import scala.util.Try

/** The release's filter settings (`conf/application.conf`; the tests' config,
  * `test/resources/application.conf`, runs without the content security policy and with the
  * CSRF filter off): which filters run in which order, the content security policy
  * (`play.filters.csp`), the other security headers and the CSRF filter's settings.
  */
object ProductionFilters {

  /** The paths taken from the release's config. */
  val Paths: Seq[String] = Seq(
    "play.filters.enabled", "play.filters.disabled", "play.filters.csp", "play.filters.headers",
    "play.filters.csrf", "wlxjury.headers"
  )

  /** `conf/application.conf` over Play's reference config; its database settings stay
    * unresolved (they come from the environment), nothing here reads them.
    */
  lazy val release: Config =
    ConfigFactory.parseFile(new File("conf/application.conf"))
      .withFallback(ConfigFactory.defaultReference())
      .resolve(ConfigResolveOptions.noSystem().setAllowUnresolved(true))

  /** [[Paths]] of [[release]], to lay over an app's config. */
  lazy val settings: Configuration =
    Configuration(Paths.map(release.withOnlyPath).reduce(_ withFallback _))

  /** The `Content-Security-Policy` header the release sends, as Play's CSPFilter builds it. */
  lazy val cspHeader: String = {
    val config = CSPConfig.fromConfiguration(Configuration(release))
    config.directives.map(d => s"${d.name} ${d.value}").mkString("; ")
  }

  /** The policy's directives, by name. */
  lazy val cspDirectives: Map[String, Seq[String]] =
    CSPConfig.fromConfiguration(Configuration(release)).directives
      .map(d => d.name -> d.value.trim.split("\\s+").toSeq).toMap

  /** `body` with the JVM-wide app that has the release's filters and their settings (CSRF on),
    * on the shared database ([[SharedTestDb.beforeExample]] first): started at its first use, like
    * [[db.scalikejdbc.SharedPlayApp]], and never stopped by a spec (a shutdown hook stops it).
    * So `body` must not stop it: no `running(app)`, no `app.stop()`, no `TestServer` (whose stop
    * stops the app). Its app-level state lives as long as the JVM: the pre-S3 upgrade window
    * ([[modules.SessionUpgradeWindow]]) is read once, at the first old cookie, so an example
    * that moves the window's row needs a fresh app ([[withApp]]); so does one that binds its own
    * modules or needs other config ([[withAppWith]], [[OwnApp]]).
    */
  def withSharedApp[T](body: Application => T): T = {
    val app = shared
    require(!app.actorSystem.whenTerminated.isCompleted,
      "the shared production-filter app was stopped by a spec: never use running(app), TestServer or app.stop() on it")
    SharedTestDb.beforeExample()
    ExampleScope.checked(body(app))
  }

  /** [[withSharedApp]] whose Commons, monument lists and category files answer from `fakes` the keys they own
    * (testing practices §2.6), until `body` ends, with what the app keeps of their answers for those keys; a source
    * left out, and a key no example owns, refuses ([[LiveWikimedia]]).
    */
  def withSharedAppFaking[T](fakes: SharedWikimedia.Fakes)(body: Application => T): T =
    withSharedApp(app => SharedWikimedia.faking(fakes)(body(app)))

  private lazy val shared: Application = {
    SharedTestDb.init()
    val app = build(Map.empty, Nil)
    // what the app's singletons keep of Wikimedia's answers, forgotten for an example's keys as its fakes start
    // and end, as the shared app's
    SharedWikimedia.registry.forgettingWith(forgetting => SharedPlayApp.forgetAnswers(app, forgetting))
    Runtime.getRuntime.addShutdownHook(new Thread((() => {
          Try(Await.result(app.stop(), Duration(30, "seconds")))
        }): Runnable))
    app
  }

  /** `body` with a fresh app that has the release's filters and their settings (CSRF on), on the
    * shared database, stopped after it: for an example that the shared app
    * ([[withSharedApp]]) can't serve.
    */
  def withApp[T](body: Application => T): T = withAppWith(Map.empty)(body)

  /** [[withApp]] with more `config` and binding `overrides`. */
  def withAppWith[T](config: Map[String, Any], overrides: GuiceableModule*)(body: Application => T): T = {
    SharedTestDb.init()
    SharedTestDb.beforeExample()
    val app = build(config, overrides)
    ExampleScope.checked {
      try body(app)
      finally stop(app)
    }
  }

  /** An app with the release's filters and `config` that a spec's examples share: started at
    * its first use, [[SharedTestDb.beforeExample]] before each example, stopped by [[stop]] (the spec's
    * `afterAll`). For examples that need the same config of their own, so that it starts once
    * per spec instead of once per example.
    */
  final class OwnApp(config: Map[String, Any]) {
    private var app: Option[Application] = None

    def apply[T](body: Application => T): T = {
      val started = synchronized {
        app.getOrElse {
          SharedTestDb.init()
          val built = build(config, Nil)
          app = Some(built)
          built
        }
      }
      SharedTestDb.beforeExample()
      SharedPlayApp.forgetAnswers(started)
      ExampleScope.checked(body(started))
    }

    def stop(): Unit = synchronized {
      app.foreach(ProductionFilters.stop)
      app = None
    }
  }

  /** On the shared database, whose pool stays ScalikeJDBC's default ([[SharedDbApp]]). */
  private def build(config: Map[String, Any], overrides: Seq[GuiceableModule]): Application = {
    // a setting whose effect is the JVM's or every row's only when the spec runs alone (SharedDbApp.jvmWide)
    SharedDbApp.requireAppScoped(config)
    SharedDbApp.builder()
      .configure(settings)
      .configure(config ++ SharedDbApp.dbConfig)
      // the shared app's Langs and MessagesApi, unless the config changes them; Wikimedia refused without a fake
      .overrides(SharedMessages.overrides(settings.keys ++ config.keys, SharedWikimedia.under(overrides)): _*)
      .build()
  }

  /** Stops `app`; the shared database's pool stays the default (a no-op unless `body` replaced it). */
  private def stop(app: Application): Unit =
    try Await.result(app.stop(), Duration(30, "seconds"))
    finally SharedTestDb.reregisterDefault()
}
