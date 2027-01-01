package services

import com.typesafe.config.ConfigFactory
import controllers.Global
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.headers.RawHeader
import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes}
import play.api.Configuration
import ua.org.wikimedia.wlx.jury.Image

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ConcurrentHashMap, ConcurrentLinkedQueue}
import javax.imageio.ImageIO
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future, Promise, blocking}

/** Wikimedia for specs: a local server that has only the files named `New_…`, and the
  * thumbnails (not the originals) of those named `Reuploaded_…`, answers 500 for those named
  * `Error_…`, 429 with a `Retry-After` of 1 s for those named `Busy_…`, the thumbnails up to 250 px of those
  * named `Shrunk_…` (uploaded again smaller) and 404 for the rest; and a thumbnail cache over it. As the real one, it answers
  * a thumbnail at a width not among Wikimedia's sizes with 400 ([[FakeWikimedia.refused]]).
  * The paths asked for are in [[wikimediaRequests]].
  */
trait FakeWikimedia {

  /** The paths this Wikimedia was asked for, in order. */
  val wikimediaRequests = new ConcurrentLinkedQueue[String]()

  implicit lazy val system: ActorSystem = ActorSystem(getClass.getSimpleName)
  implicit lazy val ec: ExecutionContext = system.dispatcher

  private def jpegOf(w: Int, h: Int): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    ImageIO.write(new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB), "JPEG", out)
    out.toByteArray
  }

  private lazy val jpeg: Array[Byte] = jpegOf(800, 600)

  private val thumbnails = new ConcurrentHashMap[Int, Array[Byte]]()

  /** What Wikimedia answers at `path`: a thumbnail at its width (4:3), as the real one does (the cache scales nothing
    * wider than what it decodes); an original 800 × 600.
    */
  private def image(path: String): Array[Byte] =
    FakeWikimedia.thumbnailWidth(path).fold(jpeg)(w => thumbnails.computeIfAbsent(w, _ => jpegOf(w, w * 3 / 4)))

  private lazy val wikimedia = Await.result(
    Http().newServerAt("127.0.0.1", 0).bindSync { request =>
      val path = request.uri.path.toString
      wikimediaRequests.add(path)
      if (FakeWikimedia.refused(path)) HttpResponse(StatusCodes.BadRequest)
      else if (path.contains("New_") || (path.contains("Reuploaded_") && path.contains("/thumb/")))
        HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, image(path)))
      else if (path.contains("Error_")) HttpResponse(StatusCodes.InternalServerError)
      else if (path.contains("Busy_")) HttpResponse(StatusCodes.TooManyRequests, List(RawHeader("Retry-After", "1")))
      else if (path.contains("Shrunk_") && FakeWikimedia.thumbnailWidth(path).exists(_ <= 250))
        HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, image(path)))
      else HttpResponse(StatusCodes.NotFound)
    },
    5.seconds
  )

  def stopWikimedia(): Unit = {
    Await.result(wikimedia.unbind(), 5.seconds)
    Await.result(system.terminate(), 10.seconds)
  }

  /** A Commons file whose url and title come from `name` (underscores in the url). */
  def commonsImage(id: Long, name: String): Image =
    Image(id, s"File:${name.replace('_', ' ')}.jpg",
      Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$name.jpg"),
      None, 800, 600, Some(s"07-101-000$id"))

  /** `image` renamed on Commons to `name`. */
  def renamed(image: Image, name: String): Image =
    image.copy(title = s"File:${name.replace('_', ' ')}.jpg",
      url = Some(s"https://upload.wikimedia.org/wikipedia/commons/c/cd/$name.jpg"))

  /** `image` uploaded again on Commons, larger: its thumbnails are no longer its original. */
  def reuploaded(image: Image): Image = image.copy(width = 8000, height = 6000, size = Some(5000000))

  /** An empty thumbnail cache that downloads from this Wikimedia, once per file. */
  /** A cache over this Wikimedia ([[thumbsConfig]]) that holds the download of `image`'s file until its third fill
    * starts: a fill of it (the first) holds the fill lane until a job's step (the second) has waited for the lane for its
    * whole time and the job runs the step again (the third). The future: that third fill started.
    */
  def holdingDownload(image: Image): (LocalImageCacheService, Future[Unit]) = {
    val name = image.title.stripPrefix("File:").replace(' ', '_')
    val letGo = Promise[Unit]()
    val fills = new AtomicInteger
    val cache = new LocalImageCacheService(thumbsConfig(), system) {
      override def fill(images: Seq[Image], widthsOf: Image => Seq[Int], logLabel: String)
          : LocalImageCacheService.FillRun = {
        if (fills.incrementAndGet() == 3) letGo.trySuccess(())
        super.fill(images, widthsOf, logLabel)
      }
      override private[services] def downloadWithRetry(url: String, attempt: Int, stopped: () => Boolean,
          priority: DownloadGate.Priority): Future[Option[Array[Byte]]] =
        if (url.contains(name)) letGo.future.flatMap(_ => super.downloadWithRetry(url, attempt, stopped, priority))
        else super.downloadWithRetry(url, attempt, stopped, priority)
    }
    (cache, letGo.future)
  }

  def thumbsConfig(): Configuration = {
    val dir = Files.createTempDirectory("thumbs").toFile
    dir.deleteOnExit()
    Configuration(ConfigFactory.parseString(
      s"""wlxjury.thumbs.local-path = "${dir.getAbsolutePath.replace("\\", "/")}"
         |wlxjury.thumbs.max-attempts = 1
         |wlxjury.thumbs.wiki-base-url = "http://127.0.0.1:${wikimedia.localAddress.getPort}"
         |""".stripMargin))
  }
}

object FakeWikimedia {

  /** Whether Wikimedia refuses `path` (400): a thumbnail at a width not among its sizes
    * ([[controllers.Global.wikimediaSteps]]). Since 2026-05-13 it serves thumbnails only at those
    * (https://phabricator.wikimedia.org/T414805); an original is served as it is.
    */
  def refused(path: String): Boolean =
    path.contains("/thumb/") &&
      !LocalImageCacheService.thumbnailPx(path.substring(path.lastIndexOf('/') + 1))
        .exists(Global.wikimediaSteps.contains)

  /** Puts a JPEG `px` wide in `cache` as the image's thumbnail at that width, as if cached before, and has the
    * cache's registry read the disk again: once its own start has, so that the two walks don't meet.
    */
  def placeCached(cache: LocalImageCacheService, image: Image, px: Int): Unit = {
    Await.result(cache.unusedSizesCleanedUp, 10.seconds)
    val file = cache.localFile(image, px)
    file.getParentFile.mkdirs()
    ImageIO.write(
      new BufferedImage(px, math.max(1, px * image.height / math.max(1, image.width)),
        BufferedImage.TYPE_INT_RGB),
      "JPEG", file)
    Await.result(cache.initRegistry(), 10.seconds)
  }

  /** Puts `bytes` in `cache` as the image's file `px` wide, as if cached before (the file itself as it came), and has
    * the cache's registry read the disk again, as [[placeCached]].
    */
  def placeFile(cache: LocalImageCacheService, image: Image, px: Int, bytes: Array[Byte]): Unit = {
    Await.result(cache.unusedSizesCleanedUp, 10.seconds)
    val file = cache.localFile(image, px)
    file.getParentFile.mkdirs()
    Files.write(file.toPath, bytes)
    Await.result(cache.initRegistry(), 10.seconds)
  }

  /** The width of the thumbnail `url` (a path or a full url), if it is one; None for an original. */
  def thumbnailWidth(url: String): Option[Int] =
    Option.when(url.contains("/thumb/"))(url.substring(url.lastIndexOf('/') + 1)).flatMap(
      LocalImageCacheService.thumbnailPx)
}
