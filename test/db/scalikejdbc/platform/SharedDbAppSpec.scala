package db.scalikejdbc
package platform

import ch.qos.logback.classic.spi.LoggerContextListener
import ch.qos.logback.classic.{Level, Logger, LoggerContext}
import org.slf4j.LoggerFactory
import play.api.inject.bind
import play.api.{Application, Environment}
import scalikejdbc.{ConnectionPool, GlobalSettings}
import security.ProductionFilters
import services.imports.{CommonsSource, FakeCommonsSource}
import testkit.{AppDbSpec, SerialGroup, TestLogging}

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.Await
import scala.concurrent.duration._

/** What an app of a spec's own on [[SharedDbApp]] leaves of the JVM's (the plan's `own-app-spike`, testing practices
  * §2.7): logback's context, which its start doesn't reset, ScalikeJDBC's default pool, the shared one, open, and its
  * statement listeners. Its control: the same builder in Play's own environment resets logback at the start.
  */
class SharedDbAppSpec extends AppDbSpec with SerialGroup {
  override protected def serialReason: String =
    "counts logback's resets, reads the JVM's pool and listeners, builds an app in Play's own environment"

  private def context = LoggerFactory.getILoggerFactory.asInstanceOf[LoggerContext]

  /** The resets of logback's context while `f` runs. */
  private def resets[T](f: => T): (T, Int) = {
    // the first app on the shared database in the JVM applies the tests' configuration of logback (a reset), as does
    // the first after an app in Play's own environment (the control): both before the count
    SharedPlayApp.init()
    TestLogging.restore()
    val count = new AtomicInteger
    val listener = new LoggerContextListener {
      override def isResetResistant: Boolean = true
      override def onStart(context: LoggerContext): Unit = ()
      override def onReset(context: LoggerContext): Unit = { val _ = count.incrementAndGet() }
      override def onStop(context: LoggerContext): Unit = ()
      override def onLevelChange(logger: Logger, level: Level): Unit = ()
    }
    context.addListener(listener)
    try {
      val result = f
      (result, count.get)
    } finally context.removeListener(listener)
  }

  private val fake = bind[CommonsSource].toInstance(new FakeCommonsSource(Nil))

  "an app of its own on the shared database" should {

    "leave logback as it is at its start and stop: testDbAppWith, testDbApp with a config, OwnDbApp, ProductionFilters" in {
      val own = new OwnDbApp(Map("rounds.criteria.enabled" -> "false"))
      val (_, n) = resets {
        testDbAppWith(fake)(_ => ())
        testDbApp(_ => ())(Map("play.http.session.secure" -> "true"))
        try own(_ => ())
        finally own.stop()
        ProductionFilters.withAppWith(Map.empty, fake)(_ => ())
      }
      n === 0
    }

    "leave the shared pool the default, open, and ScalikeJDBC's statement listeners as they were" in {
      SharedPlayApp.init()
      val (pool, listener, tagged, failed) = (ConnectionPool.get(), GlobalSettings.queryCompletionListener,
        GlobalSettings.taggedQueryCompletionListener, GlobalSettings.taggedQueryFailureListener)
      testDbAppWith(fake)(_ => ())
      ProductionFilters.withAppWith(Map.empty, fake)(_ => ())
      (ConnectionPool.get() must beTheSameAs(pool)) and (SharedTestDb.isDefault must beTrue) and
        (GlobalSettings.queryCompletionListener must beTheSameAs(listener)) and
        (GlobalSettings.taggedQueryCompletionListener must beTheSameAs(tagged)) and
        (GlobalSettings.taggedQueryFailureListener must beTheSameAs(failed))
    }

    "be built with a setting whose effect is the JVM's when the spec runs alone" in {
      // the test config's threshold: the app's start sets the JVM's to the same
      testDbApp(_.configuration.get[Long](SqlLogging.SlowMillisKey))(
        Map(SqlLogging.SlowMillisKey -> "1000")) === 1000L
    }
  }

  "the control: the same builder in Play's own environment" should {
    "reset logback at its start, which the count sees" in {
      val (_, n) = resets {
        val app: Application = SharedDbApp.builder().in(Environment.simple()).overrides(fake).build()
        Await.result(app.stop(), 30.seconds)
      }
      n must beGreaterThanOrEqualTo(1)
    }
  }
}
