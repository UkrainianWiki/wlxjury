package services
package images

import com.typesafe.config.ConfigFactory
import db.scalikejdbc.ImageJdbc.StoredFile
import org.apache.pekko.actor.ActorSystem
import org.specs2.mutable.Specification
import org.specs2.specification.AfterAll
import play.api.Configuration
import testkit.ExamplesAtOnce
import ua.org.wikimedia.wlx.jury.Image

import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import java.time.ZonedDateTime
import javax.imageio.ImageIO
import scala.concurrent.Await
import scala.concurrent.duration._

/** The thumbnails of a file deleted on Commons, which can't be fetched again: its widths on disk
  * ([[LocalImageCacheService.widthsOnDisk]], from its directory, in either scheme) and those its pages ask for of them
  * ([[LocalImageCacheService.cachedPx]], [[LocalImageCacheService.cachedSrcSet]]), the own-gallery plan §3.5.
  */
class DeletedFileThumbsSpec extends Specification with ExamplesAtOnce with AfterAll {
  override protected def parallelReason: String = "pure functions, and each example's cache directory of its own"

  private implicit val system: ActorSystem = ActorSystem("DeletedFileThumbsSpec")

  override def afterAll(): Unit = { val _ = Await.result(system.terminate(), 10.seconds) }

  private val photo =
    Image(1L, "File:Photo.jpg", Some("https://upload.wikimedia.org/wikipedia/commons/a/ab/Photo.jpg"), None, 4000, 3000)

  private def url(px: Int) = s"/wikipedia/commons/thumb/a/ab/Photo.jpg/${px}px-Photo.jpg"

  /** A service over an empty cache of its own, once its start is done. */
  private def service() = {
    val dir = Files.createTempDirectory("deleted-thumbs").toFile
    dir.deleteOnExit()
    val svc = new LocalImageCacheService(
      Configuration(ConfigFactory.parseString(
        s"""wlxjury.thumbs.local-path = "${dir.getAbsolutePath.replace("\\", "/")}"
           |wlxjury.thumbs.wiki-base-url = "http://127.0.0.1:1"
           |""".stripMargin)),
      system)(system.dispatcher)
    Await.result(svc.unusedSizesCleanedUp, 10.seconds)
    svc
  }

  "a deleted file's widths on disk" should {

    "be those its directory holds, of either scheme, narrowest first, none wider than 3840 and no other file" in {
      val svc = service()
      Seq(500, 330, 666, 5000).foreach { px =>
        val f = svc.localFile(photo, px)
        f.getParentFile.mkdirs()
        ImageIO.write(new BufferedImage(px, px * 3 / 4, BufferedImage.TYPE_INT_RGB), "JPEG", f)
      }
      val dir = svc.localFile(photo, 500).getParentFile
      Files.write(dir.toPath.resolve(".tmp-123.jpg"), Array[Byte](1))
      Files.write(dir.toPath.resolve("notes.txt"), Array[Byte](1))
      svc.widthsOnDisk(photo) === Seq(330, 500, 666)
    }

    "leave out a file named by an older rule, which can't be opened at its width" in {
      val svc = service()
      val dir = svc.localFile(photo, 330).getParentFile
      dir.mkdirs()
      ImageIO.write(new BufferedImage(330, 247, BufferedImage.TYPE_INT_RGB), "JPEG", svc.localFile(photo, 330))
      // a TIFF's page prefix before `lossy-`, and a long title's thumbnail name: both read as 666 and 960 wide
      Seq("page1-666px-Photo.jpg", "960px-thumbnail.jpg").foreach { name =>
        ImageIO.write(new BufferedImage(10, 8, BufferedImage.TYPE_INT_RGB), "JPEG", new File(dir, name))
      }
      svc.widthsOnDisk(photo) === Seq(330)
    }

    "be, for the pages, only those narrower than the file: none for a file of unknown width, whose page shows a grey box, not the file gone" in {
      val svc = service()
      val small = photo.copy(pageId = 2L, title = "File:Small.jpg",
        url = Some("https://upload.wikimedia.org/wikipedia/commons/a/ab/Small.jpg"), width = 400, height = 300)
      val unknown = photo.copy(pageId = 3L, title = "File:Unknown.jpg",
        url = Some("https://upload.wikimedia.org/wikipedia/commons/a/ab/Unknown.jpg"), width = 0, height = 0)
      for (image <- Seq(small, unknown); px <- Seq(250, 330, 500)) {
        val f = svc.localFile(image, px)
        f.getParentFile.mkdirs()
        ImageIO.write(new BufferedImage(px, px * 3 / 4, BufferedImage.TYPE_INT_RGB), "JPEG", f)
      }
      val gone = Some(ZonedDateTime.now())
      svc.widthsOnDiskOfDeleted(Seq(StoredFile(small, gone), StoredFile(unknown, gone))) ===
        Map(2L -> Seq(250, 330), 3L -> Nil)
    }

    "be none for a file never cached" in {
      service().widthsOnDisk(photo.copy(title = "File:Never.jpg",
        url = Some(
          "https://upload.wikimedia.org/wikipedia/commons/a/ab/Never.jpg"))) must beEmpty
    }
  }

  "the width a deleted file is asked for" should {

    "be the narrowest on disk at least as wide as it is shown, else the widest, none if none is on disk" in {
      (LocalImageCacheService.cachedPx(333, Seq(250, 330, 500, 960)) must beSome(500)) and
        (LocalImageCacheService.cachedPx(1000, Seq(250, 330)) must beSome(330)) and
        (LocalImageCacheService.cachedPx(250, Nil) must beNone)
    }

    "give a srcset of the widths on disk at 1.5 and 2 times the box: legacy, standard, or none wide enough" in {
      // a 4:3 file in the 300 × 250 box at 1.5x and 2x is shown 450 and 600 wide
      val legacy = Seq(150, 225, 300, 333, 450, 500, 600, 666)
      (LocalImageCacheService.cachedSrcSet(photo, 300, 250, legacy) === s"${url(450)} 1.5x, ${url(600)} 2x") and
        (LocalImageCacheService.cachedSrcSet(photo, 300, 250, Seq(250, 330, 500, 960)) ===
          s"${url(500)} 1.5x, ${url(960)} 2x") and
        (LocalImageCacheService.cachedSrcSet(photo, 300, 250, Seq(250, 330)) === "")
    }
  }
}
