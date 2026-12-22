package db.scalikejdbc

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

/** An opt-in sampler of the shared pool, for measuring what the specs in flight take of it (testing practices §8.6;
  * the explicit-sessions plan's `parallel-specs`). Off unless `-Dwlxjury.test.pool-peak=true` is on sbt's command line
  * (build.sbt forwards it to the forks): with it, a daemon thread reads the shared pool's active connections and the
  * threads waiting for one every 10 ms (HikariCP's pool bean), and at the JVM's end the fork writes its peaks to
  * `target/test-profile/pool-fork-<n>.txt` and its log.
  */
object PoolPeak {

  val Property = "wlxjury.test.pool-peak"

  def enabled: Boolean = sys.props.get(Property).contains("true")

  // written by the sampler's thread only
  @volatile private var started = false
  @volatile private var peakActive = 0
  @volatile private var peakWaiting = 0
  @volatile private var samples = 0L
  @volatile private var busySamples = 0L
  @volatile private var maxSize = 0

  /** Starts sampling the pool `current` gives (the shared pool last registered), once per JVM. */
  def start(current: () => Option[HikariTestPool]): Unit = if (enabled) synchronized {
    if (!started) {
      started = true
      val sampler = new Thread(
        () =>
          while (true) {
            current().filterNot(_.hikari.isClosed).flatMap(p => Option(p.hikari.getHikariPoolMXBean).map(p -> _))
              .foreach { case (p, bean) =>
                val active = bean.getActiveConnections
                val waiting = bean.getThreadsAwaitingConnection
                samples += 1
                if (active > 0) busySamples += 1
                if (active > peakActive) peakActive = active
                if (waiting > peakWaiting) peakWaiting = waiting
                maxSize = p.hikari.getMaximumPoolSize
              }
            Thread.sleep(10)
          },
        "pool-peak")
      sampler.setDaemon(true)
      sampler.start()
      Runtime.getRuntime.addShutdownHook(new Thread(() => write()))
    }
  }

  def summary: String =
    s"[test-db] the shared pool (at most $maxSize): peak $peakActive active, peak $peakWaiting threads waiting; " +
      f"$samples samples every 10 ms, ${if (samples == 0) 0.0 else 100.0 * busySamples / samples}%.0f %% of them with one active"

  private def write(): Unit = {
    val fork = sys.props.getOrElse("wlxjury.test.fork", "1")
    val dir = Files.createDirectories(Paths.get("target", "test-profile"))
    Files.write(dir.resolve(s"pool-fork-$fork.txt"), (summary + "\n").getBytes(StandardCharsets.UTF_8))
    println(summary)
  }
}
