package controllers
package gallery.image

import db.scalikejdbc._
import org.intracer.wmua.{Image, ThumbSizes}
import org.jsoup.Jsoup
import play.api.Application
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.{FakeWikimedia, LocalImageCacheService}
import testkit.SignIn._
import testkit.{AppDbSpec, RoundPhaseFixtures, SerialGroup}

import java.nio.file.Files
import scala.jdk.CollectionConverters._

/** A contest switched back to the legacy sizes ("Switch back to legacy sizes", the own-gallery plan §3.5): its pages
  * ask for the legacy widths again, and the proxy serves them from disk, asking Wikimedia nothing (the test app's
  * cache refuses a download from Wikimedia, `services.NoLiveThumbnails`). The app's cache is a directory of the
  * example's own: a Play app with a config of its own.
  */
class ThumbSwitchBackPagesSpec extends AppDbSpec with SerialGroup with RoundPhaseFixtures {
  override protected def serialReason: String = "builds a Play app of its own, with a cache directory of its own"

  private val pxInName = """/(\d+)px-""".r

  /** The thumbnails' urls (`src` and `srcset`) of the images `selector` picks on `path`'s page, as `user`. */
  private def urls(app: Application, user: User, contestId: Long, path: String, selector: String): Seq[String] = {
    val result = route(app, FakeRequest(GET, path).signedInAs(user, Some(contestId))).get
    if (status(result) != OK) Nil
    else
      Jsoup.parse(contentAsString(result)).select(selector).asScala.toSeq.flatMap { img =>
        img.attr("src") +: img.attr("srcset").split(",").map(_.trim.takeWhile(_ != ' ')).toSeq
      }.filter(_.nonEmpty)
  }

  private def width(url: String): Option[Int] = pxInName.findFirstMatchIn(url).map(_.group(1).toInt)

  /** The file, given a Commons url (the fixture's have none), under which the cache keeps its thumbnails. */
  private def withCommonsUrl(pageId: Long): Option[Image] =
    ImageJdbc.findById(pageId).map { image =>
      val url =
        s"https://upload.wikimedia.org/wikipedia/commons/a/ab/${image.title.stripPrefix("File:").replace(' ', '_')}"
      sql"UPDATE images SET url = $url WHERE page_id = $pageId".update()
      image.copy(url = Some(url))
    }

  "a contest switched back to the legacy sizes" should {

    "ask for its thumbnails at the legacy widths, served from disk without asking Wikimedia" in {
      val cacheDir = Files.createTempDirectory("thumb-back-cache").toFile
      cacheDir.deleteOnExit()
      testDbApp { app =>
        val c = phaseContest()
        ContestJuryJdbc.setThumbSizes(c.id, ThumbSizes.Standard)
        ContestThumbSizes.invalidate(c.id)
        val cache = app.injector.instanceOf[LocalImageCacheService]
        val image = withCommonsUrl(1000L * c.id + 1).get
        // switched to standard earlier: both schemes' widths on disk
        val legacy = LocalImageCacheService.cachedWidths(image)
        val standard = LocalImageCacheService.standardCachedWidths(image)
        (legacy ++ standard).distinct.foreach(FakeWikimedia.placeCached(cache, image, _))
        val tile = s"""#gallery img[alt="${image.title}"]"""
        val path = s"/contest/${c.id}/files"
        val before = urls(app, c.admin, c.id, path, tile).flatMap(width)
        val back = route(app,
          FakeRequest(POST, s"/contest/${c.id}/images/thumb-switch-back")
            .signedInAs(c.admin, Some(c.id)).withCSRFToken)
          .get
        val backStatus = status(back)
        val after = urls(app, c.admin, c.id, path, tile)
        val served = after.map { url =>
          val r = route(app, FakeRequest(GET, url).signedInAs(c.admin, Some(c.id))).get
          val bytes = contentAsBytes(r)(defaultAwaitTimeout, app.materializer).toArray
          val onDisk = width(url).flatMap(px => cache.fileIfCached(image, px)).map(f => Files.readAllBytes(f.toPath))
          (status(r), onDisk.exists(_.sameElements(bytes)))
        }
        (before must not(beEmpty)) and (before.toSet -- standard must beEmpty) and (backStatus === SEE_OTHER) and
          (after must not(beEmpty)) and (after.flatMap(width).toSet -- legacy must beEmpty) and
          (after.flatMap(width).toSet -- standard must not(beEmpty)) and
          (served.map(_._1).distinct === Seq(OK)) and (served.forall(_._2) must beTrue)
      }(Map("wlxjury.thumbs.local-path" -> cacheDir.getAbsolutePath))
    }
  }
}
