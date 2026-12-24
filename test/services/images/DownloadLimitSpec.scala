package services
package images

import org.apache.pekko.actor.ActorSystem
import org.intracer.wmua.{Image, ThumbSizes}
import org.specs2.mutable.Specification
import org.specs2.specification.AfterAll
import testkit.{SerialGroup, Unique}

import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}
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

  /** Waits for `condition` (the gate's or the server's state), 10 s at most. */
  private def waitFor(condition: => Boolean): Boolean = {
    val deadline = 10.seconds.fromNow
    while (!condition && deadline.hasTimeLeft()) Thread.sleep(5)
    condition
  }

  "the thumbnail cache's downloads" should {

    "let the newest miss in first, every miss before a fill's downloads" in withWikimedia() { wikimedia =>
      val cache = new LocalImageCacheService(wikimedia.thumbsConfig("fetches" -> 1), system)
      val Seq(f1, f2, f3) = files("Fill", 3)
      val Seq(m1, m2) = files("Miss", 2)
      // the fill's first download holds the one slot, its second (of two at a time) waits
      val run = cache.fillStandard(Seq(f1, f2, f3), "spec")
      val fillWaits = waitFor(wikimedia.heldPaths.size == 1 && cache.downloadGate.waiting == 1)
      val misses = Seq(m1, m2).map { m =>
        val miss = cache.fetchAndCacheAll(m, 250)
        waitFor(cache.downloadGate.waiting == (if (m == m1) 2 else 3))
        miss
      }
      val order = (1 to 5).map { _ =>
        waitFor(wikimedia.heldPaths.nonEmpty)
        wikimedia.releaseOldest()
      }
      Await.result(Future.sequence(misses), 10.seconds)
      Await.result(run.done, 10.seconds)
      val asked = order.map(p => Seq(f1, f2, f3, m1, m2).find(i => p.contains(name(i))).get)
      // the fill's first two downloads start in either order; its third once one has ended
      (fillWaits must beTrue) and (asked.slice(1, 3) === Seq(m2, m1)) and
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
        val cache = new LocalImageCacheService(wikimedia.thumbsConfig("max-attempts" -> 3), system)
        val Seq(busy) = files("Busy_", 1)
        val failed = Await.result(cache.fetchAndCacheAll(busy, 250).failed, 10.seconds)
        (failed.getMessage must startWith("Failed to download")) and (wikimedia.arrived.size === 3) and
          (cache.downloadGate.admitted === 3L)
    }

    "fail a miss that waited too long for the gate, having asked nothing, and serve the miss ahead of it" in
      withWikimedia() { wikimedia =>
        val cache =
          new LocalImageCacheService(wikimedia.thumbsConfig("fetches" -> 1, "miss-wait" -> "300 ms"), system)
        val Seq(ahead, behind) = files("Waited", 2)
        val first = cache.fetchAndCacheAll(ahead, 250)
        waitFor(wikimedia.heldPaths.size == 1)
        val failed = Await.result(cache.fetchAndCacheAll(behind, 250).failed, 10.seconds)
        val waitingAfter = cache.downloadGate.waiting
        wikimedia.releaseOldest()
        (failed must beAnInstanceOf[DownloadGate.WaitedTooLong]) and (waitingAfter === 0) and
          (wikimedia.asked(name(behind)) must beFalse) and (Await.result(first, 10.seconds) must not(beEmpty))
      }

    "ask nothing for a fill stopped while its download waited for the gate" in withWikimedia() { wikimedia =>
      val cache = new LocalImageCacheService(wikimedia.thumbsConfig("fetches" -> 1), system)
      val Seq(miss) = files("Ahead", 1)
      val Seq(filled) = files("Stopped", 1)
      val served = cache.fetchAndCacheAll(miss, 250)
      waitFor(wikimedia.heldPaths.size == 1)
      val run = cache.fillStandard(Seq(filled), "spec")
      val queued = waitFor(cache.downloadGate.waiting == 1)
      run.stop()
      wikimedia.releaseOldest()
      Await.result(served, 10.seconds)
      val counts = Await.result(run.done, 10.seconds)
      (queued must beTrue) and (wikimedia.asked(
        name(filled)) must beFalse) and (counts.downloaded === 0) and (counts.failed === 0)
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
        (bytes must not(beEmpty)) and (wikimedia.arrived.asScala must beEmpty)
    }
  }
}
