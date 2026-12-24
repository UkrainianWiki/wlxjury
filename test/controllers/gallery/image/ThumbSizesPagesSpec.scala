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
import testkit.{RoundPhaseFixtures, ScopedAppDbSpec, TestData}

import java.nio.file.Files
import scala.jdk.CollectionConverters._

/** Every page with thumbnails asks for them at its contest's size scheme (`contest_jury.thumb_sizes`, the own-gallery
  * plan §3.5): a standard contest's at the standard widths only. One example per page, each through its controller's
  * read of the scheme and its template's use of it; the widths themselves are `GlobalSrcSetSpec`'s, a legacy contest's
  * pages the other page specs'.
  *
  * The fixture's files are 1000 × 800 and 3000 × 2000: in the legacy scheme the gallery asks for them at 312, 468,
  * 625 and 375, 562, 750 px, the 300 × 250 box at 300 and 450, the large view's strip at 150, 225 and 300, none a
  * standard width but 500.
  */
class ThumbSizesPagesSpec extends ScopedAppDbSpec with RoundPhaseFixtures {

  private val Standard = Global.standardWidths(3000, 2000).toSet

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

  /** Some thumbnails, all at standard widths, some of them other than 500 (the one width a legacy page shares). */
  private def standardOnly(seen: Seq[Int]) =
    (seen must not(beEmpty)) and (seen.toSet -- Standard must beEmpty) and (seen.filterNot(_ == 500) must not(beEmpty))

  "a standard contest's pages" should {

    "ask for a juror's binary gallery's thumbnails at the standard widths" in {
      testDbApp { app =>
        val (c, round) = standardContest()
        val juror = c.jurors.head
        standardOnly(
          widths(app, juror, c.id, s"/gallery/round/${round.getId}/user/${juror.getId}/page/1", "#gallery img"))
      }
    }

    "ask for a by-rate list's thumbnails at the standard widths" in {
      testDbApp { app =>
        val (c, round) = standardContest()
        val juror = c.jurors.head
        standardOnly(widths(app, juror, c.id, s"/byrate/round/${round.getId}/user/${juror.getId}/page/1",
          "li.gallerybox img"))
      }
    }

    "ask for the comments report's thumbnails at the standard widths" in {
      testDbApp { app =>
        val (c, round) = standardContest()
        val juror = c.jurors.head
        TestData.addComment(juror, round, 1000L * c.id + 5, "a comment")
        standardOnly(widths(app, juror, c.id, s"/comments/round/${round.getId}/user/${juror.getId}/page/1",
          "article.wlx-comments-row img"))
      }
    }

    "ask for the large view's strip of next files at the standard widths" in {
      testDbApp { app =>
        val (c, round) = standardContest()
        val juror = c.jurors.head
        standardOnly(
          widths(app, juror, c.id, s"/large/round/${round.getId}/user/${juror.getId}/pageid/${1000L * c.id + 1}",
            "ul.gallery img"))
      }
    }

    "ask for the contest's files at the standard widths" in {
      testDbApp { app =>
        val (c, _) = standardContest()
        standardOnly(widths(app, c.admin, c.id, s"/contest/${c.id}/files", "#gallery img"))
      }
    }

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
        val tile = s"""#gallery img[alt="${image.fold("")(_.title)}"]"""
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

    "ask for a file deleted on Commons at the legacy widths in a finished round's lists and its large view's strip" in {
      testDbApp { app =>
        val c = phaseContest()
        ContestJuryJdbc.setThumbSizes(c.id, ThumbSizes.Standard)
        // a finished round keeps a deleted file's votes, so its lists still show it
        val round = roundIn(c, Phase.Stopped)
        val (first, pageId) = (1000L * c.id + 1, 1000L * c.id + 2)
        TestData.addComment(c.jurors.head, round, pageId, "a comment")
        ImageJdbc.setDeleted(Seq(pageId))
        val title = ImageJdbc.findById(pageId).fold("")(_.title)
        // all the jurors' lists, as its admin views a finished round's
        val lists = s"round/${round.getId}/user/0"
        def seen(path: String, selector: String) = widths(app, c.admin, c.id, path, selector)
        val pages = Map(
          "gallery" -> seen(s"/gallery/$lists/page/1", s"""#gallery img[alt*="$title"]"""),
          "by rate" -> seen(s"/byrate/$lists/page/1", s"""li[id="$pageId"] img"""),
          "comments" -> seen(s"/comments/$lists/page/1", s"""article[id="$pageId"] img"""),
          "strip" -> seen(s"/large/$lists/pageid/$first", s"""ul.gallery a[href*="/$pageId"] img""")
        )
        val others = seen(s"/byrate/$lists/page/1", s"""li:not([id="$pageId"]) img""")
        // the legacy scheme's widths, none of the standard set's own; the pages that don't show it or ask otherwise
        (pages.filter { case (_, asked) => asked.isEmpty || asked.toSet.intersect(Standard - 500).nonEmpty } must
          beEmpty) and standardOnly(others)
      }
    }

    "ask for a contest file's large view's strip at the standard widths" in {
      testDbApp { app =>
        val (c, _) = standardContest()
        standardOnly(widths(app, c.admin, c.id, s"/contest/${c.id}/files/${1000L * c.id + 1}", "ul.gallery img"))
      }
    }

    "ask for Matching files' thumbnails at the standard widths" in {
      testDbApp { app =>
        val (c, round) = standardContest()
        standardOnly(widths(app, c.admin, c.id, s"/admin/rounds/${round.getId}/files", "#gallery img"))
      }
    }

    "ask for a Matching files file's large view's strip at the standard widths" in {
      testDbApp { app =>
        val (c, round) = standardContest()
        standardOnly(widths(app, c.admin, c.id, s"/admin/rounds/${round.getId}/files/file/${1000L * c.id + 1}",
          "ul.gallery img"))
      }
    }
  }
}
