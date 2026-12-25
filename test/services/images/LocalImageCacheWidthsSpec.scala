package services
package images

import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse}
import org.apache.pekko.util.ByteString
import org.intracer.wmua.Image
import org.specs2.mutable.Specification
import play.api.Configuration

import java.awt.image.BufferedImage
import java.io.{ByteArrayInputStream, ByteArrayOutputStream, File}
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.{Arrays, Base64}
import javax.imageio.ImageIO
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}
import scala.jdk.CollectionConverters._
import scala.util.{Random, Try}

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

  // ── the file itself at its own width ─────────────────────────────────────

  "the file itself at its own width" should {

    /** A Commons file `w` × `h` named `name`. */
    def commons(name: String, w: Int, h: Int, ext: String = "jpg") =
      Image(1L, s"File:$name.$ext", Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$name.$ext"), None, w,
        h)

    /** A local server in Wikimedia's place that answers every request with `bytes`; the paths asked for. */
    def withFile[T](bytes: Array[Byte])(body: (Int, ConcurrentLinkedQueue[String]) => T): T =
      withAnswers(Seq(bytes))(body)

    /** [[withFile]], answering the n-th request with the n-th of `answers`, every later one with the last. */
    def withAnswers[T](answers: Seq[Array[Byte]])(body: (Int, ConcurrentLinkedQueue[String]) => T): T = {
      val paths = new ConcurrentLinkedQueue[String]()
      val binding = Await.result(
        Http().newServerAt("127.0.0.1", 0).bindSync { req =>
          paths.add(req.uri.path.toString)
          val bytes = answers(math.min(paths.size, answers.size) - 1)
          asWikimedia(req)(HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, ByteString(bytes))))
        },
        5.seconds
      )
      try body(binding.localAddress.getPort, paths)
      finally Await.result(binding.unbind(), 5.seconds)
    }

    /** A cache whose file itself is cached as it came up to `maxBytes`. */
    def withCap(dir: File, port: Int, maxBytes: String): LocalImageCacheService = {
      val config = Configuration("wlxjury.thumbs.own-file-max-bytes" -> maxBytes)
        .withFallback(mkConfig(dir, maxAttempts = 1, serverPort = Some(port)))
      val svc = new LocalImageCacheService(config, system)
      Await.result(svc.unusedSizesCleanedUp, 30.seconds)
      svc
    }

    def png(w: Int, h: Int, noise: Boolean = false): Array[Byte] = {
      val img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
      if (noise) {
        val random = new Random(1)
        for (x <- 0 until w; y <- 0 until h) img.setRGB(x, y, random.nextInt())
      }
      val out = new ByteArrayOutputStream()
      ImageIO.write(img, "PNG", out)
      out.toByteArray
    }

    // compared as arrays: a failed match of two long byte lists would print their difference, element by element
    def same(a: Array[Byte], b: Array[Byte]): Boolean = Arrays.equals(a, b)

    /** A grey PNG 400 × 28,000, a few kilobytes: 11.2 million pixels, more than 3840 × 2880. */
    def tallPng: Array[Byte] = {
      val out = new ByteArrayOutputStream()
      ImageIO.write(new BufferedImage(400, 28000, BufferedImage.TYPE_BYTE_GRAY), "PNG", out)
      out.toByteArray
    }

    /** A GIF whose logical screen is 400 × 300 and whose first frame is 400 × 28,000: its frame is what a decode
      * allocates.
      */
    def hugeFrameGif: Array[Byte] = {
      val out = new ByteArrayOutputStream()
      ImageIO.write(new BufferedImage(400, 28000, BufferedImage.TYPE_BYTE_BINARY), "gif", out)
      val bytes = out.toByteArray
      // the logical screen descriptor's width and height, little-endian, after "GIF89a"
      Seq(6 -> 400, 8 -> 300).foreach { case (at, v) => bytes(at) = (v & 0xff).toByte; bytes(at + 1) = (v >> 8).toByte }
      bytes
    }

    def onDisk(svc: LocalImageCacheService, image: Image, px: Int): Option[Array[Byte]] =
      svc.fileIfCached(image, px).filter(_.isFile).map(f => Files.readAllBytes(f.toPath))

    "be its width where a page links it, and no other: none for a file wider than every thumbnail, only thumbnails show, not on Commons or of unknown width" in {
      // 400 × 300: the legacy height-375 and -500 boxes reach its width; 800 × 600: the standard 960 does; 300 × 150: all
      // but the thumbnail box; 1000 × 750: no width of either scheme reaches it (666 and 960 at most)
      (LocalImageCacheService.ownWidth(commons("A", 400, 300)) must beSome(400)) and
        (LocalImageCacheService.ownWidth(commons("A", 800, 600)) must beSome(800)) and
        (LocalImageCacheService.ownWidth(commons("A", 300, 150)) must beSome(300)) and
        (LocalImageCacheService.ownWidth(commons("A", 1000, 750)) must beNone) and
        (LocalImageCacheService.ownWidth(commons("A", 4000, 3000)) must beNone) and
        forall(Seq("svg", "pdf", "tif", "webm", "djvu", "xcf", "stl"))(ext =>
          LocalImageCacheService.ownWidth(commons("A", 400, 300, ext)) must beNone) and
        forall(Seq("jpeg", "png", "gif", "webp"))(ext =>
          LocalImageCacheService.ownWidth(commons("A", 400, 300, ext)) must beSome(400)) and
        // the standard 960 reaches a tall file's width, but it has more pixels than the cache decodes; one of unknown
        // height may have any number
        (LocalImageCacheService.ownWidth(commons("A", 400, 28000)) must beNone) and
        (LocalImageCacheService.ownWidth(commons("A", 400, 0)) must beNone) and
        (LocalImageCacheService.ownWidth(
          commons("A", 400, 300).copy(url = Some("https://example.org/wikipedia/commons/a/ab/A.jpg"))) must beNone) and
        (LocalImageCacheService.ownWidth(commons("A", 0, 0)) must beNone) and
        (LocalImageCacheService.servedWidths(commons("A", 1000, 750)) must not(contain(1000))) and
        (LocalImageCacheService.servedWidths(commons("A", 400, 300)) must contain(400))
    }

    "be downloaded once on a miss, cached as it came beside the thumbnails, and served from disk after" in {
      val image = commons("Small", 400, 300)
      val bytes = jpegBytes(400, 300)
      withFile(bytes) { (port, paths) =>
        val svc = mkService(mkTempDir(), maxAttempts = 1, serverPort = Some(port))
        val first = Await.result(svc.fetchAndCacheAll(image, 400), 30.seconds)
        val second = Await.result(svc.fetchAndCacheAll(image, 400), 30.seconds)
        (same(first, bytes) must beTrue) and (same(second, bytes) must beTrue) and
          (onDisk(svc, image, 400).exists(same(_, bytes)) must beTrue) and
          (svc.fileIfCached(image, 400).map(_.getName) must beSome("400px-Small.jpg")) and
          (paths.asScala.toSeq === Seq("/wikipedia/commons/a/ab/Small.jpg"))
      }
    }

    "cache a PNG as it came, its type by its first bytes" in {
      val image = commons("Drawing", 400, 300, "png")
      val bytes = png(400, 300)
      withFile(bytes) { (port, _) =>
        val svc = mkService(mkTempDir(), maxAttempts = 1, serverPort = Some(port))
        val answer = Await.result(svc.fetchAndCacheAll(image, 400), 30.seconds)
        Await.result(svc.fetchAndCacheAll(image, 400), 30.seconds) // waits for the write
        (LocalImageCacheService.imageType(answer) must beSome("image/png")) and
          (onDisk(svc, image, 400).exists(same(_, bytes)) must beTrue) and
          (svc.fileIfCached(image, 400).flatMap(LocalImageCacheService.imageTypeOf) must beSome("image/png"))
      }
    }

    "be cached as a JPEG at its own width, decoded here, when it is larger than the byte cap" in {
      val image = commons("Noise", 400, 300, "png")
      val bytes = png(400, 300, noise = true)
      withFile(bytes) { (port, paths) =>
        val svc = withCap(mkTempDir(), port, "64 KiB")
        val answer = Await.result(svc.fetchAndCacheAll(image, 400), 30.seconds)
        val again = Await.result(svc.fetchAndCacheAll(image, 400), 30.seconds)
        val stored = onDisk(svc, image, 400)
        (bytes.length must be_>(64 * 1024)) and (LocalImageCacheService.imageType(answer) must beSome("image/jpeg")) and
          (Option(ImageIO.read(new ByteArrayInputStream(answer))).map(_.getWidth) must beSome(400)) and
          (stored.flatMap(LocalImageCacheService.imageType) must beSome("image/jpeg")) and
          (stored.exists(same(_, bytes)) must beFalse) and (stored.exists(same(_, again)) must beTrue) and
          (paths.size === 1)
      }
    }

    "never be cached or served as it came when it is of another type than JPEG, PNG, GIF or WebP (an SVG, HTML)" in {
      val image = commons("Script", 400, 300)
      val svg = """<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script></svg>""".getBytes("UTF-8")
      withFile(svg) { (port, _) =>
        val svc = mkService(mkTempDir(), maxAttempts = 1, serverPort = Some(port))
        val result = Try(Await.result(svc.fetchAndCacheAll(image, 400), 30.seconds))
        (result must beFailedTry) and (svc.fileIfCached(image, 400) must beNone) and
          (LocalImageCacheService.imageType(svg) must beNone)
      }
    }

    "never be asked for at another width, nor for a file only thumbnails show (an SVG: its PNG thumbnail)" in {
      val photo = commons("Small", 400, 300)
      val drawing = commons("Drawing", 400, 300, "svg")
      withFile(jpegBytes(500, 375)) { (port, paths) =>
        val svc = mkService(mkTempDir(), maxAttempts = 1, serverPort = Some(port))
        // 500 and 960: the large view's fallback and a standard width, served, not cached
        Seq(500, 960).foreach(px => Await.result(svc.fetchAndCacheAll(photo, px), 30.seconds))
        Await.result(svc.fetchAndCacheAll(drawing, 400), 30.seconds)
        (svc.fileIfCached(photo, 500) must beNone) and (svc.fileIfCached(photo, 960) must beNone) and
          (svc.fileIfCached(drawing, 400) must beNone) and
          (paths.asScala.toSeq.filter(_.contains("Drawing")) === Seq(
            "/wikipedia/commons/thumb/a/ab/Drawing.svg/500px-Drawing.svg.png"))
      }
    }

    "refuse a download whose header declares more pixels than it decodes (a tall PNG), not decoded, and not asked for again" in {
      val image = commons("Tall", 400, 300, "png")
      val bytes = tallPng
      withFile(bytes) { (port, paths) =>
        val svc = mkService(mkTempDir(), maxAttempts = 1, serverPort = Some(port))
        // 250: scaled from Wikimedia's 330 (whose answer here is the tall PNG too), decoded here; 400: the file
        // itself, kept as it came; each asked for twice
        val results = Seq(250, 400, 250, 400).map(px => Try(Await.result(svc.fetchAndCacheAll(image, px), 30.seconds)))
        (LocalImageCacheService.withinPixelLimit(new ByteArrayInputStream(bytes)) must beFalse) and
          forall(results)(_ must beFailedTry) and (svc.decodeCount === 0) and
          (svc.fileIfCached(image, 250) must beNone) and (svc.fileIfCached(image, 400) must beNone) and
          (paths.asScala.toSeq === Seq("/wikipedia/commons/thumb/a/ab/Tall.png/330px-Tall.png",
            "/wikipedia/commons/a/ab/Tall.png"))
      }
    }

    "refuse it in a fill (\"Download images locally\", the switch) too, not decoded, and not ask for it again" in {
      val image = commons("Tall_fill", 400, 300, "png")
      withFile(tallPng) { (port, paths) =>
        val svc = mkService(mkTempDir(), maxAttempts = 1, serverPort = Some(port))
        Seq(1, 2).foreach(_ => Await.result(svc.fill(Seq(image), _ => Seq(250), "spec").done, 60.seconds))
        (svc.fileIfCached(image, 250) must beNone) and (paths.size === 1)
      }
    }

    "refuse an answer whose header can't be read, but ask again: only a header that declares too many pixels is remembered" in {
      val image = commons("Broken", 400, 300)
      val broken = Array(0xff, 0xd8, 0xff, 0xe0).map(_.toByte) // a JPEG's start, whose size can't be read
      val good = jpegBytes(400, 300)
      withAnswers(Seq(broken, good)) { (port, paths) =>
        val svc = mkService(mkTempDir(), maxAttempts = 1, serverPort = Some(port))
        val first = Try(Await.result(svc.fetchAndCacheAll(image, 400), 30.seconds))
        val second = Try(Await.result(svc.fetchAndCacheAll(image, 400), 30.seconds))
        (LocalImageCacheService.declaredSize(new ByteArrayInputStream(broken)) must beFailedTry) and
          (first must beFailedTry) and (second.toOption.exists(same(_, good)) must beTrue) and (paths.size === 2)
      }
    }

    "never cache as it came a GIF whose first frame is larger than it decodes, though its logical screen is small" in {
      val image = commons("Frame", 400, 300, "gif")
      val bytes = hugeFrameGif
      withFile(bytes) { (port, _) =>
        val svc = mkService(mkTempDir(), maxAttempts = 1, serverPort = Some(port))
        val result = Try(Await.result(svc.fetchAndCacheAll(image, 400), 30.seconds))
        // under the byte cap (1 MiB): it would be kept as it came
        (bytes.length must be_<(1024 * 1024)) and (LocalImageCacheService.imageType(bytes) must beSome("image/gif")) and
          (LocalImageCacheService.withinPixelLimit(new ByteArrayInputStream(bytes)) must beFalse) and
          (result must beFailedTry) and (svc.fileIfCached(image, 400) must beNone)
      }
    }

    "not decode a file on disk whose header declares more pixels than it decodes (a file deleted on Commons)" in {
      val image = commons("Deleted", 400, 300, "png")
      val svc = mkService(mkTempDir(), maxAttempts = 1)
      FakeWikimedia.placeFile(svc, image, 400, tallPng)
      val scaled = Await.result(svc.scaledFromDisk(image, 250), 30.seconds)
      (svc.widthsOnDisk(image) must contain(400)) and (scaled must beNone)
    }

    "cache a file exactly at the byte cap as it came" in {
      val image = commons("Edge", 400, 300)
      val jpeg = jpegBytes(400, 300)
      // padded after its end marker to the cap, which a decoder ignores
      val bytes = Arrays.copyOf(jpeg, 64 * 1024)
      withFile(bytes) { (port, _) =>
        val svc = withCap(mkTempDir(), port, "64 KiB")
        Await.result(svc.fetchAndCacheAll(image, 400), 30.seconds)
        Await.result(svc.fetchAndCacheAll(image, 400), 30.seconds) // waits for the write
        (jpeg.length must be_<(64 * 1024)) and (onDisk(svc, image, 400).exists(same(_, bytes)) must beTrue)
      }
    }

    "cache a GIF and a WebP as they came, each its type by its first bytes" in {
      val gif = {
        val out = new ByteArrayOutputStream()
        ImageIO.write(new BufferedImage(400, 300, BufferedImage.TYPE_BYTE_INDEXED), "gif", out)
        out.toByteArray
      }
      // a lossless WebP 1 × 1: nothing here decodes a WebP, so it is kept as it came, unscaled
      val webp = Base64.getDecoder.decode("UklGRhoAAABXRUJQVlA4TA0AAAAvAAAAEAcQERGIiP4HAA==")
      forall(Seq(("Anim", "gif", gif, "image/gif"), ("Pic", "webp", webp, "image/webp"))) {
        case (name, ext, bytes, mime) =>
          val image = commons(name, 400, 300, ext)
          withFile(bytes) { (port, _) =>
            val svc = mkService(mkTempDir(), maxAttempts = 1, serverPort = Some(port))
            val answer = Await.result(svc.fetchAndCacheAll(image, 400), 30.seconds)
            Await.result(svc.fetchAndCacheAll(image, 400), 30.seconds) // waits for the write
            (same(answer, bytes) must beTrue) and (onDisk(svc, image, 400).exists(same(_, bytes)) must beTrue) and
              (svc.fileIfCached(image, 400).flatMap(LocalImageCacheService.imageTypeOf) must beSome(mime))
          }
      }
    }

    "not pass on as Wikimedia sent it a file of another type than the proxy serves (the large view's 1280)" in {
      val image = commons("Page", 400, 300)
      withFile("<html><script>alert(1)</script></html>".getBytes("UTF-8")) { (port, _) =>
        val svc = mkService(mkTempDir(), maxAttempts = 1, serverPort = Some(port))
        Try(Await.result(svc.fetchAndCacheAll(image, 1280), 30.seconds)) must beFailedTry
      }
    }
  }

  step(shutdown())
}
