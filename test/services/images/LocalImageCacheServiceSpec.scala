package services
package images

import LocalImageCacheService.Download
import com.typesafe.config.ConfigFactory
import controllers.Global
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.headers.RawHeader
import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, _}
import org.apache.pekko.util.ByteString
import org.intracer.wmua.{Image, ImageUtil, ThumbSizes}
import org.specs2.mutable.Specification
import play.api.Configuration
import testkit.SerialGroup

import java.awt.image.BufferedImage
import java.io.{ByteArrayInputStream, ByteArrayOutputStream, File, IOException}
import java.nio.file.Files
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, CyclicBarrier, TimeUnit}
import javax.imageio.ImageIO
import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.jdk.CollectionConverters._
import scala.util.Try

class LocalImageCacheServiceSpec extends Specification with SerialGroup {
  override protected def serialReason: String =
    "decodes images of up to 4000×3000 (48 MB each) two at a time in a fork's 384 MB heap, on threads of its own; " +
      "its service's code reads the database (each example that reaches a read overrides it, unseen by the scan)"

  sequential

  // ── shared Pekko system ──────────────────────────────────────────────────

  private implicit val system: ActorSystem = ActorSystem("LocalImageCacheServiceSpec")
  private implicit val ec: ExecutionContext = system.dispatcher

  // ── helpers ──────────────────────────────────────────────────────────────

  /** A service whose own start (registry, then the unused-sizes cleanup, which writes the sizes
    * marker through a `.tmp-` file) has finished, so an example's explicit `initRegistry()` doesn't
    * walk the cache while that temp file is moved (`NoSuchFileException` from `Files.walk`, CI
    * run 41693236416 on #249).
    */
  private def mkService(dir: File, maxAttempts: Int = 3, serverPort: Option[Int] = None,
      on: ExecutionContext = ec): LocalImageCacheService = {
    val svc = new LocalImageCacheService(mkConfig(dir, maxAttempts, serverPort), system)(on)
    Await.result(svc.unusedSizesCleanedUp, 30.seconds)
    svc
  }

  /** The service's execution context, counting its tasks not yet run to their end: [[idle]] waits until none is
    * left, for an example that checks that background work did nothing (a write, a progress update) without
    * sleeping. A task's own continuations are submitted before it ends, so a chain is never seen idle midway.
    */
  private final class TrackingEc extends ExecutionContext {
    private val pending = new AtomicInteger
    def execute(task: Runnable): Unit = {
      pending.incrementAndGet()
      ec.execute { () =>
        try task.run()
        finally pending.synchronized { if (pending.decrementAndGet() == 0) pending.notifyAll() }
      }
    }
    def reportFailure(cause: Throwable): Unit = ec.reportFailure(cause)

    /** Whether no task is left, waiting 10 s at most. */
    def idle(): Boolean = pending.synchronized {
      val deadline = 10.seconds.fromNow
      while (pending.get > 0 && deadline.hasTimeLeft()) pending.wait(math.max(1L, deadline.timeLeft.toMillis))
      pending.get == 0
    }
  }

  /** The service's execution context, holding its tasks once closed ([[close]]) until [[release]] passes them on
    * to `under`, or [[runOne]] runs the first held on the caller's thread: an example acts between a write's
    * start and its end, or between a read of a source and the writes scaled from it, without sleeping.
    */
  private final class GatedEc(under: ExecutionContext) extends ExecutionContext {
    private val held = new ArrayDeque[Runnable]
    private var open = true
    def execute(task: Runnable): Unit =
      if (synchronized { if (!open) held.add(task); open }) under.execute(task)
    def reportFailure(cause: Throwable): Unit = under.reportFailure(cause)
    def close(): Unit = synchronized { open = false }
    def heldCount: Int = synchronized(held.size)
    def runOne(): Unit = synchronized(Option(held.poll())).foreach(_.run())
    def release(): Unit = {
      val tasks = synchronized {
        open = true
        val all = held.asScala.toList
        held.clear()
        all
      }
      tasks.foreach(under.execute)
    }
  }

  /** The Wikimedia base of a service with no server of the example's: nothing listens there (port 1 can't be bound
    * without root), so a fetch is refused at once and a service built here never reaches live Wikimedia, which
    * `testkit.LiveWikimedia`'s guard doesn't cover for a service built by hand.
    */
  private val NoWikimedia = "http://127.0.0.1:1"

  private def mkConfig(dir: File, maxAttempts: Int = 3, serverPort: Option[Int] = None): Configuration = {
    val wikiBase = serverPort.map(p => s"http://localhost:$p").getOrElse(NoWikimedia)
    Configuration(
      ConfigFactory.parseString(
        s"""wlxjury.thumbs.local-path = "${dir.getAbsolutePath.replace("\\", "/")}"
           |wlxjury.thumbs.parallelism = 2
           |wlxjury.thumbs.rate-per-second = 10
           |wlxjury.thumbs.max-attempts = $maxAttempts
           |wlxjury.thumbs.wiki-base-url = "$wikiBase"
           |""".stripMargin
      )
    )
  }

  private def mkTempDir(): File = {
    val d = Files.createTempDirectory("wlxjury-test").toFile
    d.deleteOnExit()
    d
  }

  /** Polls until all given files exist, or throws after the timeout. */
  private def awaitFiles(files: File*): Unit = {
    val deadline = System.currentTimeMillis() + 5000L
    while (files.exists(!_.exists()) && System.currentTimeMillis() < deadline)
      Thread.sleep(20)
    files.filter(!_.exists()).foreach(f =>
      throw new AssertionError(s"File never appeared: ${f.getAbsolutePath}")
    )
  }

  /** Minimal valid JPEG bytes for a synthetic image of given dimensions. */
  private def jpegBytes(w: Int = 800, h: Int = 600): Array[Byte] = {
    val img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
    val baos = new ByteArrayOutputStream()
    ImageIO.write(img, "JPEG", baos)
    baos.toByteArray
  }

  /** Image with a standard wikimedia URL pattern. */
  private def mkImage(
      id: Long = 1,
      w: Int = 4000,
      h: Int = 3000,
      filename: String = "Test_photo.jpg"
  ): Image = Image(
    pageId = id,
    title = s"File:$filename",
    url = Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$filename"),
    width = w,
    height = h
  )

  /** As Wikimedia: 400 for a thumbnail at a width not among its sizes ([[FakeWikimedia.refused]]). */
  private def asWikimedia(request: HttpRequest)(response: => HttpResponse): HttpResponse =
    if (FakeWikimedia.refused(request.uri.path.toString)) HttpResponse(StatusCodes.BadRequest) else response

  /** Starts a local HTTP server whose response depends on the (1-based) request count; as
    * Wikimedia, it refuses a thumbnail at a width not among its sizes ([[asWikimedia]]).
    * Shuts down the server after the body returns.
    */
  private def withServer[T](handler: Int => HttpResponse)(body: Int => T): T = {
    val requestCount = new AtomicInteger(0)
    val binding = Await.result(
      Http().newServerAt("127.0.0.1", 0).bindSync { request =>
        val n = requestCount.incrementAndGet()
        asWikimedia(request)(handler(n))
      },
      5.seconds
    )
    try {
      body(binding.localAddress.getPort)
    } finally {
      Await.result(binding.unbind(), 5.seconds)
    }
  }

  // ── wikiThumbUrl ──────────────────────────────────────────────────────────

  "wikiThumbUrl" should {

    val svc = mkService(mkTempDir())

    "construct a JPEG thumb URL" in {
      val img = mkImage(filename = "Photo.jpg")
      svc.wikiThumbUrl(img, 640) must beSome(
        s"$NoWikimedia/wikipedia/commons/thumb/a/ab/Photo.jpg/640px-Photo.jpg"
      )
    }

    "add page1- prefix and .jpg suffix for PDF" in {
      val img = mkImage(filename = "Doc.pdf").copy(
        url = Some("https://upload.wikimedia.org/wikipedia/commons/a/ab/Doc.pdf")
      )
      svc.wikiThumbUrl(img, 640) must beSome(
        s"$NoWikimedia/wikipedia/commons/thumb/a/ab/Doc.pdf/page1-640px-Doc.pdf.jpg"
      )
    }

    "add lossy-page1- prefix and .jpg suffix for TIF" in {
      val img = mkImage(filename = "Scan.tif").copy(
        url = Some("https://upload.wikimedia.org/wikipedia/commons/a/ab/Scan.tif")
      )
      svc.wikiThumbUrl(img, 640) must beSome(
        s"$NoWikimedia/wikipedia/commons/thumb/a/ab/Scan.tif/lossy-page1-640px-Scan.tif.jpg"
      )
    }

    "use thumbnail.jpg for filenames longer than 165 UTF-8 bytes" in {
      val longName = "A" * 166 + ".jpg" // 170 chars, well over 165 UTF-8 bytes
      val img = mkImage(filename = longName).copy(
        url = Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$longName")
      )
      svc.wikiThumbUrl(img, 640) must beSome(contain("640px-thumbnail.jpg"))
    }

    "return None for a non-wikimedia URL" in {
      val img = mkImage().copy(url = Some("https://example.com/photo.jpg"))
      svc.wikiThumbUrl(img, 640) must beNone
    }

    "return None when url is absent" in {
      svc.wikiThumbUrl(mkImage().copy(url = None), 640) must beNone
    }
  }

  // ── localFile ────────────────────────────────────────────────────────────

  "localFile" should {

    "mirror the wikimedia thumb URL path under localPath" in {
      val dir = mkTempDir()
      val svc = mkService(dir)
      val img = mkImage(filename = "Photo.jpg")
      val expected = new File(dir, "wikipedia/commons/thumb/a/ab/Photo.jpg/640px-Photo.jpg")
      svc.localFile(img, 640) === expected
    }

    "be consistent with wikiThumbUrl" in {
      val dir = mkTempDir()
      val svc = mkService(dir)
      val img = mkImage(filename = "Photo.jpg")
      val thumbUrl = svc.wikiThumbUrl(img, 333).get
      // '/'-separated on every OS, to compare with the URL path
      val localPath = svc.localFile(img, 333).getAbsolutePath.replace(File.separatorChar, '/')
      // local path is localDir + path portion of the thumb URL
      localPath must endWith(thumbUrl.stripPrefix(NoWikimedia))
    }
  }

  // ── allSizesCached ────────────────────────────────────────────────────────

  // For a 400×300 image, the 375 and 500 tall sizes and the 450×375 and 600×500 boxes all
  // produce px=400=image.width (no file needed). The exact needed widths are computed via
  // Global.thumbnailWidths to avoid floating-point discrepancies from hand-rolled arithmetic.
  "allSizesCached" should {

    val SW = 400; val SH = 300
    def smallImg = mkImage(filename = "Photo.jpg", w = SW, h = SH)

    // Widths that require local files (px strictly < image.width)
    val neededWidths = Global.thumbnailWidths(SW, SH).filter(_ < SW)

    "return false when no files are present" in {
      val dir = mkTempDir()
      val svc = mkService(dir)
      svc.allSizesCached(smallImg) must beFalse
    }

    "return true when all needed files exist" in {
      val dir = mkTempDir()
      val svc = mkService(dir)
      val img = smallImg
      neededWidths.foreach { px =>
        val f = svc.localFile(img, px)
        f.getParentFile.mkdirs()
        f.createNewFile()
      }
      Await.result(svc.initRegistry(), 10.seconds)
      svc.allSizesCached(img) must beTrue
    }

    "return false when only some files are present" in {
      val dir = mkTempDir()
      val svc = mkService(dir)
      val img = smallImg
      // Create only the first two required files
      neededWidths.take(2).foreach { px =>
        val f = svc.localFile(img, px)
        f.getParentFile.mkdirs()
        f.createNewFile()
      }
      Await.result(svc.initRegistry(), 10.seconds)
      svc.allSizesCached(img) must beFalse
    }

    "treat sizes where px >= image.width as cached without any file" in {
      // Sizes that produce px=400=image.width for a 400×300 image count as cached
      // regardless of filesystem, so only the 4 smaller files matter.
      val dir = mkTempDir()
      val svc = mkService(dir)
      val img = smallImg
      neededWidths.foreach { px =>
        val f = svc.localFile(img, px)
        f.getParentFile.mkdirs()
        f.createNewFile()
      }
      Await.result(svc.initRegistry(), 10.seconds)
      // No files for px=400 (heights 375+) – allSizesCached must still be true
      svc.localFile(img, 400).exists() must beFalse
      svc.allSizesCached(img) must beTrue
    }
  }

  // ── scale ─────────────────────────────────────────────────────────────────

  "scale" should {

    val svc = mkService(mkTempDir())

    "produce exactly the requested width" in {
      val out = svc.scale(new BufferedImage(800, 600, BufferedImage.TYPE_INT_RGB), 400)
      out.getWidth === 400
    }

    "preserve aspect ratio" in {
      val out = svc.scale(new BufferedImage(800, 600, BufferedImage.TYPE_INT_RGB), 400)
      out.getHeight === 300
    }

    "produce a valid JPEG-writable image (TYPE_INT_RGB, not ARGB)" in {
      val out = svc.scale(new BufferedImage(200, 150, BufferedImage.TYPE_INT_RGB), 100)
      val baos = new ByteArrayOutputStream()
      ImageIO.write(out, "JPEG", baos) must beTrue
      baos.size() must be_>(0)
    }
  }

  // ── saveResized ───────────────────────────────────────────────────────────

  "saveResized" should {

    val W = 4000; val H = 3000
    def largeImg = mkImage(filename = "Photo.jpg", w = W, h = H)
    def sourceImg = new BufferedImage(2200, 1650, BufferedImage.TYPE_INT_RGB)

    // Compute expected widths the same way the service does, avoiding hand-rolled
    // floating-point arithmetic that can disagree with ImageUtil.resizeTo.
    val allWidths = Global.thumbnailWidths(W, H).filter(_ < W)

    "create files for all sizes where px < image.width" in {
      val dir = mkTempDir()
      val svc = mkService(dir)
      val img = largeImg
      Await.result(svc.saveResized(img, sourceImg, sourcePx = 2200).written, 30.seconds)
      val missing = allWidths.filterNot(px => svc.localFile(img, px).exists())
      missing must beEmpty
    }

    "write valid JPEGs with correct pixel dimensions" in {
      val dir = mkTempDir()
      val svc = mkService(dir)
      val img = largeImg
      Await.result(svc.saveResized(img, sourceImg, sourcePx = 2200).written, 30.seconds)

      // Use height=250 as a stable test case; compute expected width exactly as the service does
      val px250 = ImageUtil.resizeTo(W, H, 250)
      val file = svc.localFile(img, px250)
      val expectedHeight = (1650.0 * px250 / 2200).toInt
      val read = ImageIO.read(file)
      read.getWidth === px250
      read.getHeight === expectedHeight
    }

    "not overwrite an existing file on a second call" in {
      val dir = mkTempDir()
      val tasks = new TrackingEc
      val svc = mkService(dir, on = tasks)
      val img = largeImg
      svc.saveResized(img, sourceImg, sourcePx = 2200)
      val file = svc.localFile(img, 333)
      awaitFiles(file)
      tasks.idle() must beTrue

      val modifiedAt = file.lastModified()
      svc.saveResized(img, sourceImg, sourcePx = 2200)
      // Registry prevents re-write: once the service's background work is done, mtime unchanged.
      tasks.idle() must beTrue

      file.lastModified() === modifiedAt
    }

    "not create files for sizes where px >= image.width" in {
      val dir = mkTempDir()
      val svc = mkService(dir)
      val img = mkImage(filename = "Photo.jpg", w = 400, h = 300) // small image

      svc.saveResized(img, new BufferedImage(400, 300, BufferedImage.TYPE_INT_RGB), sourcePx = 400)
      // The smaller sizes ARE created. They are written in the background, so wait (bounded) for
      // every one of them, not only the first, before asserting.
      awaitFiles(Seq(150, 225, 300, 333).map(svc.localFile(img, _)): _*)

      // For 400×300, the 375 and 500 tall sizes and wider boxes produce px=400=image.width → no file
      svc.localFile(img, 400).exists() must beFalse
    }

    "not create files for sizes larger than sourcePx" in {
      val dir = mkTempDir()
      val svc = mkService(dir)
      val img = largeImg

      // Download only a 500px source (covers heights 120–375 but not 500 and above)
      svc.saveResized(img, new BufferedImage(500, 375, BufferedImage.TYPE_INT_RGB), sourcePx = 500)
      // 333px < sourcePx and 500px = sourcePx → files ARE created; both are written in the
      // background, so wait (bounded) for both before asserting.
      awaitFiles(svc.localFile(img, 333), svc.localFile(img, 500))

      // 666px > sourcePx=500 → no file
      svc.localFile(img, 666).exists() must beFalse
      svc.localFile(img, 1466).exists() must beFalse
      svc.localFile(img, 2200).exists() must beFalse
    }
  }

  // ── downloadWithRetry ──────────────────────────────────────────────────────

  "downloadWithRetry" should {

    val okBytes = jpegBytes()

    "return bytes on an immediate 200" in {
      withServer(_ => HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, okBytes))) { port =>
        val result = Await.result(
          mkService(mkTempDir(), serverPort = Some(port)).downloadWithRetry(s"http://localhost:$port/img", attempt = 1),
          10.seconds
        )
        result must beSome
        result.get.length === okBytes.length
      }
    }

    "retry after a 429 and succeed on the next attempt" in {
      withServer { n =>
        if (n == 1)
          HttpResponse(StatusCodes.TooManyRequests, headers = List(RawHeader("Retry-After", "0")))
        else
          HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, okBytes))
      } { port =>
        val result = Await.result(
          mkService(mkTempDir(), serverPort = Some(port)).downloadWithRetry(s"http://localhost:$port/img", attempt = 1),
          10.seconds
        )
        result must beSome
      }
    }

    "make exactly maxAttempts requests before giving up on repeated 429" in {
      val requestsSeen = new AtomicInteger(0)
      withServer { n =>
        requestsSeen.set(n)
        HttpResponse(StatusCodes.TooManyRequests, headers = List(RawHeader("Retry-After", "0")))
      } { port =>
        val result = Await.result(
          mkService(mkTempDir(), maxAttempts = 3, serverPort = Some(port)).downloadWithRetry(
            s"http://localhost:$port/img", attempt = 1),
          10.seconds
        )
        result must beNone
        requestsSeen.get() === 3
      }
    }

    "return None on a non-200/non-429/non-404 status without retrying" in {
      val requestsSeen = new AtomicInteger(0)
      withServer { n =>
        requestsSeen.set(n)
        HttpResponse(StatusCodes.InternalServerError)
      } { port =>
        val result = Await.result(
          mkService(mkTempDir(), serverPort = Some(port)).downloadWithRetry(s"http://localhost:$port/img", attempt = 1),
          10.seconds
        )
        result must beNone
        requestsSeen.get() === 1
      }
    }

    "fail with ThumbnailNotFound on a 404, without retrying" in {
      val requestsSeen = new AtomicInteger(0)
      withServer { n =>
        requestsSeen.set(n)
        HttpResponse(StatusCodes.NotFound)
      } { port =>
        Await.result(
          mkService(mkTempDir(), serverPort = Some(port)).downloadWithRetry(s"http://localhost:$port/img", attempt = 1),
          10.seconds
        ) must throwA[ThumbnailNotFound]
        requestsSeen.get() === 1
      }
    }

    "download a response larger than the default 16 MB Pekko HTTP limit" in {
      // Pekko HTTP's parser wraps the response entity with withSizeLimit(max-content-length).
      // Simulate that: create a 16 MB + 1 byte entity pre-limited to 16 MB.
      val largeBytes = Array.fill(16 * 1024 * 1024 + 1)(42.toByte)
      val limitedEntity = HttpEntity(ContentTypes.`application/octet-stream`, ByteString(largeBytes))

      val result = Await.result(
        limitedEntity.withSizeLimit(Long.MaxValue).toStrict(10.seconds),
        15.seconds
      )
      result.data.length === largeBytes.length
    }

    "propagate a connection-refused failure as a failed Future" in {
      // Bind then immediately unbind to get a port nothing listens on
      val port = {
        val b = Await.result(Http().newServerAt("127.0.0.1", 0).bindSync(_ => HttpResponse()), 5.seconds)
        val p = b.localAddress.getPort
        Await.result(b.unbind(), 5.seconds)
        p
      }
      Await.result(
        mkService(mkTempDir(), serverPort = Some(port))
          .downloadWithRetry(s"http://localhost:$port/img", attempt = 1)
          .failed,
        10.seconds
      ) must beAnInstanceOf[Exception]
    }
  }

  // ── outbound hosts (P9) ───────────────────────────────────────────────────

  "a fetch" should {

    val okBytes = jpegBytes()
    def ok = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, okBytes))

    "be made only from the configured Wikimedia host: another host, scheme, port or a userinfo trick is refused unsent" in {
      val foreignRequests = new AtomicInteger(0)
      withServer { n => foreignRequests.set(n); ok } { foreign =>
        withServer(_ => ok) { wikimedia =>
          val svc = mkService(mkTempDir(), serverPort = Some(wikimedia))
          svc.fetchable(s"http://localhost:$wikimedia/wikipedia/commons/a/ab/X.jpg") must beTrue
          forall(Seq(
            s"http://localhost:$foreign/img",
            s"http://127.0.0.1:$foreign/img",
            s"https://localhost:$wikimedia/img",
            s"http://localhost:$wikimedia@127.0.0.1:$foreign/img",
            s"//localhost:$wikimedia/img",
            "file:///etc/passwd"
          )) { url =>
            svc.fetchable(url) must beFalse
            Await.result(svc.downloadWithRetry(url, attempt = 1).failed, 10.seconds) must
              beAnInstanceOf[IllegalArgumentException]
          }
          foreignRequests.get === 0
        }
      }
    }

    "not follow a redirect to another host" in {
      val foreignRequests = new AtomicInteger(0)
      withServer { n => foreignRequests.set(n); ok } { foreign =>
        withServer(_ =>
          HttpResponse(StatusCodes.Found,
            headers = List(headers.Location(s"http://localhost:$foreign/img")))) { wikimedia =>
          val svc = mkService(mkTempDir(), serverPort = Some(wikimedia))
          Await.result(svc.downloadWithRetry(s"http://localhost:$wikimedia/img", attempt = 1), 10.seconds) must beNone
          foreignRequests.get === 0
        }
      }
    }

    "refuse an original file stored with a url not on Wikimedia's upload host, unsent" in {
      val foreignRequests = new AtomicInteger(0)
      withServer { n => foreignRequests.set(n); ok } { foreign =>
        withServer(_ => ok) { wikimedia =>
          val svc = mkService(mkTempDir(), serverPort = Some(wikimedia))
          // narrower than every thumbnail box: the original itself is what would be fetched
          forall(Seq(
            s"http://localhost:$foreign/wikipedia/commons/a/ab/Small.jpg",
            s"http://localhost:$foreign/x?//upload.wikimedia.org/wikipedia/commons/a/ab/Small.jpg"
          )) { url =>
            val small = Image(pageId = 7, title = "File:Small.jpg", url = Some(url), width = 100, height = 75)
            Await.result(svc.fetchAndCacheAll(small, 100).failed, 10.seconds).getMessage must
              contain("No cacheable URL")
          }
          foreignRequests.get === 0
        }
      }
    }

    "fetch a protocol-relative Commons url's original from the configured host, as https's" in {
      val requests = new AtomicInteger(0)
      withServer { n => requests.set(n); ok } { wikimedia =>
        val svc = mkService(mkTempDir(), serverPort = Some(wikimedia))
        val small = Image(pageId = 8, title = "File:Small.jpg",
          url = Some("//upload.wikimedia.org/wikipedia/commons/a/ab/Small.jpg"), width = 100, height = 75)
        Await.result(svc.fetchAndCacheAll(small, 100), 10.seconds) must not(beEmpty)
        requests.get === 1
      }
    }

    "take only Commons urls on Wikimedia's upload host as Commons files" in {
      import services.imports.CommonsFileCheck.isCommonsUrl
      isCommonsUrl("https://upload.wikimedia.org/wikipedia/commons/a/ab/X.jpg") must beTrue
      isCommonsUrl("//upload.wikimedia.org/wikipedia/commons/a/ab/X.jpg") must beTrue
      isCommonsUrl("https://evil.example/x?//upload.wikimedia.org/wikipedia/commons/a/ab/X.jpg") must beFalse
      isCommonsUrl("https://upload.wikimedia.org.evil.example/wikipedia/commons/a/ab/X.jpg") must beFalse
      isCommonsUrl("https://upload.wikimedia.org/wikipedia/uk/a/ab/X.jpg") must beFalse
    }
  }

  // ── retryDelay ────────────────────────────────────────────────────────────

  "retryDelay" should {

    val svc = mkService(mkTempDir())

    // attempt=1 → base=2s, jitter=Random.nextInt(max(1, 2/3))=Random.nextInt(1)=0 → exactly 2s
    "return 2 seconds for attempt 1 with no Retry-After header" in {
      svc.retryDelay(Nil, attempt = 1) === 2.seconds
    }

    // attempt=2 → base=4s, jitter=Random.nextInt(max(1, 4/3=1))=Random.nextInt(1)=0 → exactly 4s
    "return 4 seconds for attempt 2 with no Retry-After header" in {
      svc.retryDelay(Nil, attempt = 2) === 4.seconds
    }

    // attempt=20 → base capped at 300s, jitter 0..99 → range [300s, 399s]
    "cap base delay at 300 seconds for large attempt numbers" in {
      val delay = svc.retryDelay(Nil, attempt = 20)
      delay must be_>=(300.seconds)
      delay must be_<=(399.seconds)
    }

    // Retry-After=10 → base=10, jitter=Random.nextInt(max(1, 10/3=3))=0..2 → range [10s, 12s]
    "use Retry-After header value when present" in {
      val delay = svc.retryDelay(List(RawHeader("Retry-After", "10")), attempt = 1)
      delay must be_>=(10.seconds)
      delay must be_<=(12.seconds)
    }

    "fall back to exponential backoff when Retry-After is non-numeric" in {
      val delay = svc.retryDelay(List(RawHeader("Retry-After", "Wed, 01 Jan 2025 00:00:00 GMT")), attempt = 1)
      delay === 2.seconds
    }
  }

  // ── startDownloadForRound ─────────────────────────────────────────────────

  "startDownloadForRound" should {

    "report progress keyed by roundId, separate from contest progress" in {
      val tmpDir = Files.createTempDirectory("round-cache-test").toFile
      // a round with no files, not the database's round 7
      val svc = new LocalImageCacheService(mkConfig(tmpDir), system) {
        override private[services] def roundDownload(contestId: Long, roundId: Long) = Download(Nil, ThumbSizes.Legacy)
      }
      Await.result(svc.unusedSizesCleanedUp, 30.seconds)

      svc.startDownloadForRound(contestId = 99L, roundId = 7L)

      val roundProg = svc.progressForRound(7L)
      val contestProg = svc.progress(99L)

      roundProg.running must beFalse // nothing in round, completes instantly
      contestProg.running must beFalse // contest progress not touched

      tmpDir.delete()
      ok
    }

    "not start a second download for the same round while one is running" in {
      val tmpDir = Files.createTempDirectory("round-cache-guard").toFile
      val svc = mkService(tmpDir)

      // Simulate an in-progress download by directly marking the round as running.
      svc.roundProgressMap.put(8L, CacheProgress(0, 42, 0, running = true))

      // Second call must detect running=true and be a no-op (no reset to total=0).
      svc.startDownloadForRound(contestId = 1L, roundId = 8L)

      svc.progressForRound(8L).total mustEqual 42
      svc.progressForRound(8L).running must beTrue

      tmpDir.delete()
      ok
    }
  }

  "startDownload" should {

    "stop running, as failed, when the image query throws" in {
      val tmpDir = Files.createTempDirectory("contest-cache-query").toFile
      val svc = new LocalImageCacheService(mkConfig(tmpDir), system) {
        override private[services] def contestDownload(contestId: Long) = throw new IllegalStateException("no db")
      }

      svc.startDownload(contestId = 5L)

      svc.progress(5L).running must beFalse
      svc.progress(5L).failed must beTrue
      tmpDir.delete()
      ok
    }

    "stop running, as failed, when the download itself fails" in {
      val tmpDir = Files.createTempDirectory("contest-cache-fail").toFile
      val svc = mkService(tmpDir)
      svc.progressMap.put(6L, CacheProgress(0, 0, 0, running = true))

      // a null image fails the scan before the stream starts
      Await.result(svc.runDownload(6L, Seq(null)), 30.seconds)

      svc.progress(6L).running must beFalse
      svc.progress(6L).failed must beTrue
      tmpDir.delete()
      ok
    }

    "stay stopped when a download in flight finishes after the stream failed" in {
      val tmpDir = Files.createTempDirectory("contest-cache-late").toFile
      val slow = Promise[Unit]()
      val tasks = new TrackingEc
      val svc = new LocalImageCacheService(mkConfig(tmpDir), system)(tasks) {
        override private[services] def downloadAndResize(image: Image, sizes: ThumbSizes) =
          if (image.pageId == 1L) slow.future else throw new IllegalStateException("fails the stream")
      }

      // the first is in flight when the second fails the stream
      Await.result(svc.runDownload(7L, Seq(mkImage(1, filename = "Slow.jpg"), mkImage(2, filename = "Fails.jpg"))),
        30.seconds)
      svc.progress(7L).running must beFalse
      slow.success(())
      tasks.idle() must beTrue // its late progress update has run

      svc.progress(7L).running must beFalse
      svc.progress(7L).failed must beTrue
      svc.progress(7L).done === 0
      tmpDir.delete()
      ok
    }

    "not overwrite a newer run's progress with a late update" in {
      val tmpDir = Files.createTempDirectory("contest-cache-newer").toFile
      val slow = Promise[Unit]()
      val svc = new LocalImageCacheService(mkConfig(tmpDir), system) {
        override private[services] def downloadAndResize(image: Image, sizes: ThumbSizes) = slow.future
      }

      val run = svc.runDownload(8L, Seq(mkImage(1, filename = "Slow.jpg")))
      val deadline = System.currentTimeMillis() + 5000L
      while (!svc.progress(8L).running && System.currentTimeMillis() < deadline) Thread.sleep(20)
      // a newer run's start, as startDownload writes it
      val newer = CacheProgress(0, 42, 0, running = true)
      svc.progressMap.put(8L, newer)
      slow.success(())
      Await.result(run, 30.seconds)

      svc.progress(8L) === newer
      tmpDir.delete()
      ok
    }
  }

  // ── a run's cached count ─────────────────────────────────────────────────

  "a finished run" should {

    // 400×300: only the widths below 400 need files ("allSizesCached")
    def smallImg(id: Long) = mkImage(id, w = 400, h = 300, filename = s"Cached_$id.jpg")
    def neededWidths = Global.thumbnailWidths(400, 300).filter(_ < 400)

    /** A service whose contest 1 and round 2 have `images`, those in `cached` cached, and
      * whose downloads succeed without Wikimedia.
      */
    def withImages(images: Seq[Image], cached: Seq[Image])(body: LocalImageCacheService => Unit) = {
      val dir = Files.createTempDirectory("cache-counts").toFile
      val svc = new LocalImageCacheService(mkConfig(dir), system) {
        override private[services] def contestDownload(contestId: Long) = Download(images, ThumbSizes.Legacy)
        override private[services] def roundDownload(contestId: Long, roundId: Long) =
          Download(images, ThumbSizes.Legacy)
        override private[services] def downloadAndResize(image: Image, sizes: ThumbSizes) = Future.unit
      }
      Await.result(svc.unusedSizesCleanedUp, 30.seconds)
      for (img <- cached; px <- neededWidths) {
        val f = svc.localFile(img, px)
        f.getParentFile.mkdirs()
        f.createNewFile()
      }
      Await.result(svc.initRegistry(), 10.seconds)
      try body(svc)
      finally {
        val paths = Files.walk(dir.toPath)
        try paths.iterator().asScala.toSeq.reverse.foreach(p => Files.deleteIfExists(p))
        finally paths.close()
      }
    }

    def finished(progress: => CacheProgress): CacheProgress = {
      val deadline = System.currentTimeMillis() + 10000L
      while ((progress.running || progress.startedAtMs == 0L) && System.currentTimeMillis() < deadline)
        Thread.sleep(20)
      progress
    }

    "count the images already cached when all are: nothing to download" in {
      val images = (1L to 3L).map(smallImg)
      withImages(images, cached = images) { svc =>
        svc.startDownload(1L)
        val p = finished(svc.progress(1L))
        (p.running, p.failed, p.done, p.total, p.cached) === ((false, false, 0, 0, 3))
        p.startedAtMs must beGreaterThan(0L)
      }
      ok
    }

    "tell no images from all cached: 0 to download, 0 cached" in {
      withImages(Nil, cached = Nil) { svc =>
        svc.startDownload(1L)
        val p = finished(svc.progress(1L))
        (p.running, p.failed, p.done, p.total, p.cached) === ((false, false, 0, 0, 0))
        p.startedAtMs must beGreaterThan(0L)
      }
      ok
    }

    "count those downloaded and those cached before apart" in {
      val images = (1L to 3L).map(smallImg)
      withImages(images, cached = images.take(2)) { svc =>
        svc.startDownload(1L)
        val p = finished(svc.progress(1L))
        (p.running, p.failed, p.done, p.total, p.cached) === ((false, false, 1, 1, 2))
      }
      ok
    }

    "count a round's cached images, and its no images, the same way" in {
      val images = (1L to 2L).map(smallImg)
      withImages(images, cached = images) { svc =>
        svc.startDownloadForRound(contestId = 1L, roundId = 2L)
        val p = finished(svc.progressForRound(2L))
        (p.running, p.failed, p.done, p.total, p.cached) === ((false, false, 0, 0, 2))
        svc.progress(1L).startedAtMs === 0L // the contest's own progress is untouched
      }
      withImages(images, cached = images.take(1)) { svc =>
        svc.startDownloadForRound(contestId = 1L, roundId = 2L)
        val p = finished(svc.progressForRound(2L))
        (p.running, p.failed, p.done, p.total, p.cached) === ((false, false, 1, 1, 1))
      }
      withImages(Nil, cached = Nil) { svc =>
        svc.startDownloadForRound(contestId = 1L, roundId = 2L)
        val p = finished(svc.progressForRound(2L))
        (p.running, p.failed, p.done, p.total, p.cached) === ((false, false, 0, 0, 0))
        p.startedAtMs must beGreaterThan(0L)
      }
      ok
    }
  }

  // ── registry ─────────────────────────────────────────────────────────────

  "registry" should {

    val SW = 4000; val SH = 3000
    val neededWidths = Global.thumbnailWidths(SW, SH).filter(_ < SW)

    "be empty before any files are saved" in {
      val tmpDir = Files.createTempDirectory("registry-test").toFile
      val svc = mkService(tmpDir)
      Await.result(svc.initRegistry(), 10.seconds)
      svc.registrySize mustEqual 0
      tmpDir.delete()
      ok
    }

    "contain a file after saveResized writes it" in {
      val tmpDir = Files.createTempDirectory("registry-save").toFile
      val svc = mkService(tmpDir)
      val img = mkImage()
      val src = ImageIO.read(new ByteArrayInputStream(jpegBytes(800, 600)))

      Await.result(svc.saveResized(img, src, 800).written, 30.seconds)

      val expectedFile = svc.localFile(img, neededWidths.head)
      svc.registryContains(expectedFile) must beTrue // as cached, its write done
      expectedFile.exists() must beTrue
      tmpDir.delete()
      ok
    }

    "be populated by initRegistry from existing files on disk" in {
      val tmpDir = Files.createTempDirectory("registry-init").toFile
      val svc1 = mkService(tmpDir)
      val img = mkImage()
      val src = ImageIO.read(new ByteArrayInputStream(jpegBytes(800, 600)))
      svc1.saveResized(img, src, 800)
      // every size, not just the first: a write still in flight would race svc2's walk
      awaitFiles(neededWidths.filter(_ <= 800).map(svc1.localFile(img, _)): _*)

      val svc2 = mkService(tmpDir)
      Await.result(svc2.initRegistry(), 10.seconds)

      val expectedFile = svc2.localFile(img, neededWidths.head)
      svc2.registryContains(expectedFile) must beTrue
      tmpDir.delete()
      ok
    }

    "delete stale .tmp- files and not register them during initRegistry" in {
      val tmpDir = Files.createTempDirectory("registry-stale-tmp").toFile
      val svc = mkService(tmpDir)

      // Simulate a stale temp file left by a prior JVM crash
      val staleDir = new File(tmpDir, "wikipedia/commons/thumb/a/ab/Photo.jpg")
      staleDir.mkdirs()
      val staleFile = new File(staleDir, ".tmp-crashed-1234.jpg")
      staleFile.createNewFile()

      Await.result(svc.initRegistry(), 10.seconds)

      staleFile.exists() must beFalse // file was deleted
      svc.registryContains(staleFile) must beFalse // not in registry
      svc.registrySize mustEqual 0 // nothing else registered

      tmpDir.delete()
      ok
    }

    "not register the sizes marker" in {
      val tmpDir = Files.createTempDirectory("registry-marker").toFile
      val svc = mkService(tmpDir)
      Await.result(svc.unusedSizesCleanedUp, 10.seconds)
      new File(tmpDir, svc.SizesMarker).exists() must beTrue

      val restarted = mkService(tmpDir)
      Await.result(restarted.initRegistry(), 10.seconds)
      restarted.registrySize mustEqual 0
      tmpDir.delete()
      ok
    }
  }

  // ── cleanUpUnusedSizes ───────────────────────────────────────────────────

  "the cleanup of sizes no longer cached" should {

    val wide = mkImage(filename = "Wide.jpg") // 4000×3000
    val tall = mkImage(id = 2, w = 1000, h = 4000, filename = "Tall.jpg")

    // Paths come from a service of another directory: one of `dir` would clean it up
    // before the files are written.
    val pathsDir = mkTempDir()
    val paths = mkService(pathsDir)

    def writeTo(dir: File, img: Image, px: Int): File = {
      val f = new File(dir, paths.localFile(img, px).getAbsolutePath.stripPrefix(pathsDir.getAbsolutePath))
      f.getParentFile.mkdirs()
      ImageIO.write(new BufferedImage(px, img.height * px / img.width, BufferedImage.TYPE_INT_RGB), "JPEG", f)
      f
    }

    /** A service started on `dir`, once its cleanup is done. */
    def start(dir: File): LocalImageCacheService = {
      val svc = mkService(dir)
      Await.result(svc.unusedSizesCleanedUp, 30.seconds)
      svc
    }

    def marker(dir: File): File = new File(dir, paths.SizesMarker)

    "delete them at the first start, keep the others, and write the marker" in {
      val tmpDir = mkTempDir()
      def write(img: Image, px: Int): File = writeTo(tmpDir, img, px)
      val kept = Seq(
        write(wide, 150), // 150×120 box
        write(wide, 333), // 250 tall
        write(wide, 600), // 600×500 box
        write(wide, 666), // 500 tall
        write(tall, 30), // 120 tall, which is the 150×120 box
        write(tall, 125) // 500 tall
      )
      val deleted = Seq(
        write(wide, 160), // 120 tall
        write(wide, 320), // 240 tall
        write(wide, 1466), // 1100 tall: the large view
        write(tall, 275) // 1100 tall: narrower than a wide image's gallery sizes
      )
      // Only a large size left of an image
      val onlyLarge = write(mkImage(id = 3, filename = "Only.jpg"), 1466)

      val svc = start(tmpDir)

      kept.forall(f => f.exists() && svc.registryContains(f)) must beTrue
      (deleted :+ onlyLarge).exists(_.exists()) must beFalse
      svc.registrySize mustEqual kept.size
      new String(Files.readAllBytes(marker(tmpDir).toPath), "UTF-8") mustEqual svc.cachedSizes
    }

    "not run again once the marker names the sizes cached" in {
      val tmpDir = mkTempDir()
      start(tmpDir)
      marker(tmpDir).exists() must beTrue

      val planted = writeTo(tmpDir, wide, 160) // 120 tall
      start(tmpDir)
      planted.exists() must beTrue
    }

    "run again when the marker names other sizes" in {
      val tmpDir = mkTempDir()
      Files.write(marker(tmpDir).toPath, "*x120 150x120".getBytes("UTF-8"))
      val planted = writeTo(tmpDir, wide, 160)
      val kept = writeTo(tmpDir, wide, 666)

      val svc = start(tmpDir)
      planted.exists() must beFalse
      kept.exists() must beTrue
      new String(Files.readAllBytes(marker(tmpDir).toPath), "UTF-8") mustEqual svc.cachedSizes
    }

    "delete a panorama's sizes wider than Wikimedia's widest once the cap is named, and keep the others" in {
      val tmpDir = mkTempDir()
      // the marker of before the cap
      Files.write(marker(tmpDir).toPath,
        "*x250 300x250 150x120 *x375 450x375 225x180 *x500 600x500 300x240".getBytes("UTF-8"))
      val panorama = mkImage(id = 4, w = 10000, h = 1000, filename = "Panorama.jpg")
      val narrower = mkImage(id = 5, w = 7700, h = 1000, filename = "Narrower_panorama.jpg")
      val wider = Seq(
        writeTo(tmpDir, panorama, 5000), // 500 tall, before the cap
        writeTo(tmpDir, narrower, 3850) // 500 tall: within rounding of 3840, but wider
      )
      val kept = Seq(
        writeTo(tmpDir, panorama, 3750), // 375 tall
        writeTo(tmpDir, narrower, 2887) // 375 tall
      )

      val svc = start(tmpDir)
      wider.exists(_.exists()) must beFalse
      kept.forall(_.exists()) must beTrue
      new String(Files.readAllBytes(marker(tmpDir).toPath), "UTF-8") mustEqual
        "*x250 300x250 150x120 *x375 450x375 225x180 *x500 600x500 300x240 max3840"
    }

    "name the boxes the views fit thumbnails into" in {
      paths.cachedSizes mustEqual "*x250 300x250 150x120 *x375 450x375 225x180 *x500 600x500 300x240 max3840"
    }
  }

  // ── fetchAndCacheAll / fileIfCached ──────────────────────────────────────

  for {
    encoding <- Seq("lossy", "lossless")
    width <- Seq(4000, 960) // a Commons thumbnail, or the original WebP itself
  } {
    s"WebP thumbnails ($encoding, width $width)" should {
      val img = mkImage(w = width, h = width * 3 / 4, filename = s"Photo-$encoding.webp")
      val widths = Global.thumbnailWidths(img.width, img.height).filter(_ < img.width)
      val stream = getClass.getResourceAsStream(s"/images/thumbnail-$encoding.webp")
      val webp = try stream.readAllBytes()
      finally stream.close()

      s"resize and cache a requested $encoding WebP of width $width" in {
        withServer(_ => HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, webp))) { port =>
          val svc = mkService(mkTempDir(), serverPort = Some(port))
          val bytes = Await.result(svc.fetchAndCacheAll(img, widths.head), 30.seconds)
          LocalImageCacheService.contentType(bytes) mustEqual "image/jpeg"
          val decoded = ImageIO.read(new ByteArrayInputStream(bytes))
          decoded.getWidth mustEqual widths.head
          decoded.getHeight mustEqual widths.head * 3 / 4
          awaitFiles(widths.map(svc.localFile(img, _)): _*)
          forall(widths) { px => ImageIO.read(svc.localFile(img, px)).getWidth mustEqual px }
        }
      }

      s"cache a $encoding WebP of width $width in the download job" in {
        withServer(_ => HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, webp))) { port =>
          val svc = mkService(mkTempDir(), serverPort = Some(port))
          Await.result(svc.runDownload(1L, Seq(img)), 30.seconds)
          svc.progress(1L).errors mustEqual 0
          awaitFiles(widths.map(svc.localFile(img, _)): _*)
          svc.allSizesCached(img) must beTrue
          forall(widths) { px => ImageIO.read(svc.localFile(img, px)).getWidth mustEqual px }
        }
      }
    }
  }

  "fetchAndCacheAll" should {

    val SW = 4000; val SH = 3000
    val neededWidths = Global.thumbnailWidths(SW, SH).filter(_ < SW)

    "return JPEG bytes for the requested px" in {
      val tmpDir = Files.createTempDirectory("fetch-bytes").toFile
      val img = mkImage()

      withServer(_ =>
        HttpResponse(entity = HttpEntity(
          ContentTypes.`application/octet-stream`, ByteString(jpegBytes(800, 600))
        ))) { port =>
        val svc = mkService(tmpDir, serverPort = Some(port))
        val px = neededWidths.head
        val bytes = Await.result(svc.fetchAndCacheAll(img, px), 30.seconds)

        bytes must not be empty
        ImageIO.read(new ByteArrayInputStream(bytes)) must not(beNull)
      }

      tmpDir.delete()
      ok
    }

    "add all target sizes to the registry after fetching" in {
      val tmpDir = Files.createTempDirectory("fetch-registry").toFile
      val img = mkImage()

      withServer(_ =>
        HttpResponse(entity = HttpEntity(
          ContentTypes.`application/octet-stream`, ByteString(jpegBytes(800, 600))
        ))) { port =>
        val svc = mkService(tmpDir, serverPort = Some(port))
        val px = neededWidths.head
        Await.result(svc.fetchAndCacheAll(img, px), 30.seconds)
        awaitFiles(neededWidths.map(w => svc.localFile(img, w)): _*)
        neededWidths.foreach { w =>
          svc.registryContains(svc.localFile(img, w)) must beTrue
        }
      }

      tmpDir.delete()
      ok
    }

    "skip saving sizes already in registry" in {
      val tmpDir = Files.createTempDirectory("fetch-skip").toFile
      val img = mkImage()
      val src = ImageIO.read(new ByteArrayInputStream(jpegBytes(800, 600)))

      withServer(_ =>
        HttpResponse(entity = HttpEntity(
          ContentTypes.`application/octet-stream`, ByteString(jpegBytes(800, 600))
        ))) { port =>
        val svc = mkService(tmpDir, serverPort = Some(port))
        svc.saveResized(img, src, 800) // pre-cache all sizes into registry

        val bytes = Await.result(svc.fetchAndCacheAll(img, neededWidths.head), 30.seconds)
        bytes must not be empty
      }

      tmpDir.delete()
      ok
    }

    "return JPEG bytes for fileIfCached when file is in registry" in {
      val tmpDir = Files.createTempDirectory("file-if-cached").toFile
      val svc = mkService(tmpDir)
      val img = mkImage()
      val src = ImageIO.read(new ByteArrayInputStream(jpegBytes(800, 600)))
      Await.result(svc.saveResized(img, src, 800).written, 30.seconds)
      val px = neededWidths.head
      val file = svc.fileIfCached(img, px)
      file must beSome
      file.get.exists() must beTrue

      tmpDir.delete()
      ok
    }

    "return None from fileIfCached when file is not cached" in {
      val tmpDir = Files.createTempDirectory("file-not-cached").toFile
      val svc = mkService(tmpDir)
      val img = mkImage()

      svc.fileIfCached(img, neededWidths.head) must beNone

      tmpDir.delete()
      ok
    }

    "re-cache a file that is in the registry but deleted from disk" in {
      val tmpDir = Files.createTempDirectory("stale-registry").toFile
      val img = mkImage()

      withServer(_ =>
        HttpResponse(entity = HttpEntity(
          ContentTypes.`application/octet-stream`, ByteString(jpegBytes(800, 600))
        ))) { port =>
        val svc = mkService(tmpDir, serverPort = Some(port))
        val px = neededWidths.head
        Await.result(svc.fetchAndCacheAll(img, px), 30.seconds)
        awaitFiles(svc.localFile(img, px))

        // Delete the file from disk while leaving the registry entry intact.
        svc.localFile(img, px).delete()
        svc.localFile(img, px).exists() must beFalse
        svc.fileIfCached(img, px) must beSome // still in registry

        // fetchAndCacheAll must heal the cache; saveResized re-writes the missing file.
        Await.result(svc.fetchAndCacheAll(img, px), 30.seconds)
        awaitFiles(svc.localFile(img, px))

        svc.localFile(img, px).exists() must beTrue
      }

      tmpDir.delete()
      ok
    }

    "use the full-image URL when sourcePx >= image.width (small image)" in {
      // A 100×75 image: no target size is narrower than the file, and the step for 100px
      // is 120 >= 100 (image.width), so the full-image URL branch fires.
      val tmpDir = Files.createTempDirectory("fetch-full-url").toFile
      val img = mkImage(w = 100, h = 75)

      withServer(_ =>
        HttpResponse(entity = HttpEntity(
          ContentTypes.`application/octet-stream`, ByteString(jpegBytes(100, 75))
        ))) { port =>
        val svc = mkService(tmpDir, serverPort = Some(port))
        val bytes = Await.result(svc.fetchAndCacheAll(img, 100), 30.seconds)

        bytes must not be empty
        ImageIO.read(new ByteArrayInputStream(bytes)) must not(beNull)
      }

      tmpDir.delete()
      ok
    }

    "fetch a large view size from its own thumbnail step, without caching anything" in {
      val tmpDir = Files.createTempDirectory("fetch-large").toFile
      val img = mkImage()
      val px = ImageUtil.resizeTo(SW, SH, 1100) // 1466, the large view's 1x
      val requested = new ConcurrentLinkedQueue[String]()
      val binding = Await.result(
        Http().newServerAt("127.0.0.1", 0).bindSync { req =>
          requested.add(req.uri.path.toString)
          asWikimedia(req)(
            HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, ByteString(jpegBytes(1920, 1440)))))
        },
        5.seconds
      )
      try {
        val tasks = new TrackingEc
        val svc = mkService(tmpDir, serverPort = Some(binding.localAddress.getPort), on = tasks)
        val bytes = Await.result(svc.fetchAndCacheAll(img, px), 30.seconds)

        ImageIO.read(new ByteArrayInputStream(bytes)).getWidth === px
        requested.asScala.toSeq === Seq("/wikipedia/commons/thumb/a/ab/Test_photo.jpg/1920px-Test_photo.jpg")
        tasks.idle() must beTrue // no write left to come
        svc.registrySize === 0
        Files.walk(tmpDir.toPath).iterator().asScala
          .count(p => Files.isRegularFile(p) && p.getFileName.toString != svc.SizesMarker) === 0
      } finally Await.result(binding.unbind(), 5.seconds)

      tmpDir.delete()
      ok
    }

    "pass a large view size that is one of Wikimedia's on as Wikimedia sent it, not decoded" in {
      val tmpDir = Files.createTempDirectory("fetch-large-step").toFile
      val sent = "\u0089PNG not decodable".getBytes("ISO-8859-1")
      val requested = new ConcurrentLinkedQueue[String]()
      val binding = Await.result(
        Http().newServerAt("127.0.0.1", 0).bindSync { req =>
          requested.add(req.uri.path.toString)
          asWikimedia(req)(HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, ByteString(sent))))
        },
        5.seconds
      )
      try {
        val svc = mkService(tmpDir, serverPort = Some(binding.localAddress.getPort))
        val bytes = Await.result(svc.fetchAndCacheAll(mkImage(), 1280), 30.seconds)

        bytes.toSeq === sent.toSeq
        LocalImageCacheService.contentType(bytes) === "image/png"
        requested.asScala.toSeq === Seq("/wikipedia/commons/thumb/a/ab/Test_photo.jpg/1280px-Test_photo.jpg")
        svc.registrySize === 0
      } finally Await.result(binding.unbind(), 5.seconds)

      tmpDir.delete()
      ok
    }

    "fetch a PDF's size as wide as the file from its thumbnail, not from the file" in {
      val tmpDir = Files.createTempDirectory("fetch-pdf").toFile
      val pdf = mkImage(w = 300, h = 400, filename = "Doc.pdf")
      val requested = new ConcurrentLinkedQueue[String]()
      val binding = Await.result(
        Http().newServerAt("127.0.0.1", 0).bindSync { req =>
          requested.add(req.uri.path.toString)
          asWikimedia(req)(
            HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, ByteString(jpegBytes(330, 440)))))
        },
        5.seconds
      )
      try {
        val svc = mkService(tmpDir, serverPort = Some(binding.localAddress.getPort))
        Await.result(svc.fetchAndCacheAll(pdf, 330), 30.seconds) must not be empty
        requested.asScala.toSeq === Seq("/wikipedia/commons/thumb/a/ab/Doc.pdf/page1-330px-Doc.pdf.jpg")
      } finally Await.result(binding.unbind(), 5.seconds)

      tmpDir.delete()
      ok
    }
  }

  "contentType" should {
    "tell a PNG, GIF and WebP from a JPEG by their first bytes" in {
      def bytes(s: String) = s.getBytes("ISO-8859-1")
      LocalImageCacheService.contentType(bytes("\u0089PNG\r\n")) === "image/png"
      LocalImageCacheService.contentType(bytes("GIF89a")) === "image/gif"
      LocalImageCacheService.contentType(bytes("RIFF\u0000\u0000\u0000\u0000WEBPVP8 ")) === "image/webp"
      LocalImageCacheService.contentType(jpegBytes(10, 10)) === "image/jpeg"
      LocalImageCacheService.contentType(Array.emptyByteArray) === "image/jpeg"
    }
  }

  "evict" should {
    "delete the image's cached sizes and forget them, and no other image's" in {
      val tmpDir = mkTempDir()
      val svc = mkService(tmpDir)
      val img = mkImage(filename = "Evicted.jpg")
      val other = mkImage(id = 2, filename = "Kept.jpg")
      Seq(img, other).foreach(i => svc.saveResized(i, new BufferedImage(1000, 750, BufferedImage.TYPE_INT_RGB), 1000))
      val widths = Global.thumbnailWidths(4000, 3000).filter(_ <= 1000)
      awaitFiles((widths.map(svc.localFile(img, _)) ++ widths.map(svc.localFile(other, _))): _*)

      svc.evict(img)

      widths.map(svc.localFile(img, _)).filter(_.exists()) must beEmpty
      widths.flatMap(svc.fileIfCached(img, _)) must beEmpty
      widths.flatMap(svc.fileIfCached(other, _)).filter(_.exists()).size === widths.size
    }
  }

  // ── the writes: a replaced file, failures, claims ───────────────────────

  "a write of a cached size" should {

    val W = 4000; val H = 3000
    // the widths cached for a 4000×3000 image, narrowest first
    val neededWidths = Global.thumbnailWidths(W, H).filter(_ < W)
    def rgb(w: Int) = new BufferedImage(w, w * 3 / 4, BufferedImage.TYPE_INT_RGB)
    // a 16-bit grey image, as a 16-bit grey PNG decodes: ImageIO has no JPEG writer for it
    def grey(w: Int) = new BufferedImage(w, w * 3 / 4, BufferedImage.TYPE_USHORT_GRAY)

    /** A service on `on` whose image has only its widest size cached, as written by `write`. */
    def withWidestCached[T](on: ExecutionContext = ec,
        write: (Int, File) => Boolean = (px, f) =>
          ImageIO.write(rgb(px), "JPEG", f))(body: (LocalImageCacheService, Image) => T): T = {
      val svc = mkService(mkTempDir(), on = on)
      val img = mkImage(filename = "Widest_cached.jpg")
      val widest = svc.localFile(img, neededWidths.last)
      widest.getParentFile.mkdirs()
      write(neededWidths.last, widest)
      Await.result(svc.initRegistry(), 10.seconds)
      body(svc, img)
    }

    /** The image's sizes narrower than its widest on disk. */
    def narrowerOnDisk(svc: LocalImageCacheService, img: Image): Seq[Int] =
      neededWidths.init.filter(px => svc.localFile(img, px).exists())

    "be dropped if the image is evicted while it is pending" in {
      val tasks = new TrackingEc
      val gate = new GatedEc(tasks)
      val svc = mkService(mkTempDir(), on = gate)
      val img = mkImage(filename = "Replaced.jpg")
      val widths = neededWidths.filter(_ <= 1000)
      gate.close()
      val resized = svc.saveResized(img, rgb(1000), 1000) // the old version's

      svc.evict(img) // Commons has a new version
      gate.release()

      Await.result(resized.written, 30.seconds) // dropped, not failed
      widths.map(svc.localFile(img, _)).filter(_.exists()) must beEmpty
      widths.flatMap(svc.fileIfCached(img, _)) must beEmpty
      tasks.idle() must beTrue
    }

    "be dropped if the image was evicted after its source was read, in the download job" in {
      val tasks = new TrackingEc
      val gate = new GatedEc(tasks)
      withWidestCached(on = gate) { (svc, img) =>
        gate.close()
        val done = svc.downloadAndResize(img)
        gate.heldCount === 1
        gate.runOne() // reads the cached widest size, the old version's

        svc.evict(img)
        gate.release()

        Await.result(done, 30.seconds)
        tasks.idle() must beTrue
        narrowerOnDisk(svc, img) must beEmpty
      }
    }

    "be dropped if the image was evicted after its cached source was read, in the proxy" in {
      val tasks = new TrackingEc
      val gate = new GatedEc(tasks)
      withWidestCached(on = gate) { (svc, img) =>
        gate.close()
        val bytes = svc.fetchAndCacheAll(img, neededWidths.head) // reads the cached widest size

        svc.evict(img)
        gate.release()

        Await.result(bytes, 30.seconds) must not(beEmpty)
        tasks.idle() must beTrue
        narrowerOnDisk(svc, img) must beEmpty
      }
    }

    "be dropped if the image was evicted while its source was downloaded, in the proxy" in {
      val entered = new CountDownLatch(1)
      val proceed = new CountDownLatch(1)
      withServer { _ =>
        entered.countDown()
        proceed.await(10, TimeUnit.SECONDS)
        HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, ByteString(jpegBytes())))
      } { port =>
        val tasks = new TrackingEc
        val svc = mkService(mkTempDir(), serverPort = Some(port), on = tasks)
        val img = mkImage(filename = "Downloaded_old.jpg")
        val bytes = svc.fetchAndCacheAll(img, neededWidths.head)
        entered.await(10, TimeUnit.SECONDS) must beTrue // the old version's download has started

        svc.evict(img)
        proceed.countDown()

        Await.result(bytes, 30.seconds) must not(beEmpty)
        tasks.idle() must beTrue
        neededWidths.filter(px => svc.localFile(img, px).exists()) must beEmpty
      }
    }

    "be dropped if its source was read while the image was evicted, before the files went" in {
      val tasks = new TrackingEc
      val gate = new GatedEc(tasks)
      var reading: Option[Future[Unit]] = None
      val svc = new LocalImageCacheService(mkConfig(mkTempDir()), system)(gate) {
        // a reader beside the eviction, which it doesn't lock out: it reads the eviction count, then the old
        // version's widest size, still on disk and registered
        override private[services] def evicting(image: Image): Unit = {
          reading = Some(downloadAndResize(image))
          gate.runOne() // the read
        }
      }
      Await.result(svc.unusedSizesCleanedUp, 30.seconds)
      val img = mkImage(filename = "Read_while_evicted.jpg")
      val widest = svc.localFile(img, neededWidths.last)
      widest.getParentFile.mkdirs()
      ImageIO.write(rgb(neededWidths.last), "JPEG", widest)
      Await.result(svc.initRegistry(), 10.seconds)
      gate.close()

      svc.evict(img)
      gate.release()

      Await.result(reading.get, 30.seconds)
      tasks.idle() must beTrue
      narrowerOnDisk(svc, img) must beEmpty
    }

    "fail its writes when one fails, once all are done, and register nothing for it" in {
      val svc = mkService(mkTempDir())
      val img = mkImage(filename = "One_unwritable.jpg")
      // a directory where the 500 px size's file goes: the move onto it fails
      new File(svc.localFile(img, 500), "inside").mkdirs()

      val resized = svc.saveResized(img, rgb(1000), 1000)

      Await.result(resized.written.failed, 30.seconds) must beAnInstanceOf[IOException]
      svc.fileIfCached(img, 500) must beNone
      neededWidths.filter(px => px <= 1000 && px != 500)
        .filterNot(px => svc.fileIfCached(img, px).exists(_.exists())) must beEmpty
    }

    "cache a 16-bit grey source at a cached width as a JPEG" in {
      val svc = mkService(mkTempDir())
      val img = mkImage(filename = "Grey_16_bit.png")
      // 500 is a cached width: the source is at it, and no JPEG writer takes its type
      neededWidths must contain(500)

      Await.result(svc.saveResized(img, grey(500), 500).written, 30.seconds)

      svc.fileIfCached(img, 500).map(ImageIO.read(_).getWidth) must beSome(500)
    }

    "answer the proxy with a JPEG of a 16-bit grey cached size" in {
      withWidestCached(write = (px, f) => ImageIO.write(grey(px), "png", f)) { (svc, img) =>
        val bytes = Await.result(svc.fetchAndCacheAll(img, neededWidths.last), 30.seconds)
        LocalImageCacheService.contentType(bytes) === "image/jpeg"
        ImageIO.read(new ByteArrayInputStream(bytes)).getWidth === neededWidths.last
      }
    }

    "count a write that fails as an error of the download job, from Wikimedia" in {
      withServer(_ => HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, ByteString(jpegBytes())))) {
        port =>
          val svc = mkService(mkTempDir(), serverPort = Some(port))
          val img = mkImage(filename = "Unwritable_download.jpg")
          // a directory where a size's file goes: the move onto it fails
          val blocked = svc.localFile(img, neededWidths.head)
          new File(blocked, "inside").mkdirs()

          Await.result(svc.runDownload(1L, Seq(img)), 30.seconds)

          (svc.progress(1L).done, svc.progress(1L).errors) === ((1, 1))
      }
    }

    "count a write that fails as an error of the download job, from a cached size" in {
      withWidestCached() { (svc, img) =>
        val blocked = svc.localFile(img, neededWidths.head)
        new File(blocked, "inside").mkdirs()

        Await.result(svc.runDownload(1L, Seq(img)), 30.seconds)

        (svc.progress(1L).done, svc.progress(1L).errors) === ((1, 1))
      }
    }

    "not start while another write of the file is pending" in {
      val gate = new GatedEc(ec)
      val svc = mkService(mkTempDir(), on = gate)
      val img = mkImage(filename = "Claimed.jpg")
      gate.close()
      val first = svc.saveResized(img, rgb(1000), 1000)

      val second = svc.saveResized(img, rgb(1000), 1000)

      second.written.isCompleted must beTrue // nothing of its own to write
      gate.release()
      Await.result(first.written, 30.seconds)
      neededWidths.filter(_ <= 1000).flatMap(svc.fileIfCached(img, _)).filter(_.exists()).size ===
        neededWidths.count(_ <= 1000)
    }

    "keep a later write's file registered when an earlier write of it fails" in {
      val gate = new GatedEc(ec)
      val svc = mkService(mkTempDir(), on = gate)
      val img = mkImage(filename = "Claimed_twice.jpg")
      gate.close()
      val failing = svc.saveResized(img, rgb(500), 500) // its first task writes the 500 px size
      svc.evict(img) // the new version's write claims the file anew
      val later = svc.saveResized(img, rgb(500), 500)
      val dir = svc.localFile(img, 500).getParentFile
      dir.delete() // empty: nothing written yet
      dir.createNewFile() // a file where the directory goes: the earlier write can't make its temp file
      gate.runOne() // the earlier write of the 500 px size fails
      dir.delete()
      dir.mkdirs()
      gate.release()

      Await.result(failing.written.failed, 30.seconds) must beAnInstanceOf[IOException]
      Await.result(later.written, 30.seconds)
      svc.fileIfCached(img, 500).filter(_.exists()).map(ImageIO.read(_).getWidth) must beSome(500)
    }
  }

  "writeJpeg and jpegBytes" should {
    "fail when no JPEG writer takes the image" in {
      val grey = new BufferedImage(10, 10, BufferedImage.TYPE_USHORT_GRAY)
      val file = File.createTempFile("write-jpeg", ".jpg")
      file.deleteOnExit()
      LocalImageCacheService.writeJpeg(grey, file) must throwA[NoJpegWriter]
      LocalImageCacheService.jpegBytes(grey) must throwA[NoJpegWriter]
    }

    "write a JPEG of an RGB image" in {
      val img = new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB)
      val file = File.createTempFile("write-jpeg", ".jpg")
      file.deleteOnExit()
      LocalImageCacheService.writeJpeg(img, file)
      LocalImageCacheService.contentType(Files.readAllBytes(file.toPath)) === "image/jpeg"
      ImageIO.read(new ByteArrayInputStream(LocalImageCacheService.jpegBytes(img))).getWidth === 10
    }
  }

  // ── sizes scaled from the cached widest size ─────────────────────────────

  "the cached widest size" should {

    val SW = 4000; val SH = 3000
    val neededWidths = Global.thumbnailWidths(SW, SH).filter(_ < SW)

    /** A service whose only cached file of the image is its widest size, 666×500; Wikimedia
      * counts the requests it gets.
      */
    def withWidestCached[T](body: (LocalImageCacheService, Image, AtomicInteger) => T): T = {
      val tmpDir = Files.createTempDirectory("widest-cached").toFile
      val img = mkImage()
      val requests = new AtomicInteger(0)
      withServer { _ =>
        requests.incrementAndGet()
        HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, ByteString(jpegBytes(960, 720))))
      } { port =>
        val svc = mkService(tmpDir, serverPort = Some(port))
        val widest = svc.localFile(img, neededWidths.last)
        widest.getParentFile.mkdirs()
        ImageIO.write(new BufferedImage(neededWidths.last, 500, BufferedImage.TYPE_INT_RGB), "JPEG", widest)
        Await.result(svc.initRegistry(), 10.seconds)
        body(svc, img, requests)
      }
    }

    "give the other sizes to the proxy without asking Wikimedia" in {
      withWidestCached { (svc, img, requests) =>
        val bytes = Await.result(svc.fetchAndCacheAll(img, 300), 30.seconds)

        ImageIO.read(new ByteArrayInputStream(bytes)).getWidth === 300
        awaitFiles(neededWidths.map(svc.localFile(img, _)): _*)
        requests.get() === 0
      }
    }

    "scale a missing size from the narrowest cached one wider than it, not from the widest" in {
      withWidestCached { (svc, img, requests) =>
        val narrowest = neededWidths.head
        // All but the narrowest cached; the widest unreadable, so only a narrower one can serve
        neededWidths.tail.init.foreach { px =>
          ImageIO.write(new BufferedImage(px, px * 3 / 4, BufferedImage.TYPE_INT_RGB), "JPEG", svc.localFile(img, px))
        }
        Files.write(svc.localFile(img, neededWidths.last).toPath, "not a JPEG".getBytes)
        Await.result(svc.initRegistry(), 10.seconds)

        val bytes = Await.result(svc.fetchAndCacheAll(img, narrowest), 30.seconds)
        ImageIO.read(new ByteArrayInputStream(bytes)).getWidth === narrowest
        requests.get() === 0
      }
    }

    "give the other sizes to the download job without asking Wikimedia" in {
      withWidestCached { (svc, img, requests) =>
        svc.allSizesCached(img) must beFalse
        Await.result(svc.runDownload(1L, Seq(img)), 30.seconds)

        awaitFiles(neededWidths.map(svc.localFile(img, _)): _*)
        svc.allSizesCached(img) must beTrue
        svc.progress(1L).done === 1
        requests.get() === 0
      }
    }
  }

  // ── the two size schemes ──────────────────────────────────────────────────

  "the two size schemes" should {

    /** Runs `body` with a service of an empty cache over a Wikimedia that answers each thumbnail with an image of
      * the width asked for (an original with the file's own), the paths asked of it, and the service's tasks: a
      * check that something was not written or asked for runs once they have run out (testing §7.2a).
      */
    def withSchemes[T](img: Image)(
        body: (LocalImageCacheService, ConcurrentLinkedQueue[String], TrackingEc) => T): T =
      withWikimedia(img) { (port, paths) =>
        val tasks = new TrackingEc
        body(mkService(mkTempDir(), maxAttempts = 1, serverPort = Some(port), on = tasks), paths, tasks)
      }

    /** Runs `body` with the port of a Wikimedia that answers each thumbnail of `img` with an image of the width asked
      * for (an original with the file's own), and the paths asked of it.
      */
    def withWikimedia[T](img: Image)(body: (Int, ConcurrentLinkedQueue[String]) => T): T = {
      val paths = new ConcurrentLinkedQueue[String]()
      val binding = Await.result(
        Http().newServerAt("127.0.0.1", 0).bindSync { req =>
          val path = req.uri.path.toString
          paths.add(path)
          val w = FakeWikimedia.thumbnailWidth(path).getOrElse(img.width)
          asWikimedia(req)(HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`,
            ByteString(jpegBytes(w, math.max(1, w * img.height / img.width))))))
        },
        5.seconds
      )
      try body(binding.localAddress.getPort, paths)
      finally Await.result(binding.unbind(), 5.seconds)
    }

    /** The widths of `img` among `widths` that are on disk in `svc`. */
    def onDisk(svc: LocalImageCacheService, img: Image, widths: Seq[Int]): Seq[Int] =
      widths.filter(px => svc.localFile(img, px).exists())

    def cache(svc: LocalImageCacheService, img: Image, widths: Seq[Int]): Unit = {
      widths.foreach { px =>
        val f = svc.localFile(img, px)
        f.getParentFile.mkdirs()
        ImageIO.write(new BufferedImage(px, px * img.height / img.width, BufferedImage.TYPE_INT_RGB), "JPEG", f)
      }
      Await.result(svc.initRegistry(), 10.seconds)
    }

    // a 4:3 file whose 500 is in both schemes: legacy 150, 225, 300, 333, 450, 500, 600, 666; standard 250, 330,
    // 500, 960
    val photo = mkImage(filename = "Schemes_photo.jpg", w = 1600, h = 1200)
    val legacy = Seq(150, 225, 300, 333, 450, 500, 600, 666)
    val standardOnly = Seq(250, 330, 960)

    "fill the legacy set on a miss on a width in both, and none of the standard set's own widths" in {
      withSchemes(photo) { (svc, paths, tasks) =>
        Await.result(svc.fetchAndCacheAll(photo, 500), 30.seconds)
        awaitFiles(legacy.map(svc.localFile(photo, _)): _*)
        tasks.idle() must beTrue
        (onDisk(svc, photo, standardOnly) must beEmpty) and
          (paths.asScala.toSeq.flatMap(FakeWikimedia.thumbnailWidth) === Seq(960))
      }
    }

    "fill the legacy set on a miss on a square file's 250, in both" in {
      // legacy 119, 180, 239, 250, 375, 500 (truncated); standard 250, 330, 500, 960
      val square = mkImage(filename = "Schemes_square.jpg", w = 1000, h = 1000)
      withSchemes(square) { (svc, _, tasks) =>
        Await.result(svc.fetchAndCacheAll(square, 250), 30.seconds)
        awaitFiles(Seq(119, 180, 239, 250, 375, 500).map(svc.localFile(square, _)): _*)
        tasks.idle() must beTrue
        onDisk(svc, square, Seq(330, 960)) must beEmpty
      }
    }

    "fill the standard set's 250, 330 and 500 from Wikimedia's 500 on a miss on 330, and none of the legacy set" in {
      withSchemes(photo) { (svc, paths, tasks) =>
        val bytes = Await.result(svc.fetchAndCacheAll(photo, 330), 30.seconds)
        awaitFiles(Seq(250, 330, 500).map(svc.localFile(photo, _)): _*)
        tasks.idle() must beTrue
        (ImageIO.read(new ByteArrayInputStream(bytes)).getWidth === 330) and
          (onDisk(svc, photo, legacy.filterNot(_ == 500) :+ 960) must beEmpty) and
          (paths.asScala.toSeq.flatMap(FakeWikimedia.thumbnailWidth) === Seq(500))
      }
    }

    "store a 960 when it is first asked for, the smaller standard widths scaled from it" in {
      withSchemes(photo) { (svc, paths, tasks) =>
        Await.result(svc.fetchAndCacheAll(photo, 960), 30.seconds)
        awaitFiles(Seq(250, 330, 500, 960).map(svc.localFile(photo, _)): _*)
        tasks.idle() must beTrue
        paths.asScala.toSeq.flatMap(FakeWikimedia.thumbnailWidth) === Seq(960)
      }
    }

    "fill the standard set from the cached legacy one, asking Wikimedia nothing" in {
      withSchemes(photo) { (svc, paths, tasks) =>
        cache(svc, photo, legacy)
        Await.result(svc.fetchAndCacheAll(photo, 330), 30.seconds)
        awaitFiles(Seq(250, 330).map(svc.localFile(photo, _)): _*)
        tasks.idle() must beTrue
        paths.isEmpty must beTrue
      }
    }

    "fill the legacy set from the cached standard one's 960, asking Wikimedia nothing" in {
      withSchemes(photo) { (svc, paths, tasks) =>
        cache(svc, photo, Seq(250, 330, 500, 960))
        Await.result(svc.fetchAndCacheAll(photo, 600), 30.seconds)
        awaitFiles(legacy.map(svc.localFile(photo, _)): _*)
        tasks.idle() must beTrue
        paths.isEmpty must beTrue
      }
    }

    "ask Wikimedia when no cached width is wide enough: a portrait's legacy set is narrower than 500" in {
      // legacy 90, 135, 180, 187, 281, 375
      val portrait = mkImage(filename = "Schemes_portrait.jpg", w = 1200, h = 1600)
      withSchemes(portrait) { (svc, paths, tasks) =>
        cache(svc, portrait, Seq(90, 135, 180, 187, 281, 375))
        Await.result(svc.fetchAndCacheAll(portrait, 330), 30.seconds)
        awaitFiles(Seq(250, 330, 500).map(svc.localFile(portrait, _)): _*)
        tasks.idle() must beTrue
        paths.asScala.toSeq.flatMap(FakeWikimedia.thumbnailWidth) === Seq(500)
      }
    }

    "fill the standard set when it is asked for, a width in both too, and not the legacy one" in {
      withSchemes(photo) { (svc, paths, tasks) =>
        (svc.allSizesCached(photo, ThumbSizes.Standard) must beFalse) and {
          Await.result(svc.downloadAndResize(photo, ThumbSizes.Standard), 30.seconds)
          tasks.idle() must beTrue
          (onDisk(svc, photo, (Seq(250, 330, 500, 960) ++ legacy).distinct) === Seq(250, 330, 500)) and
            (svc.allSizesCached(photo, ThumbSizes.Standard) must beTrue) and
            (svc.allSizesCached(photo) must beFalse) and
            (paths.asScala.toSeq.flatMap(FakeWikimedia.thumbnailWidth) === Seq(500))
        }
      }
    }

    "be filled by Download images locally at the contest's scheme read with its files, for the contest and a round" in {
      withWikimedia(photo) { (port, _) =>
        // a service whose reads give the photo in a standard contest
        def standard() = new LocalImageCacheService(mkConfig(mkTempDir(), maxAttempts = 1, Some(port)), system) {
          override private[services] def contestDownload(contestId: Long) = Download(Seq(photo), ThumbSizes.Standard)
          override private[services] def roundDownload(contestId: Long, roundId: Long) =
            Download(Seq(photo), ThumbSizes.Standard)
        }
        def done(progress: => CacheProgress) = {
          val deadline = System.currentTimeMillis() + 10000L
          while ((progress.running || progress.startedAtMs == 0L) && System.currentTimeMillis() < deadline)
            Thread.sleep(20)
          progress
        }
        val (contest, round) = (standard(), standard())
        Await.result(contest.unusedSizesCleanedUp, 30.seconds)
        Await.result(round.unusedSizesCleanedUp, 30.seconds)
        contest.startDownload(1L)
        round.startDownloadForRound(contestId = 1L, roundId = 2L)
        Seq(done(contest.progress(1L)), done(round.progressForRound(2L))).map(p => (p.done, p.errors)) ===
          Seq((1, 0), (1, 0)) and
          (onDisk(contest, photo, legacy :+ 250 :+ 330) === Seq(500, 250, 330)) and
          (onDisk(round, photo, legacy :+ 250 :+ 330) === Seq(500, 250, 330))
      }
    }
  }

  // ── saveResized (concurrent) ─────────────────────────────────────────────

  "saveResized (concurrent)" should {

    val W = 4000; val H = 3000
    def largeImg = mkImage(filename = "ConcurrentPhoto.jpg", w = W, h = H)
    val allWidths = Global.thumbnailWidths(W, H).filter(_ < W)

    "not corrupt files when called from many threads simultaneously" in {
      val dir = mkTempDir()
      val svc = mkService(dir)
      val img = largeImg
      val src = new BufferedImage(2200, 1650, BufferedImage.TYPE_INT_RGB)
      val barrier = new CyclicBarrier(20)

      val futures = (1 to 20).map { _ =>
        Future {
          barrier.await()
          svc.saveResized(img, src, 2200)
        }
      }
      Await.result(Future.sequence(futures).flatMap(all => Future.sequence(all.map(_.written))), 30.seconds)

      val corrupt = allWidths.filterNot { px =>
        val f = svc.localFile(img, px)
        f.exists() && Try(ImageIO.read(f)).toOption.exists(_ != null)
      }
      corrupt must beEmpty
    }

    "not corrupt files when two separate instances write the same image simultaneously" in {
      val dir = mkTempDir()
      val svc1 = mkService(dir) // simulates JVM instance 1 — fresh empty registry
      val svc2 = mkService(dir) // simulates JVM instance 2 — separate empty registry
      val img = mkImage(filename = "CrossInstance.jpg", w = 4000, h = 3000)
      val src = new BufferedImage(2200, 1650, BufferedImage.TYPE_INT_RGB)
      val allWidths = Global.thumbnailWidths(4000, 3000).filter(_ < 4000)

      val barrier = new CyclicBarrier(2)
      val f1 = Future { barrier.await(); svc1.saveResized(img, src, 2200) }
      val f2 = Future { barrier.await(); svc2.saveResized(img, src, 2200) }
      Await.result(Future.sequence(Seq(f1, f2)).flatMap(all => Future.sequence(all.map(_.written))), 30.seconds)
      // The services' own start: their cleanup writes the sizes marker through a temp file
      Await.result(Future.sequence(Seq(svc1.unusedSizesCleanedUp, svc2.unusedSizesCleanedUp)), 30.seconds)

      // No temp files must be left behind (walk subdirectories recursively)
      val tmpFiles = {
        import scala.jdk.CollectionConverters._
        Files.walk(dir.toPath)
          .iterator().asScala
          .filter(p => p.getFileName.toString.startsWith(".tmp-"))
          .toSeq
      }
      tmpFiles must beEmpty

      // All produced files must be valid, non-corrupt JPEGs
      val corrupt = allWidths.filterNot { px =>
        val f = svc1.localFile(img, px)
        f.exists() && Try(ImageIO.read(f)).toOption.exists(_ != null)
      }
      corrupt must beEmpty
    }
  }

  // ── fetchAndCacheAll (concurrent) ────────────────────────────────────────

  "fetchAndCacheAll (concurrent)" should {

    val SW = 4000; val SH = 3000
    val neededWidths = Global.thumbnailWidths(SW, SH).filter(_ < SW)

    "download from upstream only once when called concurrently for the same image" in {
      val tmpDir = Files.createTempDirectory("fetch-dedup").toFile
      val img = mkImage()
      val downloadCount = new AtomicInteger(0)
      val latch = new CountDownLatch(1)

      withServer { _ =>
        downloadCount.incrementAndGet()
        // Hold the response until the test releases the latch, so all 10 caller
        // threads have time to enter computeIfAbsent before any response arrives.
        latch.await(10, SECONDS)
        HttpResponse(entity = HttpEntity(
          ContentTypes.`application/octet-stream`, ByteString(jpegBytes(800, 600))
        ))
      } { port =>
        val svc = mkService(tmpDir, serverPort = Some(port))
        val px = neededWidths.head
        val barrier = new CyclicBarrier(10)

        val called = new CountDownLatch(10)

        val futs = (1 to 10).map { _ =>
          Future {
            barrier.await()
            val fetched = svc.fetchAndCacheAll(img, px) // past computeIfAbsent once it returns
            called.countDown()
            Await.result(fetched, 30.seconds)
          }
        }

        // all 10 past computeIfAbsent before the response
        called.await(30, SECONDS) must beTrue
        latch.countDown()

        Await.result(Future.sequence(futs), 60.seconds)
        downloadCount.get() must_== 1
      }

      tmpDir.delete()
      ok
    }

    "decode the shared download once for all the widths a page asks for at once" in {
      val img = mkImage() // 4000×3000: every width cached comes from its 960 px thumbnail
      val latch = new CountDownLatch(1)

      withServer { _ =>
        // held until every width is asked for: all of them share the download
        latch.await(10, SECONDS)
        HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, ByteString(jpegBytes(960, 720))))
      } { port =>
        val svc = mkService(mkTempDir(), serverPort = Some(port))
        val fetched = neededWidths.map(px => px -> svc.fetchAndCacheAll(img, px))
        latch.countDown()

        val widths = fetched.map { case (px, f) =>
          px -> ImageIO.read(new ByteArrayInputStream(Await.result(f, 30.seconds))).getWidth
        }
        (svc.decodeCount must_== 1) and (widths.size must be_>(1)) and
          forall(widths) { case (px, width) => width must_== px }
      }
    }
  }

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

  // ── teardown ─────────────────────────────────────────────────────────────

  step {
    Await.result(Http().shutdownAllConnectionPools(), 10.seconds)
    Await.result(system.terminate(), 10.seconds)
  }
}
