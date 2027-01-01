package services
package images

import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, ResponseEntity}
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import org.specs2.mutable.Specification
import play.api.Configuration
import ua.org.wikimedia.wlx.jury.Image

import java.awt.image.BufferedImage
import java.io.{ByteArrayInputStream, ByteArrayOutputStream, File}
import java.nio.file.Files
import java.nio.{ByteBuffer, ByteOrder}
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}
import java.util.zip.{CRC32, Deflater}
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
    def withCap(dir: File, port: Int, maxBytes: String): LocalImageCacheService =
      withSettings(dir, port, "own-file-max-bytes" -> maxBytes)

    /** A cache with these `wlxjury.thumbs.*` settings. */
    def withSettings(dir: File, port: Int, settings: (String, String)*): LocalImageCacheService = {
      val config = Configuration(settings.map { case (k, v) => s"wlxjury.thumbs.$k" -> v }: _*)
        .withFallback(mkConfig(dir, maxAttempts = 1, serverPort = Some(port)))
      val svc = new LocalImageCacheService(config, system)
      Await.result(svc.unusedSizesCleanedUp, 30.seconds)
      svc
    }

    /** A local server in Wikimedia's place whose every answer is a body that never ends, 64 KiB every 10 ms; the bytes
      * it has sent.
      */
    def withEndlessBody[T](body: (Int, AtomicLong, ConcurrentLinkedQueue[String]) => T): T =
      withBody(counted =>
        HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`,
          // 6.4 MB a second: what the server has sent is what the client read, and the little its socket took
          counted(Source.repeat(chunk64k).throttle(1, 10.millis))))(body)

    /** A local server in Wikimedia's place whose every answer is a body that declares 4 MiB (its `Content-Length`),
      * sent 64 KiB every 100 ms; the bytes it has sent.
      */
    def withDeclaredBody[T](body: (Int, AtomicLong, ConcurrentLinkedQueue[String]) => T): T =
      withBody(counted =>
        HttpEntity.Default(ContentTypes.`application/octet-stream`, 4L * 1024 * 1024,
          counted(Source.repeat(chunk64k).take(64).throttle(1, 100.millis))))(body)

    lazy val chunk64k = ByteString(new Array[Byte](64 * 1024))

    /** A local server in Wikimedia's place whose every answer is `entity`, its data counted as it is sent. */
    def withBody[T](entity: (Source[ByteString, Any] => Source[ByteString, Any]) => ResponseEntity)(
        body: (Int, AtomicLong, ConcurrentLinkedQueue[String]) => T): T = {
      val (sent, paths) = (new AtomicLong, new ConcurrentLinkedQueue[String]())
      val binding = Await.result(
        Http().newServerAt("127.0.0.1", 0).bindSync { req =>
          paths.add(req.uri.path.toString)
          HttpResponse(entity = entity(_.map { c => sent.addAndGet(c.size.toLong); c }))
        },
        5.seconds
      )
      try body(binding.localAddress.getPort, sent, paths)
      finally Await.result(binding.unbind(), 5.seconds)
    }

    /** A PNG's signature, header (IHDR) and a little data: `w` × `h`, `bitDepth` bits a sample, of `colorType` (6:
      * RGBA). Its header is what the cache reads before it decodes.
      */
    def pngHeader(w: Int, h: Int, bitDepth: Int, colorType: Int): Array[Byte] = {
      def chunk(kind: String, data: Array[Byte]): Array[Byte] = {
        val typed = kind.getBytes("ISO-8859-1") ++ data
        val crc = new CRC32()
        crc.update(typed)
        ByteBuffer.allocate(4 + typed.length + 4).putInt(data.length).put(typed).putInt(crc.getValue.toInt).array()
      }
      val ihdr = ByteBuffer.allocate(13).putInt(w).putInt(h).put(bitDepth.toByte).put(colorType.toByte)
        .put(Array[Byte](0, 0, 0)).array()
      val deflater = new Deflater()
      deflater.setInput(new Array[Byte](1024))
      deflater.finish()
      val idat = new Array[Byte](64)
      val idatBytes = idat.take(deflater.deflate(idat))
      Array[Byte](0x89.toByte, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a) ++ chunk("IHDR", ihdr) ++
        chunk("IDAT", idatBytes) ++ chunk("IEND", Array.emptyByteArray)
    }

    /** A lossless WebP (VP8L) whose header declares 16,384 × 16,384, the most it can. */
    def hugeWebp: Array[Byte] = {
      def le(n: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()
      // its signature, then 14 bits of width - 1 and 14 of height - 1, all ones; then a little data
      val vp8l = Array(0x2f.toByte) ++ le(0x0fffffff) ++ new Array[Byte](15)
      val chunk = "VP8L".getBytes("ISO-8859-1") ++ le(vp8l.length) ++ vp8l
      "RIFF".getBytes("ISO-8859-1") ++ le(4 + chunk.length) ++ "WEBP".getBytes("ISO-8859-1") ++ chunk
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
      val broken = Seq(0xff, 0xd8, 0xff, 0xe0).map(_.toByte).toArray // a JPEG's start, whose size can't be read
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
      // a lossless WebP 1 × 1: its header read by TwelveMonkeys' reader, small, so it is kept as it came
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

    "stop reading a download's body at download-max-bytes, not read in full, and not ask for it again" in {
      val image = commons("Endless", 400, 300)
      withEndlessBody { (port, sent, paths) =>
        val svc = withSettings(mkTempDir(), port, "download-max-bytes" -> "1 MiB")
        val results = Seq(400, 400).map(px => Try(Await.result(svc.fetchAndCacheAll(image, px), 30.seconds)))
        // the client stops reading at 1 MiB (Pekko's own bound, `max-to-strict-bytes`, is 50 MiB, here as in
        // production)
        forall(results)(_ must beFailedTry) and (results.head.failed.toOption must beSome(
          beAnInstanceOf[TooManyBytes])) and
          (sent.get must be_<(3L * 1024 * 1024)) and (paths.size === 1) and (svc.fileIfCached(image, 400) must beNone)
      }
    }

    "not ask for the file itself where the database's size of it is larger than download-max-bytes" in {
      val image = commons("Large", 400, 300).copy(size = Some(17 * 1024 * 1024))
      withFile(jpegBytes(400, 300)) { (port, paths) =>
        val svc = mkService(mkTempDir(), maxAttempts = 1, serverPort = Some(port))
        val result = Try(Await.result(svc.fetchAndCacheAll(image, 400), 30.seconds))
        val askedFirst = paths.size
        // not remembered: a version of it the database now says is small is asked for
        val replaced = Try(Await.result(svc.fetchAndCacheAll(image.copy(size = Some(64 * 1024)), 400), 30.seconds))
        (result.failed.toOption must beSome(beAnInstanceOf[TooManyBytes])) and (askedFirst === 0) and
          (replaced must beSuccessfulTry) and (paths.size === 1)
      }
    }

    "refuse by its decoded bytes, not its pixels alone, a 16-bit RGBA PNG just above 44 MB decoded, not decoded" in {
      val image = commons("Deep", 400, 300, "png")
      // 2400 × 2400 at 8 bytes a pixel: 46 MB; 2300 × 2300: 42 MB; both far under 3840 × 2880 pixels
      val above = pngHeader(2400, 2400, bitDepth = 16, colorType = 6)
      val below = pngHeader(2300, 2300, bitDepth = 16, colorType = 6)
      withFile(above) { (port, _) =>
        val svc = mkService(mkTempDir(), maxAttempts = 1, serverPort = Some(port))
        // 250: scaled from Wikimedia's 330, decoded here
        val result = Try(Await.result(svc.fetchAndCacheAll(image, 250), 30.seconds))
        (LocalImageCacheService.declaredSize(new ByteArrayInputStream(above)).toOption.flatten
          .map(_.bytesPerPixel) must beSome(8)) and
          (LocalImageCacheService.withinPixelLimit(new ByteArrayInputStream(above)) must beFalse) and
          (LocalImageCacheService.withinPixelLimit(new ByteArrayInputStream(below)) must beTrue) and
          (result.failed.toOption must beSome(beAnInstanceOf[TooManyPixels])) and (svc.decodeCount === 0)
      }
    }

    "read a WebP's header too, and refuse one that declares more pixels than it decodes" in {
      val image = commons("Huge", 400, 300, "webp")
      val bytes = hugeWebp
      withFile(bytes) { (port, _) =>
        val svc = mkService(mkTempDir(), maxAttempts = 1, serverPort = Some(port))
        val result = Try(Await.result(svc.fetchAndCacheAll(image, 400), 30.seconds))
        (LocalImageCacheService.declaredSize(new ByteArrayInputStream(bytes)).toOption.flatten
          .map(d => (d.width, d.height)) must beSome((16384, 16384))) and
          (result.failed.toOption must beSome(beAnInstanceOf[TooManyPixels])) and
          (svc.fileIfCached(image, 400) must beNone)
      }
    }

    "decode a fill's sources on the decode pool, a download's and a cached file's: one budget for every decode" in {
      val image = commons("Pooled", 800, 600)
      withFile(jpegBytes(800, 600)) { (port, _) =>
        val threads = new ConcurrentLinkedQueue[String]()
        val svc = new LocalImageCacheService(mkConfig(mkTempDir(), maxAttempts = 1, serverPort = Some(port)), system) {
          override private[services] def decodeBytes(bytes: Array[Byte]): BufferedImage = {
            threads.add(s"download ${Thread.currentThread().getName}")
            super.decodeBytes(bytes)
          }
          override private[services] def readImage(file: File): BufferedImage = {
            threads.add(s"cached ${Thread.currentThread().getName}")
            super.readImage(file)
          }
        }
        Await.result(svc.unusedSizesCleanedUp, 30.seconds)
        // first downloaded (nothing cached), then 250 scaled from the cached 500
        Await.result(svc.fill(Seq(image), _ => Seq(330, 500), "spec").done, 60.seconds)
        Await.result(svc.fill(Seq(image), _ => Seq(250), "spec").done, 60.seconds)
        val seen = threads.asScala.toSeq
        (seen.map(_.takeWhile(_ != ' ')).distinct must containTheSameElementsAs(Seq("download", "cached"))) and
          forall(seen)(_.dropWhile(_ != ' ').trim must startWith(LocalImageCacheService.DecodeThreadPrefix))
      }
    }

    "refuse a body whose Content-Length is over download-max-bytes before reading it, and not ask for it again" in {
      val image = commons("Declared", 400, 300)
      withDeclaredBody { (port, sent, paths) =>
        val svc = withSettings(mkTempDir(), port, "download-max-bytes" -> "1 MiB")
        val results = Seq(400, 400).map(px => Try(Await.result(svc.fetchAndCacheAll(image, px), 30.seconds)))
        // read, it would take 1.6 s to reach 1 MiB; refused by its length, it has sent little more than its first chunk
        (results.head.failed.toOption must beSome(beAnInstanceOf[TooManyBytes])) and
          (results(1) must beFailedTry) and (sent.get must be_<(512L * 1024)) and (paths.size === 1)
      }
    }

    "never scale a file wider than it decodes, though the database says it is wider (a file replaced on Commons by a tall one)" in {
      // the database's 960 × 720; the file now 100 × 2000: scaled to 960 by the database's width, 960 × 19,200
      val image = commons("Replaced", 960, 720, "png")
      val own = LocalImageCacheService.ownWidth(image)
      withFile(png(100, 2000, noise = true)) { (port, _) =>
        // larger than the cap: decoded and cached as a JPEG at its own width
        val svc = withCap(mkTempDir(), port, "64 KiB")
        // the file itself at its own width, and 250 scaled from Wikimedia's 330 (whose answer here is the file too)
        val answers = (own.toSeq :+ 250).map(px => Try(Await.result(svc.fetchAndCacheAll(image, px), 30.seconds)))
        val sizes = answers.map(_.toOption.flatMap(a => Option(ImageIO.read(new ByteArrayInputStream(a))))
          .map(i => (i.getWidth, i.getHeight)))
        // a fill of 60 and 250 from Wikimedia's 250: 60 cached, not 250
        val filled = Await.result(svc.fill(Seq(image), _ => Seq(60, 250), "spec").done, 30.seconds)
        (own must beSome(960)) and (sizes === Seq(Some((100, 2000)), Some((100, 2000)))) and
          (svc.fileIfCached(image, 960) must beNone) and (svc.fileIfCached(image, 250) must beNone) and
          (filled.failed === 0) and (svc.fileIfCached(image, 60) must beSome)
      }
    }

    "refuse to scale wider than the source or to more pixels than it decodes, the cascade's targets too" in {
      val svc = mkService(mkTempDir())
      val narrow = new BufferedImage(100, 2000, BufferedImage.TYPE_BYTE_GRAY)
      // 12 million pixels, more than 3840 × 2880, at 1 bit each
      val large = new BufferedImage(4000, 3000, BufferedImage.TYPE_BYTE_BINARY)
      // 960: 960 × 19,200, more pixels than it decodes too; 200: 200 × 4000, few pixels, but wider than the source
      (svc.scale(narrow, 960) must throwA[RefusedImage]) and (svc.scale(narrow, 200) must throwA[RefusedImage]) and
        (svc.cascadeScale(narrow, Seq(960, 100)) must throwA[RefusedImage]) and
        (svc.scale(large, 4000) must throwA[RefusedImage]) and
        (svc.scale(narrow, 50).getHeight === 1000) and (svc.scale(large, 2000).getHeight === 1500)
    }

    "end a fill whose decode throws a fatal error, a download's and a cached file's, so that the fills after it run" in {
      val image = commons("Fatal", 800, 600)
      withFile(jpegBytes(500, 375)) { (port, _) =>
        val (failDownload, failRead) = (new AtomicBoolean(true), new AtomicBoolean(true))
        def fatal = new LinkageError("the spec's fatal error")
        val svc = new LocalImageCacheService(mkConfig(mkTempDir(), maxAttempts = 1, serverPort = Some(port)), system) {
          override private[services] def decodeBytes(bytes: Array[Byte]): BufferedImage =
            if (failDownload.getAndSet(false)) throw fatal else super.decodeBytes(bytes)
          override private[services] def readImage(file: File): BufferedImage =
            if (failRead.getAndSet(false)) throw fatal else super.readImage(file)
        }
        Await.result(svc.unusedSizesCleanedUp, 30.seconds)
        // pending for ever, a fill would time out here, and every fill after it wait for the lane
        def fill(widths: Seq[Int]) = Await.result(svc.fill(Seq(image), _ => widths, "spec").done, 30.seconds)
        // the download's decode throws, then the next fill downloads 500; the cached 500's read throws, then 250
        val counts = Seq(Seq(500), Seq(500), Seq(250), Seq(250)).map(fill)
        (counts.map(_.failed) === Seq(1, 0, 1, 0)) and (svc.fileIfCached(image, 500) must beSome) and
          (svc.fileIfCached(image, 250) must beSome)
      }
    }

    "write a fill's size that is its source in the task that decoded it, not queued behind the pool's other tasks" in {
      val (image, other) = (commons("Held", 800, 600), commons("Other", 800, 600))
      withFile(jpegBytes(500, 375)) { (port, _) =>
        val events = new ConcurrentLinkedQueue[String]()
        val armed = new AtomicBoolean(false)
        @volatile var queued: Future[Option[Array[Byte]]] = Future.successful(None)
        val config = Configuration("wlxjury.thumbs.decoders" -> 1)
          .withFallback(mkConfig(mkTempDir(), maxAttempts = 1, serverPort = Some(port)))
        val svc = new LocalImageCacheService(config, system) {
          override private[services] def decodeBytes(bytes: Array[Byte]): BufferedImage = {
            // the one decoder busy with this task: another task, a cached file's scaling, queues behind it
            if (armed.getAndSet(false)) queued = scaledFromDisk(other, 250)
            super.decodeBytes(bytes)
          }
          override private[services] def readImage(file: File): BufferedImage = {
            events.add(s"read ${file.getName}")
            super.readImage(file)
          }
          override private[services] def writing(file: File): Unit = events.add(s"write ${file.getName}"): Unit
        }
        Await.result(svc.unusedSizesCleanedUp, 30.seconds)
        Await.result(svc.fill(Seq(other), _ => Seq(500), "spec").done, 30.seconds)
        armed.set(true)
        // Wikimedia's 500 of it, decoded, is the source; 500 is that image itself, 330 scaled from it
        Await.result(svc.fill(Seq(image), _ => Seq(330, 500), "spec").done, 30.seconds)
        Await.result(queued, 30.seconds)
        val seen = events.asScala.toSeq
        def at(event: String) = seen.indexOf(event)
        (at("read 500px-Other.jpg") must be_>=(0)) and (at("write 500px-Held.jpg") must be_>=(0)) and
          (at("write 500px-Held.jpg") must be_<(at("read 500px-Other.jpg"))) and
          (at("write 330px-Held.jpg") must be_>(at("read 500px-Other.jpg")))
      }
    }
  }

  step(shutdown())
}
