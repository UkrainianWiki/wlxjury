package controllers
package gallery.image

import db.scalikejdbc._
import flow.Phase
import org.intracer.wmua.{Image, ThumbSizes}
import org.jsoup.Jsoup
import play.api.Application
import play.api.test.FakeRequest
import scalikejdbc._
import services.{FakeWikimedia, LocalImageCacheService}
import testkit.SignIn._
import testkit.{AppDbSpec, RoundPhaseFixtures, SerialGroup}

import java.nio.file.Files
import scala.jdk.CollectionConverters._

/** A file deleted on Commons, of a standard contest, on the pages that list deleted files (contest files and Matching
  * files, with their large views): asked for at its widths on disk, whatever the scheme (the own-gallery plan §3.5).
  * The app's cache is a directory of the example's own: a Play app with a config of its own.
  */
class DeletedFilePagesSpec extends AppDbSpec with SerialGroup with RoundPhaseFixtures {
  override protected def serialReason: String = "builds a Play app of its own, with a cache directory of its own"

  private val pxInName = """/(\d+)px-""".r

  /** The widths of the thumbnails (`src` and `srcset`) of the images `selector` picks on `path`'s page, as `user`;
    * none unless the page is shown.
    */
  private def widths(app: Application, user: User, contestId: Long, path: String, selector: String): Seq[Int] = {
    val result = route(app, FakeRequest(GET, path).signedInAs(user, Some(contestId))).get
    if (status(result) != OK) Nil
    else
      Jsoup.parse(contentAsString(result)).select(selector).asScala.toSeq.flatMap { img =>
        img.attr("src") +: img.attr("srcset").split(",").map(_.trim.takeWhile(_ != ' ')).toSeq
      }.flatMap(url => pxInName.findFirstMatchIn(url).map(_.group(1).toInt))
  }

  /** The file, given a Commons url (the fixture's have none), under which the cache keeps its thumbnails. */
  private def withCommonsUrl(pageId: Long): Option[Image] =
    ImageJdbc.findById(pageId).map { image =>
      val url =
        s"https://upload.wikimedia.org/wikipedia/commons/a/ab/${image.title.stripPrefix("File:").replace(' ', '_')}"
      sql"UPDATE images SET url = $url WHERE page_id = $pageId".update()
      image.copy(url = Some(url))
    }

  /** A contest in the standard scheme with a round open to its jurors. */
  private def standardContest() = {
    val c = phaseContest()
    ContestJuryJdbc.setThumbSizes(c.id, ThumbSizes.Standard)
    (c, roundIn(c, Phase.Open))
  }

  "a standard contest's file deleted on Commons" should {

    "ask for a file deleted on Commons at its widths on disk, in the gallery and in its large view" in {
      val cacheDir = Files.createTempDirectory("thumb-sizes-cache").toFile
      cacheDir.deleteOnExit()
      testDbApp { app =>
        val (c, round) = standardContest()
        val pageId = 1000L * c.id + 1
        ImageJdbc.setDeleted(Seq(pageId))
        // cached after a switch: two standard widths only, neither the legacy scheme's nor the one the tile is shown at
        val onDisk = Set(330, 500)
        val image = withCommonsUrl(pageId)
        image.foreach(i =>
          onDisk.foreach(FakeWikimedia.placeCached(app.injector.instanceOf[LocalImageCacheService], i, _)))
        // the file's own tile among the others'
        val tile = s""".wlx-tiles img[alt="${image.fold("")(_.title)}"]"""
        val tiles = widths(app, c.admin, c.id, s"/contest/${c.id}/files?deleted=true", tile)
        val large = widths(app, c.admin, c.id, s"/contest/${c.id}/files/$pageId?deleted=true", "#large_image")
        // Matching files, where the file is still in the round, marked deleted; and its large view
        val review = widths(app, c.admin, c.id, s"/admin/rounds/${round.getId}/files", tile)
        val reviewLarge =
          widths(app, c.admin, c.id, s"/admin/rounds/${round.getId}/files/file/$pageId", "#large_image")
        (tiles must not(beEmpty)) and (tiles.toSet -- onDisk must beEmpty) and (large === Seq(500)) and
          (review must not(beEmpty)) and (review.toSet -- onDisk must beEmpty) and (reviewLarge === Seq(500))
      }(Map("wlxjury.thumbs.local-path" -> cacheDir.getAbsolutePath))
    }
  }
}
