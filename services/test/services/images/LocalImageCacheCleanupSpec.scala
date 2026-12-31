package services
package images

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.ActorSystem
import org.specs2.mutable.Specification
import org.specs2.specification.AfterAll
import play.api.Configuration
import testkit.ExamplesAtOnce
import ua.org.wikimedia.wlx.jury.Image

import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.{Files, Path}
import java.util.Comparator
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext}
import scala.util.Try

/** The image cache's cleanup of sizes no longer cached, v2 (the own-gallery plan §3.5, C2): it deletes only widths in
  * neither size scheme and a panorama's wider than 3840, never a directory's widest file within the cap, never the
  * files of a file deleted on Commons, and fails closed when it can't read those. The files deleted on Commons are
  * given by each example (its service's read overridden), not read from a database.
  */
class LocalImageCacheCleanupSpec extends Specification with ExamplesAtOnce with AfterAll {
  override protected def parallelReason: String =
    "each example has a cache directory and a service of its own, the deleted files given, no database"

  private implicit val system: ActorSystem = ActorSystem("LocalImageCacheCleanupSpec")
  private implicit val ec: ExecutionContext = system.dispatcher

  /** The examples' cache directories, deleted with their files once all have run. */
  private val dirs = new ConcurrentLinkedQueue[File]

  override def afterAll(): Unit = {
    dirs.forEach(dir => deleteTree(dir.toPath))
    val _ = Await.result(system.terminate(), 10.seconds)
  }

  private def deleteTree(root: Path): Unit = if (Files.exists(root)) {
    val stream = Files.walk(root)
    try stream.sorted(Comparator.reverseOrder[Path]()).forEach(p => Files.deleteIfExists(p): Unit)
    finally stream.close()
  }

  private def image(name: String, w: Int = 4000, h: Int = 3000): Image =
    Image(1L, s"File:$name", Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$name"), None, w, h)

  /** A cache directory whose files the example writes ([[Cache.write]]), then cleans up ([[Cache.clean]]). */
  private final class Cache(existing: Option[File] = None) {
    val dir: File = existing.getOrElse(Files.createTempDirectory("cleanup").toFile)
    dirs.add(dir)

    /** The files deleted on Commons the service reads; the reads made; a failure of the read, if set. */
    @volatile var deleted: Seq[Image] = Nil
    val reads = new AtomicInteger
    @volatile var failing = false

    private val config = Configuration(ConfigFactory.parseString(
      s"""wlxjury.thumbs.local-path = "${dir.getAbsolutePath.replace("\\", "/")}"
         |wlxjury.thumbs.wiki-base-url = "http://127.0.0.1:1"
         |""".stripMargin))
    private val cache = this
    val svc: LocalImageCacheService = new LocalImageCacheService(config, system) {
      override private[services] def deletedFiles(): Seq[Image] = {
        cache.reads.incrementAndGet()
        if (cache.failing) throw new IllegalStateException("no database") else cache.deleted
      }
    }
    // the service's own start, on the empty directory: it deletes nothing and writes the marker; the example's
    // [[clean]] runs the cleanup once the files are written. On an `existing` directory, it cleans it up
    Await.result(svc.unusedSizesCleanedUp, 30.seconds)

    def marker: File = new File(dir, svc.SizesMarker)
    def markerText: Option[String] = Try(new String(Files.readAllBytes(marker.toPath), "UTF-8")).toOption

    /** A JPEG `px` wide in the proportions of `img`, as its cached thumbnail at that width. */
    def write(img: Image, px: Int): File = {
      val f = svc.localFile(img, px)
      f.getParentFile.mkdirs()
      ImageIO.write(new BufferedImage(px, math.max(1, img.height * px / img.width), BufferedImage.TYPE_INT_RGB), "JPEG",
        f)
      f
    }

    /** The cleanup as a start with `before` in the marker runs it: done, or failed. */
    def clean(before: String = "v1"): Try[Unit] = {
      Files.write(marker.toPath, before.getBytes("UTF-8"))
      Await.result(svc.initRegistry(), 10.seconds)
      Try(Await.result(svc.cleanUpUnusedSizes(), 30.seconds))
    }
  }

  private def left(files: File*): Seq[Boolean] = files.map(_.exists())

  "the cleanup of sizes in neither scheme" should {

    "keep a directory of standard files only, not taking it for an image as narrow as its widest" in {
      val c = new Cache
      val photo = image("Standard_only.jpg")
      val files = Seq(250, 330, 500).map(c.write(photo, _))
      (c.clean() must beSuccessfulTry) and (left(files: _*) must contain(beTrue).forall)
    }

    "keep a directory of both schemes' files, the legacy ones by the image's proportions" in {
      val c = new Cache
      val photo = image("Both.jpg")
      // legacy 150, 225, 300, 333, 450, 500, 600, 666; standard 250, 330, 500, 960
      val files = Seq(150, 225, 250, 300, 330, 333, 450, 500, 600, 666, 960).map(c.write(photo, _))
      val tall = image("Both_tall.jpg", 1000, 4000)
      // legacy 30, 45, 60, 62, 93, 125; standard 250, 330
      val tallFiles = Seq(30, 45, 60, 62, 93, 125, 250, 330).map(c.write(tall, _))
      (c.clean() must beSuccessfulTry) and (left(files ++ tallFiles: _*) must contain(beTrue).forall)
    }

    "delete a width in neither scheme, the large view's too, unless it is the directory's widest file" in {
      val c = new Cache
      val photo = image("Odd.jpg")
      val (odd, large, legacy) = (c.write(photo, 400), c.write(photo, 1466), c.write(photo, 666))
      val widest = image("Odd_widest.jpg")
      val (kept, other) = (c.write(widest, 400), c.write(widest, 333))
      val tall = image("Odd_tall.jpg", 1000, 4000)
      // 160 tall: not a box; 275, 1100 tall: the large view's, the directory's widest
      val (tallOdd, tallWidest) = (c.write(tall, 40), c.write(tall, 275))
      (c.clean() must beSuccessfulTry) and
        (left(odd, large, legacy, kept, other, tallOdd, tallWidest) === Seq(false, true, true, true, true, false,
          true)) and
        // the registry follows: the deleted files no longer in it, the kept ones still
        (Seq(odd, tallOdd, legacy, large).map(c.svc.registryContains) === Seq(false, false, true, true))
    }

    "keep the standard 960 and 1280 by name, which no legacy width of a 3:1 or a 2:1 file is near" in {
      val c = new Cache
      // legacy 150, 225, 300, 450, 600, 750, 1125, 1500
      val panorama = image("Panorama_3_1.jpg", 6000, 2000)
      val panoramaKept = Seq(150, 225, 300, 450, 600, 750, 960, 1125, 1280, 1500).map(c.write(panorama, _))
      val panoramaOdd = c.write(panorama, 1000)
      // legacy 150, 225, 300, 450, 500, 600, 750, 1000
      val wide = image("Wide_2_1.jpg", 4000, 2000)
      val wideKept = Seq(500, 960, 1000).map(c.write(wide, _))
      val wideOdd = c.write(wide, 400)
      (c.clean() must beSuccessfulTry) and (left(panoramaKept ++ wideKept: _*) must contain(beTrue).forall) and
        (left(panoramaOdd, wideOdd) === Seq(false, false))
    }

    "keep a directory whose widest file can't be read, its odd width too" in {
      val c = new Cache
      val photo = image("Unreadable_widest.jpg")
      val odd = c.write(photo, 400)
      val unreadable = c.svc.localFile(photo, 2000)
      Files.write(unreadable.toPath, "not an image".getBytes("UTF-8"))
      // another directory with an odd width: the cleanup runs
      val other = c.write(image("Readable.jpg"), 400)
      c.write(image("Readable.jpg"), 666)
      (c.clean() must beSuccessfulTry) and (left(odd, unreadable, other) === Seq(true, true, false))
    }

    "keep a panorama's directory whose file kept within 3840 can't be read, its odd width and wider file too" in {
      val c = new Cache
      val panorama = image("Unreadable_kept.jpg", 10000, 1000)
      val (wider, odd) = (c.write(panorama, 5000), c.write(panorama, 1000))
      val unreadable = c.svc.localFile(panorama, 3750)
      Files.write(unreadable.toPath, "not an image".getBytes("UTF-8"))
      val other = c.write(image("Readable_panorama.jpg", 10000, 1000), 1000)
      c.write(image("Readable_panorama.jpg", 10000, 1000), 3750)
      (c.clean() must beSuccessfulTry) and (left(wider, odd, unreadable, other) === Seq(true, true, true, false))
    }

    "keep a directory's single file of any width: perhaps a file deleted on Commons, not yet marked" in {
      val c = new Cache
      val only = c.write(image("Single.jpg"), 1466)
      (c.clean() must beSuccessfulTry) and (left(only) === Seq(true))
    }

    "leave a marked deleted file's directory untouched, its odd widths too, and clean the others" in {
      val c = new Cache
      val gone = image("Deleted_on_commons.jpg")
      val other = image("Kept_on_commons.jpg")
      c.deleted = Seq(gone)
      val goneFiles = Seq(c.write(gone, 400), c.write(gone, 3850), c.write(gone, 666))
      val otherOdd = c.write(other, 400)
      c.write(other, 666)
      (c.clean() must beSuccessfulTry) and (left(goneFiles :+ otherOdd: _*) === Seq(true, true, true, false)) and
        (c.reads.get === 1)
    }

    "delete nothing and write no marker if the files deleted on Commons can't be read, and run again at the next start" in {
      val c = new Cache
      val odd = c.write(image("Unread.jpg"), 400)
      c.write(image("Unread.jpg"), 666)
      c.failing = true
      val failed = c.clean()
      val after = (left(odd), c.markerText)
      c.failing = false
      (failed must beFailedTry) and (after === ((Seq(true), Some("v1")))) and
        (c.clean() must beSuccessfulTry) and (left(odd) === Seq(false)) and (c.markerText === Some(c.svc.cachedSizes))
    }

    "not read the files deleted on Commons when there is nothing to delete, and write the marker" in {
      val c = new Cache
      c.write(image("Nothing_to_delete.jpg"), 333)
      c.failing = true
      (c.clean() must beSuccessfulTry) and (c.reads.get === 0) and (c.markerText === Some(c.svc.cachedSizes))
    }

    "run once for the v2 marker: not again once it names the sizes cached, again for v1's" in {
      val c = new Cache
      val photo = image("Once.jpg")
      c.write(photo, 666)
      val first = c.clean()
      val planted = c.write(photo, 400)
      val again = c.clean(before = c.svc.cachedSizes)
      val keptByMarker = left(planted)
      val v1 = c.clean(before = "*x250 300x250 150x120 *x375 450x375 225x180 *x500 600x500 300x240 max3840")
      (first must beSuccessfulTry) and (again must beSuccessfulTry) and (keptByMarker === Seq(true)) and
        (v1 must beSuccessfulTry) and (left(planted) === Seq(false))
    }

    "delete a file wider than 3840 when the directory holds a narrower one; keep a directory's only copies' narrowest" in {
      val c = new Cache
      val panorama = image("Panorama.jpg", 10000, 1000)
      // 500 tall, before the cap; 375 tall
      val (wider, kept) = (c.write(panorama, 5000), c.write(panorama, 3750))
      val narrower = image("Narrower_panorama.jpg", 7700, 1000)
      // within rounding of 3840, but wider; an odd width, the widest within the cap, so kept
      val (rounding, oddKept) = (c.write(narrower, 3850), c.write(narrower, 1000))
      val onlyWider = image("Only_wider.jpg", 10000, 1000)
      val (widest, onlyCopy) = (c.write(onlyWider, 5000), c.write(onlyWider, 4000))
      (c.clean() must beSuccessfulTry) and
        (left(wider, kept, rounding, oddKept, widest, onlyCopy) === Seq(false, true, false, true, false, true))
    }

    "run at the service's start, when the marker names other sizes" in {
      val c = new Cache
      val photo = image("At_start.jpg")
      val (odd, kept) = (c.write(photo, 400), c.write(photo, 666))
      Files.write(c.marker.toPath, "v1".getBytes("UTF-8"))
      val started = new Cache(existing = Some(c.dir))
      (left(odd, kept) === Seq(false, true)) and (started.markerText === Some(started.svc.cachedSizes))
    }

    "name both schemes and the cap in its marker" in {
      new Cache().svc.cachedSizes ===
        "v2 legacy=*x250,300x250,150x120,*x375,450x375,225x180,*x500,600x500,300x240 standard=250,330,500,960,1280 max3840"
    }
  }
}
