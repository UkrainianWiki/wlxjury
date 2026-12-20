package db.scalikejdbc

import com.zaxxer.hikari.metrics.{IMetricsTracker, MetricsTrackerFactory, PoolStats}

import java.io.{File, PrintWriter}
import java.lang.management.ManagementFactory
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{AtomicLong, LongAdder}

/** The parallel spike's trial switches (local patch, never merged): all off by default.
  *
  * - `wlxjury.trial.cleanup`: `example` (today), `spec` (once in each spec's beforeAll) or `fork`
  *   (never after the migrations);
  * - `wlxjury.trial.parallel=true`: `DbSpec` is not `sequential`;
  * - `wlxjury.trial.pool=N`: the shared pool's maximum size (today 8);
  * - `wlxjury.trial.stats=<dir>`: the shared pool sampled every 10 ms and its acquisitions timed, written
  *   to `<dir>/fork-<n>-pool.txt` at the JVM's exit.
  */
object SpikeTrial {
  val cleanup: String = sys.props.getOrElse("wlxjury.trial.cleanup", "example")
  val perExample: Boolean = cleanup == "example"
  val perSpec: Boolean = cleanup == "spec"
  val barrier: Boolean = cleanup == "barrier"
  val parallel: Boolean = sys.props.get("wlxjury.trial.parallel").contains("true")
  val poolSize: Int = sys.props.get("wlxjury.trial.pool").map(_.toInt).getOrElse(8)
  val statsDir: Option[String] = sys.props.get("wlxjury.trial.stats")

  private val acquisitions = new LongAdder
  private val waitNanos = new LongAdder
  private val maxWaitNanos = new AtomicLong
  private val waitsOver1ms = new LongAdder
  private val waitsOver10ms = new LongAdder
  private val waitsOver100ms = new LongAdder
  private val usageMillis = new LongAdder
  private val timeouts = new LongAdder

  private val tracker: IMetricsTracker = new IMetricsTracker {
    override def recordConnectionAcquiredNanos(elapsed: Long): Unit = {
      acquisitions.increment()
      waitNanos.add(elapsed)
      maxWaitNanos.accumulateAndGet(elapsed, (a, b) => math.max(a, b))
      if (elapsed > 1000000L) waitsOver1ms.increment()
      if (elapsed > 10000000L) waitsOver10ms.increment()
      if (elapsed > 100000000L) waitsOver100ms.increment()
    }
    override def recordConnectionUsageMillis(elapsed: Long): Unit = usageMillis.add(elapsed)
    override def recordConnectionTimeout(): Unit = timeouts.increment()
  }

  val trackerFactory: MetricsTrackerFactory = new MetricsTrackerFactory {
    override def create(poolName: String, poolStats: PoolStats): IMetricsTracker = tracker
  }

  @volatile private var samples = 0L
  @volatile private var sumActive = 0L
  @volatile private var sumPending = 0L
  @volatile private var peakActive = 0
  @volatile private var peakPending = 0
  @volatile private var samplesPending = 0L
  @volatile private var samplesBusy = 0L
  @volatile private var sumActiveBusy = 0L
  private val activeHistogram = new Array[Long](65)

  private lazy val started: Boolean = statsDir.exists { dir =>
    val sampler = new Thread(() => {
      while (true) {
        SharedTestDb.currentPool.foreach { p =>
          Option(p.hikari.getHikariPoolMXBean).foreach { mx =>
            val a = mx.getActiveConnections
            val w = mx.getThreadsAwaitingConnection
            samples += 1
            sumActive += a
            sumPending += w
            if (a > peakActive) peakActive = a
            if (w > peakPending) peakPending = w
            if (w > 0) samplesPending += 1
            if (a > 0) { samplesBusy += 1; sumActiveBusy += a }
            activeHistogram(math.min(a, 64)) += 1
          }
        }
        Thread.sleep(10)
      }
    }, "spike-pool-sampler")
    sampler.setDaemon(true)
    sampler.start()
    Runtime.getRuntime.addShutdownHook(new Thread(() => write(dir)))
    true
  }

  def start(): Unit = { val _ = started }

  private val specsStarted = new ConcurrentLinkedQueue[String]

  /** A spec's beforeAll, in the order the fork started them (ms since the JVM's start). */
  def specStarted(name: String): Unit =
    if (statsDir.nonEmpty) specsStarted.add(s"${ManagementFactory.getRuntimeMXBean.getUptime}\t$name")

  private def write(dir: String): Unit = {
    val fork = sys.props.getOrElse("wlxjury.test.fork", "1")
    new File(dir).mkdirs()
    val out = new PrintWriter(new File(dir, s"fork-$fork-pool.txt"), "UTF-8")
    try {
      val n = math.max(samples, 1L)
      val acq = math.max(acquisitions.sum, 1L)
      out.println(s"fork\t$fork")
      out.println(s"uptime_s\t${ManagementFactory.getRuntimeMXBean.getUptime / 1000.0}")
      out.println(s"pool_max\t$poolSize")
      out.println(s"samples\t$samples")
      out.println(s"peak_active\t$peakActive")
      out.println(f"avg_active\t${sumActive.toDouble / n}%.3f")
      out.println(f"avg_active_when_busy\t${sumActiveBusy.toDouble / math.max(samplesBusy, 1L)}%.3f")
      out.println(s"peak_pending\t$peakPending")
      out.println(f"avg_pending\t${sumPending.toDouble / n}%.4f")
      out.println(f"share_with_pending\t${samplesPending.toDouble / n}%.4f")
      out.println(s"acquisitions\t${acquisitions.sum}")
      out.println(f"wait_total_ms\t${waitNanos.sum / 1e6}%.1f")
      out.println(f"wait_avg_us\t${waitNanos.sum / 1e3 / acq}%.1f")
      out.println(f"wait_max_ms\t${maxWaitNanos.get / 1e6}%.1f")
      out.println(s"waits_over_1ms\t${waitsOver1ms.sum}")
      out.println(s"waits_over_10ms\t${waitsOver10ms.sum}")
      out.println(s"waits_over_100ms\t${waitsOver100ms.sum}")
      out.println(s"timeouts\t${timeouts.sum}")
      out.println(s"usage_total_s\t${usageMillis.sum / 1000.0}")
      out.println(s"active_histogram\t${activeHistogram.zipWithIndex.filter(_._1 > 0).map { case (c, i) => s"$i:$c" }.mkString(" ")}")
    } finally out.close()
    val order = new PrintWriter(new File(dir, s"fork-$fork-specs.txt"), "UTF-8")
    try specsStarted.forEach(l => order.println(l))
    finally order.close()
  }
}
