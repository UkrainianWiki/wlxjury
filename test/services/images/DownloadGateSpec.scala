package services
package images

import com.google.inject.spi.{Elements, Message}
import modules.AppModule
import org.specs2.mutable.Specification
import play.api.{Configuration, Environment}
import testkit.ExamplesAtOnce

import java.util.concurrent.ConcurrentLinkedQueue
import scala.collection.mutable
import scala.concurrent.duration._
import scala.concurrent.{Future, Promise}
import scala.jdk.CollectionConverters._

/** The download gate's rules ([[DownloadGate]]), on a clock and a scheduler of the example's own: time passes only
  * when the example moves it, and every future runs on the caller's thread.
  */
class DownloadGateSpec extends Specification with ExamplesAtOnce {
  override protected def parallelReason: String =
    "each example builds its own clock, scheduler and gate, and runs every future on its own thread"

  /** A clock and a scheduler that move only when [[advance]]d. */
  private final class Time {
    private var now = 0L
    private val tasks = mutable.ArrayBuffer.empty[(Long, () => Unit)]
    def nanoTime(): Long = now
    def schedule(delay: FiniteDuration, run: () => Unit): Unit = tasks += ((now + delay.toNanos, run))
    def advance(by: FiniteDuration): Unit = {
      val until = now + by.toNanos
      var due = tasks.filter(_._1 <= until).sortBy(_._1).headOption
      while (due.isDefined) {
        val task @ (at, run) = due.get
        tasks -= task
        now = math.max(now, at)
        run()
        due = tasks.filter(_._1 <= until).sortBy(_._1).headOption
      }
      now = until
    }

    /** The clock moved on, its due tasks not run: a timer late. */
    def jump(by: FiniteDuration): Unit = now += by.toNanos
  }

  private def gate(time: Time, slots: Int = 1, perSecond: Int = 1000, missQueue: Int = 100,
      missWait: FiniteDuration = 20.seconds, backgroundQueue: Int = 100): DownloadGate =
    new DownloadGate(slots, perSecond, missQueue, missWait, backgroundQueue, () => time.nanoTime(), time.schedule)

  /** Downloads started through a gate, each held until the example ends it. */
  private final class Downloads(g: DownloadGate) {
    val started = mutable.ArrayBuffer.empty[String]
    private val held = mutable.Map.empty[String, Promise[String]]
    def start(name: String, priority: DownloadGate.Priority): Future[String] =
      g(priority) {
        started += name
        val promise = Promise[String]()
        held(name) = promise
        promise.future
      }
    def end(name: String): Unit = held.remove(name).foreach(_.success(name))

    /** A new miss's priority, its deadline from now. */
    def miss: DownloadGate.Priority = g.miss()
  }

  "the download gate" should {

    "end a wait before the gate at the miss's deadline, or when it ends; at once past the deadline" in {
      val time = new Time
      val g = gate(time, missWait = 10.seconds)
      val miss = g.miss()
      val (never, ending) = (Promise[Unit](), Promise[Unit]())
      val bounded = g.untilDeadline(miss, never.future)
      val ended = g.untilDeadline(miss, ending.future)
      time.advance(4.seconds)
      val early = (bounded.isCompleted, ended.isCompleted)
      ending.success(())
      val afterEnd = ended.isCompleted
      time.advance(6.seconds)
      (early === ((false, false))) and (afterEnd must beTrue) and (bounded.isCompleted must beTrue) and
        (g.untilDeadline(miss, Promise[Unit]().future).isCompleted must beTrue)
    }

    "let at most its slots' downloads run at once, the next once one has ended" in {
      val time = new Time
      val downloads = new Downloads(gate(time, slots = 3))
      Seq("m1", "m2", "m3", "m4").foreach(downloads.start(_, downloads.miss))
      time.advance(1.second)
      val atFirst = downloads.started.toList
      downloads.end("m4")
      time.advance(1.second)
      // m1 at once, then the newest waiting first
      (atFirst === List("m1", "m4", "m3")) and (downloads.started.toList === List("m1", "m4", "m3", "m2"))
    }

    "start a download at most every 1 / perSecond s, misses and background downloads together" in {
      val time = new Time
      val g = gate(time, slots = 10, perSecond = 4)
      val startedAt = mutable.ArrayBuffer.empty[Long]
      def start(priority: DownloadGate.Priority) = g(priority) { startedAt += time.nanoTime(); Future.unit }
      Seq(DownloadGate.Background, g.miss(), DownloadGate.Background, g.miss(), g.miss()).foreach(start)
      time.advance(10.seconds)
      startedAt.toList.map(_.nanos.toMillis) === List(0L, 250L, 500L, 750L, 1000L)
    }

    "let the newest waiting miss in first, every miss before the background downloads, those in their order" in {
      val time = new Time
      val downloads = new Downloads(gate(time))
      downloads.start("running", DownloadGate.Background)
      downloads.start("b1", DownloadGate.Background)
      downloads.start("m1", downloads.miss)
      downloads.start("b2", DownloadGate.Background)
      downloads.start("m2", downloads.miss)
      for (name <- Seq("running", "m2", "m1", "b1")) { downloads.end(name); time.advance(1.second) }
      downloads.started.toList === List("running", "m2", "m1", "b1", "b2")
    }

    "keep a slot for the misses: the background downloads hold all but one" in {
      val time = new Time
      val downloads = new Downloads(gate(time, slots = 3))
      Seq("b1", "b2", "b3").foreach(downloads.start(_, DownloadGate.Background))
      time.advance(1.second)
      val background = downloads.started.toList
      downloads.start("m1", downloads.miss)
      time.advance(1.second)
      (background === List("b1", "b2")) and (downloads.started.toList === List("b1", "b2", "m1"))
    }

    "fail a miss that waited past its limit, out of the queue, and give the slot to the next" in {
      val time = new Time
      val g = gate(time, missWait = 1.second)
      val downloads = new Downloads(g)
      downloads.start("running", downloads.miss)
      val first = downloads.start("m1", downloads.miss)
      time.advance(600.millis)
      val second = downloads.start("m2", downloads.miss)
      time.advance(600.millis) // m1 has waited 1.2 s, m2 0.6 s
      val failedFirst = first.value.flatMap(_.failed.toOption)
      val waitingThen = g.waiting
      downloads.end("running")
      time.advance(1.millis)
      (failedFirst must beSome(beAnInstanceOf[DownloadGate.WaitedTooLong])) and (waitingThen === 1) and
        (second.isCompleted must beFalse) and (downloads.started.toList === List("running", "m2"))
    }

    "let in no miss past its deadline whose timer is late, the slot going to the next" in {
      val time = new Time
      val g = gate(time, missWait = 1.second)
      val downloads = new Downloads(g)
      downloads.start("running", downloads.miss)
      val late = downloads.start("late", downloads.miss)
      time.jump(1200.millis) // past its deadline, its timer not run
      downloads.start("behind", DownloadGate.Background)
      downloads.end("running")
      (late.value.flatMap(_.failed.toOption) must beSome(beAnInstanceOf[DownloadGate.WaitedTooLong])) and
        (downloads.started.toList === List("running", "behind"))
    }

    "refuse a miss already past its deadline (a late retry's) without dropping a waiting miss from a full queue" in {
      val time = new Time
      val g = gate(time, missQueue = 1, missWait = 1.second)
      val downloads = new Downloads(g)
      downloads.start("running", downloads.miss)
      val retryDeadline = g.miss()
      time.advance(500.millis)
      val waiting = downloads.start("waiting", downloads.miss)
      time.advance(600.millis) // the retry's deadline has passed, the waiting miss's not
      val late = downloads.start("late", retryDeadline)
      downloads.end("running")
      (late.value.flatMap(_.failed.toOption) must beSome(beAnInstanceOf[DownloadGate.WaitedTooLong])) and
        (waiting.isCompleted must beFalse) and (downloads.started.toList === List("running", "waiting"))
    }

    "start a download on the thread that lets it in, at the moment the rate allows" in {
      val time = new Time
      val g = gate(time, slots = 2, perSecond = 1)
      val caller = Thread.currentThread()
      val ran = new ConcurrentLinkedQueue[(String, Boolean, Long)]()
      def start(name: String) = g(g.miss()) {
        ran.add((name, Thread.currentThread() eq caller, time.nanoTime()))
        Promise[Unit]().future
      }
      start("first")
      start("second") // let in by the timer, one second on
      time.advance(1.second)
      ran.toArray.toList === List(("first", true, 0L), ("second", true, 1.second.toNanos))
    }

    "give a miss one deadline for all its waits: none past it, a retry that would start past it refused" in {
      val time = new Time
      val g = gate(time, missWait = 1.second)
      val downloads = new Downloads(g)
      downloads.start("running", downloads.miss)
      val miss = g.miss()
      time.advance(800.millis)
      val (longRetry, shortRetry, background) =
        (g.pastDeadline(miss, 300.millis), g.pastDeadline(miss, 100.millis),
          g.pastDeadline(DownloadGate.Background, 1.hour))
      time.advance(300.millis) // past its deadline: a wait for the gate now fails at once
      val late = downloads.start("late", miss)
      (longRetry must beTrue) and (shortRetry must beFalse) and (background must beFalse) and
        (late.value.flatMap(_.failed.toOption) must beSome(beAnInstanceOf[DownloadGate.WaitedTooLong])) and
        (g.waiting === 0)
    }

    "drop the oldest waiting miss from a full queue, and refuse a background download beyond its queue" in {
      val time = new Time
      val downloads = new Downloads(gate(time, missQueue = 2, backgroundQueue = 1))
      downloads.start("running", downloads.miss)
      val misses = Seq("m1", "m2", "m3").map(downloads.start(_, downloads.miss))
      val background = Seq("b1", "b2").map(downloads.start(_, DownloadGate.Background))
      def failure(f: Future[String]) = f.value.flatMap(_.failed.toOption)
      (failure(misses(0)) must beSome(beAnInstanceOf[DownloadGate.WaitedTooLong])) and
        (misses.drop(1).map(_.isCompleted) === Seq(false, false)) and (background(0).isCompleted must beFalse) and
        (failure(background(1)) must beSome(beAnInstanceOf[DownloadGate.QueueFull]))
    }

    "give the slot back when a download fails or throws" in {
      val time = new Time
      val g = gate(time)
      val failed = g(g.miss())(Future.failed[String](new RuntimeException("refused")))
      time.advance(1.second)
      val thrown = g(g.miss())(throw new RuntimeException("thrown"))
      time.advance(1.second)
      val next = g(g.miss())(Future.successful("next"))
      time.advance(1.second)
      (failed.value.exists(_.isFailure) must beTrue) and (thrown.value.exists(_.isFailure) must beTrue) and
        (next.value.flatMap(_.toOption) must beSome("next")) and (g.runningNow === 0)
    }
  }

  "the gate's settings" should {
    import LocalImageCacheService.Limits

    // Pekko's bound on a body read in full as production sets it (conf/application.conf), unless one is given
    def limits(settings: (String, Any)*) = Limits.from(Configuration(settings.map {
      case (k, v) if k.startsWith("pekko.") => k -> v
      case (k, v)                           => s"wlxjury.thumbs.$k" -> v
    }: _*)
      .withFallback(Configuration(Limits.MaxToStrictBytesKey -> "50m")))

    "default to 3 fetches, a 20 s miss wait, 100 misses waiting, 4 decoders, 10 a second and 3 attempts" in {
      limits() === Limits(fetches = 3, missWait = 20.seconds, missQueue = 100, decoders = 4, ratePerSecond = 10,
        maxAttempts = 3)
    }

    "refuse a miss wait without its unit (milliseconds) or out of its range, and counts out of theirs" in {
      (limits("miss-wait" -> 20) must throwAn[IllegalArgumentException](message = "miss-wait")) and
        (limits("miss-wait" -> "10 minutes") must throwAn[IllegalArgumentException](message = "miss-wait")) and
        (limits("miss-wait" -> "20 seconds").missWait === 20.seconds) and
        (limits("fetches" -> 0) must throwAn[IllegalArgumentException](message = "fetches")) and
        (limits("fetches" -> 17) must throwAn[IllegalArgumentException](message = "fetches")) and
        (limits("miss-queue" -> 0) must throwAn[IllegalArgumentException](message = "miss-queue")) and
        (limits("decoders" -> 0) must throwAn[IllegalArgumentException](message = "decoders")) and
        (limits("rate-per-second" -> 0) must throwAn[IllegalArgumentException](message = "rate-per-second")) and
        (limits("rate-per-second" -> 101) must throwAn[IllegalArgumentException](message = "rate-per-second")) and
        (limits("max-attempts" -> 0) must throwAn[IllegalArgumentException](message = "max-attempts")) and
        (limits("max-attempts" -> 11) must throwAn[IllegalArgumentException](message = "max-attempts"))
    }

    "cache the file itself as it came up to 1 MiB by default, a size from 64 KiB to 16 MiB given with its unit" in {
      (limits().ownFileMaxBytes === 1024L * 1024) and
        (limits("own-file-max-bytes" -> "2 MiB").ownFileMaxBytes === 2L * 1024 * 1024) and
        (limits("own-file-max-bytes" -> "64 KiB").ownFileMaxBytes === 64L * 1024) and
        (limits("own-file-max-bytes" -> "16 MiB").ownFileMaxBytes === 16L * 1024 * 1024) and
        (limits("own-file-max-bytes" -> "63 KiB") must throwAn[IllegalArgumentException](
          message = "own-file-max-bytes")) and
        (limits("own-file-max-bytes" -> "17 MiB") must throwAn[IllegalArgumentException](message = "own-file-max-bytes"))
    }

    "read a download's body up to 16 MiB by default, a size from 1 MiB to 50 MiB, no smaller than own-file-max-bytes" in {
      (limits().downloadMaxBytes === 16L * 1024 * 1024) and
        (limits("download-max-bytes" -> "1 MiB").downloadMaxBytes === 1024L * 1024) and
        (limits("download-max-bytes" -> "50 MiB").downloadMaxBytes === 50L * 1024 * 1024) and
        (limits("download-max-bytes" -> "1023 KiB") must throwAn[IllegalArgumentException](
          message = "download-max-bytes")) and
        (limits("download-max-bytes" -> "51 MiB") must throwAn[IllegalArgumentException](
          message = "download-max-bytes")) and
        (limits("download-max-bytes" -> "1 MiB", "own-file-max-bytes" -> "2 MiB") must throwAn[IllegalArgumentException](
          message = "no smaller than own-file-max-bytes"))
    }

    "refuse a download-max-bytes larger than Pekko's max-to-strict-bytes, the actor system's where given, else Pekko's 8 MiB" in {
      val key = Limits.MaxToStrictBytesKey
      (limits(key -> "8m") must throwAn[IllegalArgumentException](message = "no larger than " + key)) and
        (limits(key -> "8m", "download-max-bytes" -> "8 MiB").downloadMaxBytes === 8L * 1024 * 1024) and
        (Limits.from(Configuration(), maxToStrictBytes = Some(16L * 1024 * 1024)).downloadMaxBytes ===
          16L * 1024 * 1024) and
        (Limits.from(Configuration(key -> "50m"), maxToStrictBytes = Some(8L * 1024 * 1024)) must
          throwAn[IllegalArgumentException](message = "no larger than " + key)) and
        (Limits.from(Configuration()) must throwAn[IllegalArgumentException](message = "no larger than " + key))
    }

    "work on 1 image at a time in a fill by default, from 1 to 16" in {
      (limits().parallelism === 1) and (limits("parallelism" -> 16).parallelism === 16) and
        (limits("parallelism" -> 0) must throwAn[IllegalArgumentException](message = "parallelism")) and
        (limits("parallelism" -> 17) must throwAn[IllegalArgumentException](message = "parallelism"))
    }

    "be checked at the app's start, in AppModule" in {
      // AppModule's bindings as Guice records them, without an injector: an error is a message
      def errors(missWait: String) = {
        val env = Environment.simple()
        Elements.getElements(new AppModule(env, Configuration.load(env, Map("wlxjury.thumbs.miss-wait" -> missWait))))
          .asScala.toSeq.collect { case m: Message => m.getMessage }
      }
      (errors("20 seconds") must beEmpty) and
        (errors("20") must contain(contain("wlxjury.thumbs.miss-wait must be from 1 second")).atLeastOnce)
    }
  }
}
