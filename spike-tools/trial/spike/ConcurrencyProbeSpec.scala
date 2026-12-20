package spike

import db.scalikejdbc.SpikeTrial
import org.specs2.execute.{Result, Success}
import org.specs2.mutable.Specification
import testkit.DbSpec

import java.util.concurrent.atomic.AtomicInteger

/** The spike's probe (local patch): how many of a spec's examples run at once. */
class ConcurrencyProbe {
  private val inFlight = new AtomicInteger
  private val peak = new AtomicInteger

  def probe(tag: String): Result = {
    val n = inFlight.incrementAndGet()
    peak.accumulateAndGet(n, (a, b) => math.max(a, b))
    Thread.sleep(300)
    inFlight.decrementAndGet()
    val specs = ConcurrencyProbe.specsNow.get
    println(s"SPIKE-PROBE $tag ${Thread.currentThread.getName} peak=${peak.get} specsPeak=${ConcurrencyProbe.specsPeak.get} cpus=${Runtime.getRuntime.availableProcessors} parallel=${SpikeTrial.parallel} " +
      s"cleanup=${SpikeTrial.cleanup} props=${sys.props.get("wlxjury.trial.parallel")}")
    Success()
  }
}

object ConcurrencyProbe {
  val specsNow = new AtomicInteger
  val specsPeak = new AtomicInteger
  def leave(): Unit = { specsNow.decrementAndGet(); () }
  def enter(): Unit = { val n = specsNow.incrementAndGet(); specsPeak.accumulateAndGet(n, (a, b) => math.max(a, b)); () }
}

class ConcurrencyProbeSpec extends DbSpec {
  private val probes = new ConcurrencyProbe
  step(ConcurrencyProbe.enter())
  "the probe" should {
    "a" in probes.probe("db")
    "b" in probes.probe("db")
    "c" in probes.probe("db")
    "d" in probes.probe("db")
    "e" in probes.probe("db")
    "f" in probes.probe("db")
  }
  step(ConcurrencyProbe.leave())
}

class PlainProbeSpec extends Specification {
  private val probes = new ConcurrencyProbe
  step(ConcurrencyProbe.enter())
  "the probe" should {
    "a" in probes.probe("plain")
    "b" in probes.probe("plain")
    "c" in probes.probe("plain")
    "d" in probes.probe("plain")
    "e" in probes.probe("plain")
    "f" in probes.probe("plain")
  }
  step(ConcurrencyProbe.leave())
}
