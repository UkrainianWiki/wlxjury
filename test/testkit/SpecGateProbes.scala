package testkit

import org.specs2.mutable.Specification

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

  /** A spec on a shared base, outside the serial group. */
  class OnBase extends RollbackDbSpec {
    "the probe" >> record("OnBase")
  }

  /** Another spec outside the serial group. */
  class OnBaseToo extends RollbackDbSpec {
    "the probe" >> record("OnBaseToo")
  }
}
