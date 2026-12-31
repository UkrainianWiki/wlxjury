package controllers
package gallery.image

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.specs2.specification.AfterAll
import play.api.Application
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.{FakeWikimedia, LocalImageCacheService}
import testkit.SignIn._
import testkit.{RoundPhaseFixtures, ScopedAppDbSpec}
import ua.org.wikimedia.wlx.jury.{Image, ThumbSizes}

import java.nio.file.Files
import scala.jdk.CollectionConverters._

/** A contest switched back to the legacy sizes ("Switch back to legacy sizes", the own-gallery plan §3.5): its pages
  * ask for the legacy widths again. The proxy serves a file's legacy widths from disk, as it serves any width on
  * disk; a file with only its standard set on disk (imported after the switch, or never shown before it) is fetched
  * from Wikimedia once, on its first view: the miss fills its legacy set, whose widest is wider than the standard set's
  * (`LocalImageCacheService.missWidths`, `localSourceFile`). Wikimedia is a local server ([[FakeWikimedia]]), the
  * app's cache a directory of the example's own: a Play app with a config of its own.
  */
class ThumbSwitchBackPagesSpec extends ScopedAppDbSpec with RoundPhaseFixtures with FakeWikimedia with AfterAll {

  override def afterAll(): Unit = stopWikimedia()

  /** The paths Wikimedia was asked for that name a file of `c` by its contest's tag, under any title: a phase contest's
    * files are titled `<tag> <n>.jpg` (the switched one `New <tag> 1.jpg`, once `<tag> 1.jpg`), the tag no other
    * example's, and in a path followed by the underscore before the file's number (so `wlm-ukraine-12_` is not
    * `wlm-ukraine-123_`'s). The spec's examples run at once, so the requests of the others are beside them.
    */
  private def asked(c: PhaseContest): Seq[String] = {
    val tagged = imageDao.findByContest(c.contest).map(_.title.stripPrefix("File:")).filterNot(_.startsWith("New "))
      .map(title => title.substring(0, title.lastIndexOf(' ')).replace(' ', '_') + "_").distinct
    require(tagged.size == 1, s"the contest's files of one tag: $tagged")
    wikimediaRequests.toArray.toSeq.map(_.toString).filter(_.contains(tagged.head))
  }

  private val pxInName = """/(\d+)px-""".r

  /** The app's cache: a directory of the example's own, over the local Wikimedia. */
  private def cacheConfig(): Map[String, String] = {
    val config = thumbsConfig()
    Seq("wlxjury.thumbs.local-path", "wlxjury.thumbs.wiki-base-url").map(k => k -> config.get[String](k)).toMap
  }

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

  /** The file, renamed `New …` (this Wikimedia has only those files) and given a Commons url (the fixture's have none),
    * under which the cache keeps its thumbnails.
    */
  private def withCommonsUrl(pageId: Long): Option[Image] =
    ImageJdbc.findById(pageId).map { image =>
      val title = s"File:New ${image.title.stripPrefix("File:")}"
      val url = s"https://upload.wikimedia.org/wikipedia/commons/a/ab/${title.stripPrefix("File:").replace(' ', '_')}"
      sql"UPDATE images SET url = $url, title = $title WHERE page_id = $pageId".update()
      image.copy(url = Some(url), title = title)
    }

  /** A standard contest, its first file with `onDisk`'s widths (of that file) cached, switched back by its admin: the
    * file, the page's urls of its tile before and after, and the switch back's status.
    */
  private def switchedBack(app: Application, onDisk: Image => Seq[Int]) = {
    val c: PhaseContest = phaseContest()
    ContestJuryJdbc.setThumbSizes(c.id, ThumbSizes.Standard)
    ContestThumbSizes.invalidate(c.id)
    val image = withCommonsUrl(1000L * c.id + 1).get
    onDisk(image).foreach(FakeWikimedia.placeCached(app.injector.instanceOf[LocalImageCacheService], image, _))
    val tile = s""".wlx-tiles img[alt="${image.title}"]"""
    val path = s"/contest/${c.id}/files"
    val before = urls(app, c.admin, c.id, path, tile)
    val back = route(app,
      FakeRequest(POST, s"/contest/${c.id}/images/thumb-switch-back").signedInAs(c.admin, Some(c.id)).withCSRFToken)
      .get
    val backStatus = status(back)
    (c, image, before, urls(app, c.admin, c.id, path, tile), backStatus)
  }

  /** `url` asked for by `user`: its status and body. */
  private def proxied(app: Application, c: PhaseContest, url: String): (Int, Array[Byte]) = {
    val r = route(app, FakeRequest(GET, url).signedInAs(c.admin, Some(c.id))).get
    (status(r), contentAsBytes(r)(defaultAwaitTimeout, app.materializer).toArray)
  }

  "a contest switched back to the legacy sizes" should {

    "ask for its thumbnails at the legacy widths, each served from disk without asking Wikimedia" in {
      testDbApp { app =>
        val cache = app.injector.instanceOf[LocalImageCacheService]
        // switched to standard after its legacy widths were cached: both schemes' widths on disk
        val (c, image, before, after, backStatus) = switchedBack(app,
          i => (LocalImageCacheService.cachedWidths(i) ++ LocalImageCacheService.standardCachedWidths(i)).distinct)
        val legacy = LocalImageCacheService.cachedWidths(image)
        val standard = LocalImageCacheService.standardCachedWidths(image)
        val served = after.map { url =>
          val (code, bytes) = proxied(app, c, url)
          val onDisk = width(url).flatMap(px => cache.fileIfCached(image, px)).map(f => Files.readAllBytes(f.toPath))
          (code, onDisk.exists(_.sameElements(bytes)))
        }
        (before.flatMap(width) must not(beEmpty)) and (before.flatMap(width).toSet -- standard must beEmpty) and
          (backStatus === SEE_OTHER) and (after must not(beEmpty)) and
          (after.flatMap(width).toSet -- legacy must beEmpty) and
          (after.flatMap(width).toSet -- standard must not(beEmpty)) and
          (served.map(_._1).distinct === Seq(OK)) and (served.forall(_._2) must beTrue) and
          (asked(c) must beEmpty)
      }(cacheConfig())
    }

    "fetch a file with only its standard set on disk from Wikimedia once, on its first view, its legacy widths filled" in {
      testDbApp { app =>
        // imported after the switch, or never shown before it: only what the switch fills, all narrower than the
        // legacy set's widest, which a miss fills with the rest
        val (c, _, _, tiles, backStatus) =
          switchedBack(app, i => LocalImageCacheService.filledWidths(i, ThumbSizes.Standard))
        val first = tiles.distinct.map(url => proxied(app, c, url)._1)
        val askedFirst = asked(c).size
        val again = tiles.distinct.map(url => proxied(app, c, url)._1)
        (backStatus === SEE_OTHER) and (tiles must not(beEmpty)) and
          (first.distinct === Seq(OK)) and (askedFirst === 1) and
          (again.distinct === Seq(OK)) and (asked(c).size === askedFirst)
      }(cacheConfig())
    }
  }
}
