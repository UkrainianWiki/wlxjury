package controllers
package gallery.image

import db.scalikejdbc.User
import org.apache.pekko.stream.Materializer
import org.intracer.wmua.Image
import play.api.test.FakeRequest
import play.api.test.Helpers._
import services.LocalImageCacheService
import testkit.TestData
import testkit.Unique
import testkit.{AppDbSpec, SerialGroup}

import java.awt.image.BufferedImage
import java.io.{ByteArrayOutputStream, File}
import java.nio.file.Files
import java.util.Comparator
import javax.imageio.ImageIO
import scala.concurrent.duration._

class ImageProxyControllerSpec extends AppDbSpec with SerialGroup {
  override protected def serialReason: String =
    "builds and stops a Play app of its own"

  // Writes a minimal valid JPEG to the given file (creates parent dirs).
  private def writeJpeg(file: File, w: Int, h: Int): Unit = {
    file.getParentFile.mkdirs()
    val img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
    val baos = new ByteArrayOutputStream()
    ImageIO.write(img, "JPEG", baos)
    Files.write(file.toPath, baos.toByteArray)
  }

  // Deletes a directory tree (best-effort, used for test cleanup).
  private def deleteDir(dir: File): Unit =
    if (dir.exists()) {
      Files.walk(dir.toPath)
        .sorted(Comparator.reverseOrder())
        .forEach(p => Files.deleteIfExists(p))
    }

  /** Thumbnails are for signed-in users only: a juror of a contest, a new one for each request. */
  private def thumbRequest(path: String) = {
    val contest = TestData.insertContest("WLE", 2024, "Ukraine")
    val juror =
      TestData.createAccount(
        User("Juror", Unique.email("juror", "example.org"), None, Set("jury"), contestId = contest.id))
    FakeRequest("GET", path).withSession(Secured.UserName -> juror.email)
  }

  "ImageProxyController" should {

    "refuse a thumbnail without signing in" in {
      testDbApp { implicit app =>
        val result = route(app,
          FakeRequest("GET", "/wikipedia/commons/thumb/x/xx/NoSuchFile.jpg/250px-NoSuchFile.jpg")).get
        status(result) mustEqual UNAUTHORIZED
      }
    }

    "refuse a thumbnail to a session whose user no longer exists" in {
      testDbApp { implicit app =>
        val result = route(app,
          FakeRequest("GET", "/wikipedia/commons/thumb/x/xx/NoSuchFile.jpg/250px-NoSuchFile.jpg")
            .withSession(Secured.UserName -> Unique.email("removed", "example.org")))
          .get
        status(result) mustEqual UNAUTHORIZED
      }
    }

    "return 404 for a path not matching the thumb pattern" in {
      testDbApp { implicit app =>
        val result = route(app,
          thumbRequest("/wikipedia/commons/thumb/bad")).get
        status(result) must beOneOf(NOT_FOUND, BAD_REQUEST)
      }
    }

    "redirect to Wikimedia when image is not in DB" in {
      testDbApp { implicit app =>
        val result = route(app,
          thumbRequest(
            "/wikipedia/commons/thumb/x/xx/NoSuchFile.jpg/250px-NoSuchFile.jpg"))
          .get
        status(result) mustEqual SEE_OTHER
        header("Location", result) must beSome(contain("upload.wikimedia.org"))
      }
    }

    // Wikimedia refuses thumbnails at other widths than its own with 400 since 2026-05-13 (T414805)
    "redirect to Wikimedia at its next size up, not at a width it refuses, when image is not in DB" in {
      testDbApp { implicit app =>
        val widths = Seq(167 -> 250, 333 -> 500, 824 -> 960, 1466 -> 1920, 3840 -> 3840)
        forall(widths) { case (px, step) =>
          val result = route(app,
            thumbRequest(s"/wikipedia/commons/thumb/x/xx/NoSuchFile.jpg/${px}px-NoSuchFile.jpg")).get
          status(result) mustEqual SEE_OTHER
          header("Location", result) must beSome(
            beEqualTo(
              s"https://upload.wikimedia.org/wikipedia/commons/thumb/x/xx/NoSuchFile.jpg/${step}px-NoSuchFile.jpg"))
        }
      }
    }

    // Wikimedia URLs use underscores while DB titles store spaces.
    // e.g. URL: /My_Image.jpg  →  DB title: File:My Image.jpg
    "serve cached image when URL uses underscores but DB title has spaces" in {
      val tmpDir = Files.createTempDirectory("proxy-underscore-test").toFile

      // image.url uses underscores (as stored in DB from Wikimedia API)
      val image = Image(pageId = Unique.pageIds(1).head, title = "File:My Image.jpg",
        url = Some("https://upload.wikimedia.org/wikipedia/commons/a/ab/My_Image.jpg"),
        width = 800, height = 600)

      // Pre-create the cached file at the path LocalImageCacheService.localFile would produce:
      //   /wikipedia/commons/thumb/a/ab/My_Image.jpg/333px-My_Image.jpg
      // (333 = ImageUtil.resizeTo(800, 600, 250), the width scaled to a 250px-tall box)
      val cachedFile = new File(tmpDir,
        "wikipedia/commons/thumb/a/ab/My_Image.jpg/333px-My_Image.jpg")
      writeJpeg(cachedFile, w = 333, h = 250)

      implicit val cfg: Map[String, String] =
        Map("wlxjury.thumbs.local-path" -> tmpDir.getAbsolutePath)

      try {
        testDbApp { implicit app =>
          implicit val materializer: Materializer = app.materializer
          TestData.insertImages(Seq(image))

          // the registry's startup scan, a background Future over a single-file dir, has found the file
          val cache = app.injector.instanceOf[LocalImageCacheService]
          eventually(250, 20.millis)(cache.fileIfCached(image, 333) must beSome)

          // Request uses underscore (standard Wikimedia URL encoding)
          val result = route(app,
            thumbRequest(
              "/wikipedia/commons/thumb/a/ab/My_Image.jpg/333px-My_Image.jpg"))
            .get

          // Consume the streamed file response before the temporary directory is deleted.
          val responseBytes = contentAsBytes(result)
          status(result) mustEqual OK
          contentType(result) must beSome("image/jpeg")
          responseBytes.toArray.toSeq mustEqual Files.readAllBytes(cachedFile.toPath).toSeq
        }
      } finally {
        deleteDir(tmpDir)
      }
    }

    "redirect to Wikimedia when URL uses underscores but no matching image exists in DB" in {
      testDbApp { implicit app =>
        // No image inserted — DB is empty.
        // The underscore→space normalisation does not create a false match.
        val result = route(app,
          thumbRequest(
            "/wikipedia/commons/thumb/a/ab/No_Such_Image.jpg/250px-No_Such_Image.jpg"))
          .get
        status(result) mustEqual SEE_OTHER
        header("Location", result) must beSome(contain("upload.wikimedia.org"))
      }
    }

    "include /wikipedia/commons/thumb/ in the Wikimedia redirect URL" in {
      testDbApp { implicit app =>
        val result = route(app,
          thumbRequest(
            "/wikipedia/commons/thumb/x/xx/Missing.jpg/120px-Missing.jpg"))
          .get
        status(result) mustEqual SEE_OTHER
        header("Location", result) must beSome(
          beEqualTo("https://upload.wikimedia.org/wikipedia/commons/thumb/x/xx/Missing.jpg/120px-Missing.jpg"))
      }
    }

    "parse px from a PDF thumbnail (page1-250px- prefix) and redirect to Wikimedia" in {
      testDbApp { implicit app =>
        val result = route(app,
          thumbRequest(
            "/wikipedia/commons/thumb/a/ab/Report.pdf/page1-300px-Report.pdf.jpg"))
          .get
        // No matching image in DB → redirect to Wikimedia, at its next size up
        status(result) mustEqual SEE_OTHER
        header("Location", result) must beSome(
          beEqualTo("https://upload.wikimedia.org/wikipedia/commons/thumb/a/ab/Report.pdf/page1-330px-Report.pdf.jpg"))
      }
    }

    "parse px from a TIFF thumbnail (lossy-page1-250px- prefix) and redirect to Wikimedia" in {
      testDbApp { implicit app =>
        val result = route(app,
          thumbRequest(
            "/wikipedia/commons/thumb/a/ab/Scan.tif/lossy-page1-225px-Scan.tif.jpg"))
          .get
        status(result) mustEqual SEE_OTHER
        header("Location", result) must beSome(
          beEqualTo("https://upload.wikimedia.org/wikipedia/commons/thumb/a/ab/Scan.tif/lossy-page1-250px-Scan.tif.jpg"))
      }
    }

    "return 404 for px values exceeding the maximum allowed width" in {
      testDbApp { implicit app =>
        val result = route(app,
          thumbRequest(
            "/wikipedia/commons/thumb/x/xx/Photo.jpg/99999px-Photo.jpg"))
          .get
        status(result) mustEqual NOT_FOUND
      }
    }
  }
}
