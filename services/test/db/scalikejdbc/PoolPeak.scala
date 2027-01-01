package db.scalikejdbc

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths, StandardOpenOption}
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}

/** An opt-in sampler of the shared pool, for measuring what the specs in flight take of it (testing practices §8.6;
  * the explicit-sessions plan's `parallel-specs`). Off unless `-Dwlxjury.test.pool-peak=true` is on sbt's command line
  * (build.sbt forwards it to the forks): with it, a daemon thread reads the shared pool's active connections and the
  * threads waiting for one every 10 ms (HikariCP's pool bean), and at the JVM's end the fork adds its peaks to
  * `target/test-profile/pool-fork-<n>.txt` (a line a run) and writes them to its log. It also counts the connections held by kind of thread, as
  * the specs' pools count them ([[HikariTestPool.heldOnThread]]): specs2's threads (the examples'), each of the app's
  * dispatchers (its requests'), and the others, each kind's peak and the peak of their sum, so that a run with an
  * app's examples at once shows who held the pool (the explicit-sessions plan's `parallel-specs`, package 3).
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
  @volatile private var startedAt = 0L

  /** The connections held now and at most, by kind of thread ([[kind]]); and of all kinds. */
  private val heldNow = new ConcurrentHashMap[String, AtomicInteger]()
  private val heldPeak = new ConcurrentHashMap[String, AtomicInteger]()
  private val allNow = new AtomicInteger
  private val allPeak = new AtomicInteger
  // the holders by kind when the sum last reached its peak (written under the lock, with the counts' changes)
  @volatile private var atPeak = ""

  /** A thread's kind: its name without the numbers that tell its pool's threads apart (`specs2-4` and
    * `application-blocking-dispatcher-12` are `specs2` and `application-blocking-dispatcher`).
    */
  private[scalikejdbc] def kind(threadName: String): String = threadName.replaceAll("([-#]\\d+)+$", "")

  // the connections held now (by a number of each borrow): the borrowing thread and where it borrowed (its first
  // frames in the app's or the tests' code); and, at the sum's peak, each one's thread, whether that thread is
  // parked (a connection held across an asynchronous step, closed later) and the borrow's place
  private val holders = new ConcurrentHashMap[Long, (Thread, String)]()
  private val borrows = new AtomicLong
  @volatile private var wherePeak = ""

  /** The first frames of the current thread's stack in the app's or the tests' code. */
  private def site(): String =
    new Throwable().getStackTrace.toSeq.map(f => s"${f.getClassName.takeWhile(_ != '$')}.${f.getMethodName}")
      .filterNot(f =>
        Seq("java.", "jdk.", "scala.", "sun.", "org.apache.pekko.", "com.zaxxer.", "scalikejdbc.",
          "play.", "db.scalikejdbc.PoolPeak", "db.scalikejdbc.HikariTestPool", "db.scalikejdbc.PoolTxRunner",
          "db.scalikejdbc.WriteTx", "org.specs2.").exists(f.startsWith))
      .distinct.take(3).mkString(" < ")

  /** " (parked: <its top frames>)" when `t` is parked, else "". */
  private def parked(t: Thread): String = {
    val frames = t.getStackTrace.toSeq
    if (!frames.headOption.exists(_.getMethodName.startsWith("park"))) ""
    else " (parked: " + frames.slice(1, 9).map(f => s"${f.getClassName}.${f.getMethodName}").mkString(" < ") + ")"
  }

  /** A connection borrowed on `thread`, counted when sampling: the number to give [[returned]] (0 when not sampling). */
  private[scalikejdbc] def borrowed(thread: Thread): Long = if (!enabled) 0L
  else {
    import scala.jdk.CollectionConverters._
    val at = site()
    // the counts and the holders change under the lock that takes a peak's snapshot, so a peak's holders are the
    // ones its sum counted; their stacks are read after, outside it
    val (id, peak) = PoolPeak.synchronized {
      val id = borrows.incrementAndGet()
      holders.put(id, (thread, at))
      val k = kind(thread.getName)
      val now = heldNow.computeIfAbsent(k, _ => new AtomicInteger).incrementAndGet()
      heldPeak.computeIfAbsent(k, _ => new AtomicInteger).accumulateAndGet(now, math.max)
      val all = allNow.incrementAndGet()
      val peak = Option.when(all > allPeak.get) {
        allPeak.set(all)
        atPeak = heldNow.asScala.toSeq.filter(_._2.get > 0).sortBy(-_._2.get).map { case (k, n) => s"$k ${n.get}" }
          .mkString(", ")
        (all, holders.asScala.toSeq)
      }
      (id, peak)
    }
    peak.foreach { case (all, atThePeak) =>
      // a thread's stack is read after the snapshot: one whose connection was closed meanwhile is marked so, its
      // stack being where it went after (a pool's idle thread is parked)
      val where = atThePeak.map { case (hid, (t, at)) =>
        val state = parked(t)
        val gone = if (holders.containsKey(hid)) "" else " (closed meanwhile)"
        s"${kind(t.getName)}${if (gone.isEmpty) state else gone} borrowed at $at"
      }.sorted.mkString("; ")
      PoolPeak.synchronized { if (allPeak.get == all) wherePeak = where }
    }
    id
  }

  /** Where `thread`'s connections held now were borrowed (its first frames in the app's or the tests' code), when
    * sampling; else none.
    */
  def heldAt(thread: Thread): Seq[String] =
    if (!enabled) Nil
    else {
      import scala.jdk.CollectionConverters._
      holders.values.asScala.collect { case (t, at) if t eq thread => at }.toSeq
    }

  // the borrows that waited for a connection at least WaitedMillis, and the longest wait (nanoseconds)
  private val WaitedMillis = 5
  private val waits = new AtomicInteger
  private val longestWait = new AtomicLong

  /** A borrow of the specs' pools took `nanos` (HikariCP's wait for a free connection, or a new one's opening). */
  private[scalikejdbc] def waited(nanos: Long): Unit = if (enabled) {
    if (nanos >= WaitedMillis * 1000000L) { val _ = waits.incrementAndGet() }
    val _ = longestWait.accumulateAndGet(nanos, math.max)
  }

  /** The connection borrowed on `thread` closed: `id` the number [[borrowed]] gave. */
  private[scalikejdbc] def returned(thread: Thread, id: Long): Unit = if (enabled) synchronized {
    holders.remove(id)
    heldNow.computeIfAbsent(kind(thread.getName), _ => new AtomicInteger).decrementAndGet()
    val _ = allNow.decrementAndGet()
  }

  /** Starts sampling the pool `current` gives (the shared pool last registered), once per JVM. */
  def start(current: () => Option[HikariTestPool]): Unit = if (enabled) synchronized {
    if (!started) {
      started = true
      startedAt = System.nanoTime()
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

  def summary: String = {
    import scala.jdk.CollectionConverters._
    val byKind = heldPeak.asScala.toSeq.sortBy(-_._2.get).map { case (k, n) => s"$k ${n.get}" }.mkString(", ")
    f"[test-db] ${(System.nanoTime() - startedAt) / 1e9}%.1f s from the shared pool's start (the container's) to the end; " +
      s"the shared pool (at most $maxSize): peak $peakActive active, peak $peakWaiting threads waiting; " +
      f"$samples samples every 10 ms, ${if (samples == 0) 0.0 else 100.0 * busySamples / samples}%.0f %% of them with one active; " +
      s"held at most ${allPeak.get} at once ($atPeak), by kind of thread at most: $byKind; " +
      f"${waits.get} borrows waited $WaitedMillis ms or more, the longest ${longestWait.get / 1e6}%.0f ms; " +
      s"the holders at the peak: $wherePeak"
  }

  private def write(): Unit = {
    val fork = sys.props.getOrElse("wlxjury.test.fork", "1")
    val dir = Files.createDirectories(Paths.get("target", "test-profile"))
    Files.write(dir.resolve(s"pool-fork-$fork.txt"), (summary + "\n").getBytes(StandardCharsets.UTF_8),
      StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    println(summary)
  }
}
