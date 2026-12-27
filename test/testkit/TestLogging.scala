package testkit

import ch.qos.logback.classic.LoggerContext
import org.slf4j.Logger.ROOT_LOGGER_NAME
import org.slf4j.LoggerFactory
import play.api.{Configuration, Environment, LoggerConfigurator}

import scala.jdk.CollectionConverters._

/** The tests' logging: logback on `logback-test.xml` as Play configures it in `Mode.Test` (its JUL bridge, Play's
  * logger mode), applied by [[configure]] and marked in logback's context. A reset of logback (an app's start through
  * Play's builder, `LogCaptureSpec`'s) clears the context's properties, the mark with them, and an app in `Mode.Prod`
  * loads `conf/logback.xml` (its FILE appender, `logs/application.log`): [[restore]] puts the tests' logging back then.
  * The gate calls it after each spec of the serial group, the only specs that build an app on Play's own environment,
  * while that spec still holds the JVM alone ([[GatedFramework]]; testing practices §2.7).
  */
object TestLogging {

  /** The property of logback's context that marks the tests' logging, which a reset clears. */
  val Mark = "wlxjury.test.logging"

  private def context: LoggerContext = LoggerFactory.getILoggerFactory.asInstanceOf[LoggerContext]

  /** The appenders of logback's root logger, by name: the tests' logging has `ASYNCSTDOUT` only, production's
    * `logback.xml` its file appender too.
    */
  def rootAppenders: Seq[String] =
    context.getLogger(ROOT_LOGGER_NAME).iteratorForAppenders().asScala.map(_.getName).toSeq.sorted

  /** Whether logback is on the tests' logging, as [[configure]] left it: it sees a reset (which clears the mark),
    * not a level set or an appender added without one (testing practices §2.7).
    */
  def configured: Boolean = context.getProperty(Mark) != null

  /** Play's configuration of logback in `Mode.Test`, as its builder applies it at an app's start, then the mark. */
  def configure(): Unit = synchronized {
    val simple = Environment.simple()
    LoggerConfigurator(simple.classLoader).foreach(_.configure(simple, Configuration.empty, Map.empty))
    context.putProperty(Mark, "on")
  }

  /** [[configure]], unless logback is on the tests' logging already. */
  def restore(): Unit = synchronized {
    if (!configured) configure()
  }
}
