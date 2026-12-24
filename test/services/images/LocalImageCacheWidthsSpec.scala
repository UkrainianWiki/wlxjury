package services
package images

import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse}
import org.apache.pekko.util.ByteString
import org.intracer.wmua.Image
import org.specs2.mutable.Specification

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}
import scala.jdk.CollectionConverters._
import scala.util.Try

/** The widths [[LocalImageCacheService]] asks of Wikimedia, for the proxy and the download job: each one of
  * Wikimedia's sizes or the original, as a Wikimedia that refuses the others answers ([[FakeWikimedia.refused]]).
  * Beside the serial group (testing practices §2.7, `SerialGroupSpec.Beside`): its futures wait on its own
  * services, folders and server, and its services read no database. Its largest images are originals of up to
  * 3000 × 4000 and thumbnails up to 3840 wide, made and decoded one file at a time: about 50 MB in use after a
  * collection at most.
  */
class LocalImageCacheWidthsSpec extends Specification with LocalImageCacheFixture {

  sequential

  // ── widths asked of Wikimedia ────────────────────────────────────────────

  "the widths asked of Wikimedia" should {

    // the files of ImageProxyWidthSpec's size list, a photo and a PDF each
    val files = for {
      (w, h) <- Seq((800, 600), (4000, 3000), (3000, 4000), (640, 480), (10000, 1000), (200, 150), (300, 400))
      ext <- Seq("Photo_%dx%d.jpg", "Doc_%dx%d.pdf")
      name = ext.format(w, h)
    } yield Image(1L, s"File:$name", Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$name"), None, w, h)

    /** The paths asked of a Wikimedia that answers each with an image of the size asked for
      * (the file's for an original) and refuses non-standard widths ([[asWikimedia]]).
      */
    def requested(fetch: LocalImageCacheService => Image => Future[Any], of: Seq[Image] = files): Seq[String] = {
      val paths = new ConcurrentLinkedQueue[String]()
      val binding = Await.result(
        Http().newServerAt("127.0.0.1", 0).bindSync { req =>
          val path = req.uri.path.toString
          paths.add(path)
          val image = files.find(f => path.contains(f.title.stripPrefix("File:"))).get
          val w = FakeWikimedia.thumbnailWidth(path).getOrElse(image.width)
          asWikimedia(req)(HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
            ByteString(jpegBytes(w, math.max(1, w * image.height / image.width))))))
        },
        5.seconds
      )
      try {
        of.foreach { file =>
          val svc = mkService(mkTempDir(), maxAttempts = 1, serverPort = Some(binding.localAddress.getPort))
          Try(Await.result(fetch(svc)(file), 30.seconds))
        }
      } finally Await.result(binding.unbind(), 5.seconds)
      paths.asScala.toSeq
    }

    "be one of Wikimedia's sizes or the original, for every width the proxy serves" in {
      val paths = requested(svc =>
        file =>
          Future.sequence(
            LocalImageCacheService.servedWidths(file).map(px => svc.fetchAndCacheAll(file, px).recover { case _ => () })))
      paths must not(beEmpty)
      forall(paths)(path => FakeWikimedia.refused(path) must beFalse)
    }

    "be one of Wikimedia's sizes or the original when a round is prefetched" in {
      val paths = requested(svc => file => svc.downloadAndResize(file))
      paths.size must be_>=(files.size)
      forall(paths)(path => FakeWikimedia.refused(path) must beFalse)
    }

    "never be the original of a file wider than Wikimedia's widest size, for the proxy or the download job" in {
      // the photos wider: 4000 × 3000, and 10000 × 1000, shown 5000 wide 500 tall, whose
      // thumbnails come from the 3840 px one
      val wide = files.filter(f => f.width > 3840 && !f.thumbnailOnly)
      val paths =
        requested(
          svc =>
            file =>
              Future.sequence(
                LocalImageCacheService.servedWidths(file).map(px => svc.fetchAndCacheAll(file, px).recover { case _ => () })),
          wide) ++ requested(svc => file => svc.downloadAndResize(file), wide)
      wide.map(f => (f.width, f.height)) === Seq((4000, 3000), (10000, 1000))
      // 3840 for the legacy set, 500 for the standard one's 250, 330 and 500, 960 and 1280 when asked for
      paths.filter(_.contains("Photo_10000x1000")).flatMap(FakeWikimedia.thumbnailWidth).distinct.sorted ===
        Seq(500, 960, 1280, 3840)
      forall(paths)(path => FakeWikimedia.thumbnailWidth(path) must beSome)
    }

    "be refused as Wikimedia does at other widths, so that a regression fails here" in {
      FakeWikimedia.refused("/wikipedia/commons/thumb/a/ab/Photo.jpg/333px-Photo.jpg") must beTrue
      FakeWikimedia.refused("/wikipedia/commons/thumb/a/ab/Doc.pdf/page1-824px-Doc.pdf.jpg") must beTrue
      FakeWikimedia.refused("/wikipedia/commons/thumb/a/ab/Photo.jpg/330px-Photo.jpg") must beFalse
      FakeWikimedia.refused("/wikipedia/commons/a/ab/Photo.jpg") must beFalse
    }
  }

  step(shutdown())
}
