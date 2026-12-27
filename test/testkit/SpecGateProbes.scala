package testkit

import ch.qos.logback.classic.LoggerContext
import org.slf4j.Logger.ROOT_LOGGER_NAME
import org.slf4j.LoggerFactory
import org.specs2.mutable.Specification
import play.api.inject.guice.GuiceApplicationBuilder
import play.api.{Configuration, Environment, Mode}

import java.nio.file.{Files, Path}
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters._

/** Small specs that [[SpecGateSpec]] runs through specs2's runner in its own JVM, in flight at once on threads of its
  * own and through a gate of its own ([[GatedSpecs2Framework]]): each records when its one example ran. Nested, so sbt
  * never runs them by itself.
  */
object SpecGateProbes {

  /** When a probe's example ran: its spec's name and the nanoTime it started and ended. */
  final case class Ran(spec: String, start: Long, end: Long) {
    def overlaps(other: Ran): Boolean = start < other.end && other.start < end
  }

  private val ran = new ConcurrentLinkedQueue[Ran]

  def forget(): Unit = ran.clear()
  def runs: Seq[Ran] = ran.asScala.toSeq

  /** How long a probe's example takes: long enough that two run at once overlap by far. */
  val ExampleMillis = 300L

  private def record(spec: String): Boolean = {
    val start = System.nanoTime()
    Thread.sleep(ExampleMillis)
    ran.add(Ran(spec, start, System.nanoTime()))
  }

  /** A spec of the serial group. */
  class SerialOne extends Specification with SerialGroup {
    override protected def serialReason: String = "a probe of the gate"
    "the probe" >> record("SerialOne")
  }

  /** Another spec of the serial group. */
  class SerialTwo extends Specification with SerialGroup {
    override protected def serialReason: String = "a probe of the gate"
    "the probe" >> record("SerialTwo")
  }

  /** The appenders of logback's root logger, by name. */
  def rootAppenders: Seq[String] = {
    val root = LoggerFactory.getILoggerFactory.asInstanceOf[LoggerContext].getLogger(ROOT_LOGGER_NAME)
    root.iteratorForAppenders().asScala.map(_.getName).toSeq.sorted
  }

  @volatile var appendersInProd: Seq[String] = Nil

  /** The root folder of the probe's production-mode app, where its file appender writes; the spec removes it. */
  @volatile var prodHome: Option[Path] = None

  /** A spec of the serial group that moves logback to production's config as Play's own builder does at an app's start
    * in `Mode.Prod` (its logging step, `configureLoggerFactory`: `conf/logback.xml`, its FILE appender), and leaves it
    * there; the appenders it saw then.
    */
  class ProdLogging extends Specification with SerialGroup {
    override protected def serialReason: String = "a probe of the gate's logging"
    "the probe" >> {
      // production's file appender writes under the app's root (`application.home`): a folder of the probe's own
      val home = Files.createTempDirectory("prod-logging")
      prodHome = Some(home)
      val _ = new GuiceApplicationBuilder().in(Environment.simple(home.toFile, Mode.Prod))
        .configureLoggerFactory(Configuration.empty)
      appendersInProd = rootAppenders
      record("ProdLogging")
    }
  }

  /** A spec on a shared base, outside the serial group. */
  class OnBase extends RollbackDbSpec {
    "the probe" >> record("OnBase")
  }

  /** Another spec outside the serial group. */
  class OnBaseToo extends RollbackDbSpec {
    "the probe" >> record("OnBaseToo")
  }
}
