package services
package images

import org.apache.pekko.actor.ActorSystem
import org.specs2.execute.{Failure, FailureException}
import org.specs2.mutable.Specification
import org.specs2.specification.AfterAll
import testkit.{SerialGroup, Unique}
import ua.org.wikimedia.wlx.jury.{Image, ThumbSizes}

import java.awt.image.BufferedImage
import java.io.{File, IOException}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import java.util.concurrent.{CountDownLatch, RejectedExecutionException, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.jdk.CollectionConverters._

/** The thumbnail cache's downloads behind its one gate ([[DownloadGate]], the own-gallery plan §9.8 item 2): the
  * gallery's misses ([[LocalImageCacheService.fetchAndCacheAll]]), a fill, a "Download images locally" run and a
  * 429's retries, against a local Wikimedia that holds its answers ([[HeldWikimedia]]); and where a miss decodes a
  * cached source. The gate's own rules are [[DownloadGateSpec]]'s.
  */
class DownloadLimitSpec extends Specification with AfterAll with SerialGroup {
  override protected def serialReason: String =
    "runs futures of its own, and its service's code reaches the database (a Commons check, which it never gives)"

  sequential

  private implicit val system: ActorSystem = ActorSystem("DownloadLimitSpec")
  private implicit val ec: ExecutionContext = system.dispatcher

  override def afterAll(): Unit = Await.result(system.terminate(), 10.seconds)

  private def withWikimedia[T](work: Option[FiniteDuration] = None)(body: HeldWikimedia => T): T = {
    val wikimedia = new HeldWikimedia(work)
    try body(wikimedia)
    finally wikimedia.stop()
  }

  /** Files of the example's own, named `prefix` and a number. */
  private def files(prefix: String, n: Int): Seq[Image] = {
    val tag = Unique.tag()
    Unique.pageIds(n).zipWithIndex.map { case (id, i) => HeldWikimedia.file(id, s"${prefix}${i}_$tag") }
  }

  private def name(image: Image): String = image.title.stripPrefix("File:").replace(' ', '_')

  /** Waits for `condition` (the gate's or the server's state), 10 s at most; fails the example if it never holds. */
  private def waitFor(what: String)(condition: => Boolean): Unit = {
    val deadline = 10.seconds.fromNow
    while (!condition && deadline.hasTimeLeft()) Thread.sleep(5)
    if (!condition) throw new FailureException(Failure(s"never reached: $what"))
  }

  "the thumbnail cache's downloads" should {

    "let the newest miss in first, every miss before a fill's downloads" in withWikimedia() { wikimedia =>
      val cache = new LocalImageCacheService(wikimedia.thumbsConfig("fetches" -> 1), system)
      val Seq(f1, f2, f3) = files("Fill", 3)
      val Seq(m1, m2) = files("Miss", 2)
      // the fill's first download holds the one slot, its second (of two at a time) waits
      val run = cache.fillStandard(Seq(f1, f2, f3), "spec")
      waitFor("the fill's first download held, its second waiting")(
        wikimedia.heldPaths.size == 1 && cache.downloadGate.waiting == 1)
      val misses = Seq(m1, m2).zip(Seq(2, 3)).map { case (m, waiting) =>
        val miss = cache.fetchAndCacheAll(m, 250)
        waitFor(s"$waiting downloads waiting")(cache.downloadGate.waiting == waiting)
        miss
      }
      val order = (1 to 5).map { n =>
        waitFor(s"download $n under way")(wikimedia.heldPaths.nonEmpty)
        wikimedia.releaseOldest()
      }
      Await.result(Future.sequence(misses), 10.seconds)
      Await.result(run.done, 10.seconds)
      val asked = order.map(p => Seq(f1, f2, f3, m1, m2).find(i => p.contains(name(i))).get)
      // the fill's first two downloads start in either order; its third once one has ended
      (asked.slice(1, 3) === Seq(m2, m1)) and
        (Set(asked(0), asked(3)) === Set(f1, f2)) and (asked(4) === f3)
    }

    "keep to the limit over a burst of misses, a fill and a \"Download images locally\" run" in
      withWikimedia(work = Some(50.millis)) { wikimedia =>
        // each answer takes 50 ms of work: without the gate, the requests would be under way all at once
        val cache = new LocalImageCacheService(wikimedia.thumbsConfig("fetches" -> 2), system)
        val (misses, filled, downloaded) = (files("Burst", 8), files("Filled", 4), files("Downloaded", 3))
        val run = cache.fillStandard(filled, "spec")
        val download = cache.runDownload(Unique.pageIds(1).head, downloaded, ThumbSizes.Legacy)
        val served = misses.map(cache.fetchAndCacheAll(_, 250))
        Await.result(Future.sequence(served), 20.seconds)
        Await.result(run.done.zip(download), 20.seconds)
        val asked = wikimedia.arrived.size
        (wikimedia.maxAtOnce must beBetween(1, 2)) and (asked === 15) and (cache.downloadGate.admitted === asked.toLong)
      }

    "count a 429's retries against the limit, each attempt let in by the gate" in withWikimedia(Some(1.millis)) {
      wikimedia =>
        // each second of a retry's wait (Retry-After: 1) a millisecond
        val cache = new LocalImageCacheService(wikimedia.thumbsConfig("max-attempts" -> 3), system, None, 1.milli)
        val Seq(busy) = files("Busy_", 1)
        val failed = Await.result(cache.fetchAndCacheAll(busy, 250).failed, 10.seconds)
        (failed.getMessage must startWith("Failed to download")) and (wikimedia.arrived.size === 3) and
          (cache.downloadGate.admitted === 3L)
    }

    "give up a 429's retry that would start past the miss's deadline, asking once" in withWikimedia(Some(1.millis)) {
      wikimedia =>
        // Retry-After: 1, a second a second: the retry would start at the miss's deadline of 1 s
        val cache = new LocalImageCacheService(
          wikimedia.thumbsConfig("max-attempts" -> 3, "miss-wait" -> "1 second"), system, None, 1.second)
        val Seq(busy) = files("Busy_", 1)
        val failed = Await.result(cache.fetchAndCacheAll(busy, 250).failed, 10.seconds)
        (failed.getMessage must startWith("Failed to download")) and (wikimedia.arrived.size === 1)
    }

    "fail a miss that waited too long for the gate, having asked nothing, and serve the miss ahead of it" in
      withWikimedia() { wikimedia =>
        val cache =
          new LocalImageCacheService(wikimedia.thumbsConfig("fetches" -> 1, "miss-wait" -> "1 second"), system)
        val Seq(ahead, behind) = files("Waited", 2)
        val first = cache.fetchAndCacheAll(ahead, 250)
        waitFor("the first miss under way")(wikimedia.heldPaths.size == 1)
        val failed = Await.result(cache.fetchAndCacheAll(behind, 250).failed, 10.seconds)
        val waitingAfter = cache.downloadGate.waiting
        wikimedia.releaseOldest()
        (failed must beAnInstanceOf[DownloadGate.WaitedTooLong]) and (waitingAfter === 0) and
          (wikimedia.asked(name(behind)) must beFalse) and (Await.result(first, 10.seconds) must not(beEmpty[Array[Byte]]))
      }

    "ask nothing for a fill stopped while its download waited for the gate" in withWikimedia() { wikimedia =>
      val cache = new LocalImageCacheService(wikimedia.thumbsConfig("fetches" -> 1), system)
      val Seq(miss) = files("Ahead", 1)
      val Seq(filled) = files("Stopped", 1)
      val served = cache.fetchAndCacheAll(miss, 250)
      waitFor("the miss under way")(wikimedia.heldPaths.size == 1)
      val run = cache.fillStandard(Seq(filled), "spec")
      waitFor("the fill's download waiting")(cache.downloadGate.waiting == 1)
      run.stop()
      wikimedia.releaseOldest()
      Await.result(served, 10.seconds)
      val counts = Await.result(run.done, 10.seconds)
      (wikimedia.asked(name(filled)) must beFalse) and (counts.downloaded === 0) and (counts.failed === 0)
    }
  }

  "a miss on a cached source" should {

    "decode it on the decode pool, the caller going on while it is decoded" in withWikimedia() { wikimedia =>
      val decoding = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val returned = new AtomicBoolean(false)
      val decodedOn = new AtomicReference[Thread]
      val returnedFirst = new AtomicBoolean(false)
      val cache = new LocalImageCacheService(wikimedia.thumbsConfig(), system) {
        override private[services] def readImage(file: File): BufferedImage = {
          decodedOn.set(Thread.currentThread())
          decoding.countDown()
          release.await(10, TimeUnit.SECONDS)
          returnedFirst.set(returned.get) // the caller had its future before the decode ended
          super.readImage(file)
        }
      }
      val Seq(image) = files("Cached", 1)
      val widths = LocalImageCacheService.cachedWidths(image)
      FakeWikimedia.placeCached(cache, image, widths.max)
      val served = cache.fetchAndCacheAll(image, widths.min)
      returned.set(true)
      val started = decoding.await(10, TimeUnit.SECONDS)
      release.countDown()
      val bytes = Await.result(served, 10.seconds)
      (started must beTrue) and (returnedFirst.get must beTrue) and
        (decodedOn.get.getName must startWith(LocalImageCacheService.DecodeThreadPrefix)) and
        (bytes must not(beEmpty[Array[Byte]])) and (wikimedia.arrived.asScala must beEmpty)
    }

    "hold at most the decode pool's size of decoded sources at once, each decoded and scaled in one task" in
      withWikimedia() { wikimedia =>
        val allAsked = new CountDownLatch(1)
        val (held, most) = (new AtomicInteger, new AtomicInteger)
        val cache = new LocalImageCacheService(wikimedia.thumbsConfig("decoders" -> 1), system) {
          override private[services] def readImage(file: File): BufferedImage = {
            allAsked.await(10, TimeUnit.SECONDS) // the first decode holds the one thread until all four are asked
            val image = super.readImage(file)
            most.accumulateAndGet(held.incrementAndGet(), math.max)
            image
          }
          override private[services] def sourceLetGo(): Unit = held.decrementAndGet(): Unit
        }
        val images = files("Held", 4)
        val widths = LocalImageCacheService.cachedWidths(images.head)
        images.foreach(FakeWikimedia.placeCached(cache, _, widths.max))
        val served = images.map(cache.fetchAndCacheAll(_, widths.min))
        allAsked.countDown()
        Await.result(Future.sequence(served), 20.seconds)
        waitFor("every source let go")(held.get == 0) // each task lets its source go after it has answered
        (most.get === 1) and (wikimedia.arrived.asScala must beEmpty)
      }

    "hold at most the decode pool's size of decoded sources at once over the sharers of downloads" in
      withWikimedia() { wikimedia =>
        val (held, most) = (new AtomicInteger, new AtomicInteger)
        val cache = new LocalImageCacheService(wikimedia.thumbsConfig("decoders" -> 1), system) {
          override private[services] def sourceTaken(): Unit = {
            most.accumulateAndGet(held.incrementAndGet(), math.max)
            Thread.sleep(30) // a sharer's scaling takes a while: another one beside it would show
          }
          override private[services] def sourceLetGo(): Unit = held.decrementAndGet(): Unit
        }
        val images = files("Shared", 2)
        val widths = LocalImageCacheService.cachedWidths(images.head).take(3)
        // three widths of each file at once: one download a file, its three requests sharing it
        val served = images.flatMap(image => widths.map(cache.fetchAndCacheAll(image, _)))
        waitFor("both downloads asked for")(wikimedia.arrived.size == 2)
        wikimedia.releaseOldest()
        wikimedia.releaseOldest()
        val answers = Await.result(Future.sequence(served), 20.seconds)
        waitFor("every source let go")(held.get == 0) // each sharer lets its source go after it has answered
        (answers.size === 6) and (answers.forall(_.nonEmpty) must beTrue) and (most.get === 1) and
          (wikimedia.arrived.size === 2)
      }

    "answer a miss before its other sizes are written, and a miss on the file meanwhile wait for them, asking nothing" in
      withWikimedia() { wikimedia =>
        val writes = new CountDownLatch(1)
        val cache = new LocalImageCacheService(wikimedia.thumbsConfig("decoders" -> 1), system) {
          override private[services] def writing(file: File): Unit = { writes.await(10, TimeUnit.SECONDS); () }
        }
        val Seq(image) = files("Writing", 1)
        val Seq(narrow, wide) = LocalImageCacheService.cachedWidths(image).take(2)
        val first = cache.fetchAndCacheAll(image, narrow)
        waitFor("the download asked for")(wikimedia.arrived.size == 1)
        wikimedia.releaseOldest()
        waitFor("the miss answered while its writes are held")(first.isCompleted)
        val second = cache.fetchAndCacheAll(image, wide)
        val waiting = !second.isCompleted
        writes.countDown()
        val (one, two) = (Await.result(first, 10.seconds), Await.result(second, 10.seconds))
        (one must not(beEmpty[Array[Byte]])) and (waiting must beTrue) and (two must not(beEmpty[Array[Byte]])) and
          (wikimedia.arrived.size === 1) and (cache.fileIfCached(image, wide) must beSome)
      }

    "write a size that is the downloaded source itself after the answer, in the task that holds the source" in
      withWikimedia() { wikimedia =>
        val ended = new AtomicBoolean(false)
        val atSourceWrite = new AtomicReference[Option[(Boolean, Boolean)]](None)
        val answer = new AtomicReference[Future[Array[Byte]]]()
        val cache = new LocalImageCacheService(wikimedia.thumbsConfig("decoders" -> 1), system) {
          override private[services] def decodeEnded(): Unit = ended.set(true)
          override private[services] def writing(file: File): Unit =
            if (file.getName.startsWith("500px-"))
              atSourceWrite.set(Some((ended.get, Option(answer.get).exists(_.isCompleted))))
        }
        val Seq(image) = files("Source", 1)
        // a standard width: the miss fills 250, 330 and 500 from Wikimedia's 500 px thumbnail, its 500 the source
        answer.set(cache.fetchAndCacheAll(image, 330))
        waitFor("the download asked for")(wikimedia.arrived.size == 1)
        wikimedia.releaseOldest()
        val bytes = Await.result(answer.get, 10.seconds)
        Await.result(cache.writesSettled(image, Seq(250, 330, 500)), 10.seconds)
        (bytes must not(beEmpty[Array[Byte]])) and (wikimedia.arrived.asScala.head must contain("/500px-")) and
          (atSourceWrite.get must beSome((false, true))) and (cache.fileIfCached(image, 500) must beSome)
      }

    "answer every sharer of a download before the size that is the source is written" in
      withWikimedia() { wikimedia =>
        val sourceWrite = new CountDownLatch(1)
        val cache = new LocalImageCacheService(wikimedia.thumbsConfig("decoders" -> 1), system) {
          override private[services] def writing(file: File): Unit =
            if (file.getName.startsWith("500px-")) { sourceWrite.await(30, TimeUnit.SECONDS); () }
        }
        val Seq(image) = files("Sharers", 1)
        // two standard widths, both filled from Wikimedia's 500 px thumbnail: one download, two sharers
        val (first, second) = (cache.fetchAndCacheAll(image, 330), cache.fetchAndCacheAll(image, 250))
        waitFor("the download asked for")(wikimedia.arrived.size == 1)
        wikimedia.releaseOldest()
        try waitFor("both sharers answered while the source's write is held")(first.isCompleted && second.isCompleted)
        finally sourceWrite.countDown()
        Await.result(cache.writesSettled(image, Seq(250, 330, 500)), 10.seconds)
        (Await.result(first, 10.seconds) must not(beEmpty[Array[Byte]])) and (Await.result(second, 10.seconds) must not(
          beEmpty[Array[Byte]])) and
          (wikimedia.arrived.size === 1) and (cache.fileIfCached(image, 500) must beSome)
      }

    "let go of a write's claim when the write ends in a fatal error, so the next miss on the file still answers" in
      withWikimedia() { wikimedia =>
        val thrown = new AtomicBoolean(false)
        // a long deadline: the next miss's answer comes from the claim let go, not from its wait given up
        val cache = new LocalImageCacheService(wikimedia.thumbsConfig("miss-wait" -> "1 minute"), system) {
          override private[services] def writing(file: File): Unit =
            if (file.getName.startsWith("500px-") && thrown.compareAndSet(false, true))
              throw new OutOfMemoryError("a write's fatal error (spec)")
        }
        val Seq(image) = files("Fatal", 1)
        val first = cache.fetchAndCacheAll(image, 330)
        waitFor("the download asked for")(wikimedia.arrived.size == 1)
        wikimedia.releaseOldest()
        val one = Await.result(first, 10.seconds)
        waitFor("the write failed")(thrown.get)
        val second = cache.fetchAndCacheAll(image, 500)
        waitFor("the next miss at Wikimedia")(wikimedia.arrived.size == 2)
        wikimedia.releaseOldest()
        val two = Await.result(second, 10.seconds)
        Await.result(cache.writesSettled(image, Seq(500)), 10.seconds)
        (one must not(beEmpty[Array[Byte]])) and (two must not(beEmpty[Array[Byte]])) and (cache.fileIfCached(image,
          500) must beSome)
      }

    "let go of the claims a cascade has taken when it throws, so that no miss waits for their writes" in
      withWikimedia() { wikimedia =>
        val cache = new LocalImageCacheService(wikimedia.thumbsConfig(), system)
        val refusing = new ExecutionContext {
          def execute(task: Runnable): Unit = throw new RejectedExecutionException("a pool that refuses (spec)")
          def reportFailure(cause: Throwable): Unit = ()
        }
        val Seq(image) = files("Refusing", 1)
        val source = new BufferedImage(500, 375, BufferedImage.TYPE_INT_RGB)
        val widths = Seq(250, 330, 500)
        // 500 is the source: held back for after the answer; 330 given to the pool, which refuses it
        val thrown = cache.saveResized(image, source, 500, Some(330), None, Some(widths), refusing,
          heldSource = Some(source)) must throwA[RejectedExecutionException]
        thrown and (widths.map(px => cache.registryContains(cache.localFile(image, px))) === Seq(false, false,
          false)) and
          (cache.writesSettled(image, widths).isCompleted must beTrue)
      }

    "wait for a file's writes under way no longer than miss-wait, then download with a deadline of its own" in
      withWikimedia() { wikimedia =>
        val stuck = new CountDownLatch(1)
        val cache = new LocalImageCacheService(wikimedia.thumbsConfig("miss-wait" -> "1 second"), system) {
          override private[services] def writing(file: File): Unit =
            if (file.getName.startsWith("500px-")) { stuck.await(30, TimeUnit.SECONDS); () } // a write that never ends
        }
        val Seq(image) = files("Stuck", 1)
        val first = cache.fetchAndCacheAll(image, 330)
        waitFor("the download asked for")(wikimedia.arrived.size == 1)
        wikimedia.releaseOldest()
        val one = Await.result(first, 10.seconds)
        // its whole 1 s spent on the write, the miss finds no 500 cached and asks Wikimedia: its download's deadline
        // starts then, not with the miss, so the gate lets it in
        val second = cache.fetchAndCacheAll(image, 500)
        val two =
          try {
            waitFor("the next miss at Wikimedia")(wikimedia.arrived.size == 2)
            wikimedia.releaseOldest()
            Await.result(second, 10.seconds)
          } finally stuck.countDown()
        (one must not(beEmpty[Array[Byte]])) and (two must not(beEmpty[Array[Byte]])) and (wikimedia.arrived.size === 2)
      }

    "scale a sharer on the decode pool whatever thread registers it, inline on the pool's own threads" in
      withWikimedia() { wikimedia =>
        val cache = new LocalImageCacheService(wikimedia.thumbsConfig("decoders" -> 1), system)
        val fromCaller = Promise[String]()
        cache.onDecodePoolEc.execute(() => fromCaller.success(Thread.currentThread().getName))
        val `inline` = Promise[Boolean]()
        cache.onDecodePoolEc.execute { () =>
          val ran = new AtomicBoolean(false)
          cache.onDecodePoolEc.execute(() => ran.set(true)) // with one thread, queued would run only after this task
          `inline`.success(ran.get)
        }
        (Await.result(fromCaller.future, 5.seconds) must startWith(LocalImageCacheService.DecodeThreadPrefix)) and
          (Await.result(`inline`.future, 5.seconds) must beTrue)
      }

    "let go of a download that failed at once, so the next miss on its url asks again" in
      withWikimedia() { wikimedia =>
        val asked = new AtomicInteger
        val cache = new LocalImageCacheService(wikimedia.thumbsConfig(), system) {
          override private[services] def downloadWithRetry(url: String, attempt: Int, stopped: () => Boolean,
              priority: DownloadGate.Priority): Future[Option[Array[Byte]]] = {
            asked.incrementAndGet()
            Future.failed(new IOException("refused at once"))
          }
        }
        val Seq(image) = files("Refused", 1)
        val px = LocalImageCacheService.cachedWidths(image).head
        val failures = (1 to 2).map(_ => Await.result(cache.fetchAndCacheAll(image, px).failed, 10.seconds))
        (failures.map(_.getMessage) === Seq("refused at once", "refused at once")) and (asked.get === 2) and
          (cache.inFlightCount === 0)
      }

    "not delay a cold miss: it reaches the gate while the pool decodes, and one behind it gives up at its deadline" in
      withWikimedia() { wikimedia =>
        val decoding = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        val cache = new LocalImageCacheService(
          wikimedia.thumbsConfig("decoders" -> 1, "fetches" -> 1, "miss-wait" -> "1 second"), system) {
          override private[services] def readImage(file: File): BufferedImage = {
            decoding.countDown()
            release.await(10, TimeUnit.SECONDS) // the cached miss holds the pool's one thread
            super.readImage(file)
          }
        }
        val Seq(cached) = files("Decoding", 1)
        val Seq(cold, behind) = files("Cold", 2)
        val widths = LocalImageCacheService.cachedWidths(cached)
        FakeWikimedia.placeCached(cache, cached, widths.max)
        val fromCache = cache.fetchAndCacheAll(cached, widths.min)
        waitFor("the cached miss decoding")(decoding.await(10, TimeUnit.SECONDS))
        val first = cache.fetchAndCacheAll(cold, 250)
        waitFor("the cold miss at Wikimedia while the pool decodes")(wikimedia.asked(name(cold)))
        val failed = Await.result(cache.fetchAndCacheAll(behind, 250).failed, 10.seconds)
        val stillDecoding = release.getCount == 1
        release.countDown()
        wikimedia.releaseOldest()
        (failed must beAnInstanceOf[DownloadGate.WaitedTooLong]) and (stillDecoding must beTrue) and
          (wikimedia.asked(name(behind)) must beFalse) and (Await.result(first, 10.seconds) must not(
            beEmpty[Array[Byte]])) and
          (Await.result(fromCache, 10.seconds) must not(beEmpty[Array[Byte]]))
      }
  }
}
