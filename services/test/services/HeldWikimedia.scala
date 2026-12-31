package services

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.headers.RawHeader
import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes}
import org.apache.pekko.pattern.after
import play.api.Configuration
import ua.org.wikimedia.wlx.jury.Image

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ConcurrentLinkedQueue, LinkedBlockingDeque}
import javax.imageio.ImageIO
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.jdk.CollectionConverters._

/** Wikimedia for the download gate's specs: a local server that answers every path with a JPEG, but 429 (retry in
  * 1 s, `Retry-After: 1`; a `0` would be read as a date, Pekko HTTP's parse, so the backoff would apply) for those
  * named `Busy_…`. It holds each answer until the spec releases it
  * ([[releaseOldest]]), or, with `work`, answers after that long (work, not a wait), and counts the requests under
  * way at once ([[maxAtOnce]]). The paths asked for, in order, are in [[arrived]].
  */
final class HeldWikimedia(work: Option[FiniteDuration] = None)(implicit system: ActorSystem) {
  private implicit val ec: ExecutionContext = system.dispatcher

  /** The paths asked for, in order. */
  val arrived = new ConcurrentLinkedQueue[String]()

  private val held = new LinkedBlockingDeque[(String, Promise[HttpResponse])]()
  private val atOnce = new AtomicInteger
  private val maxSeen = new AtomicInteger

  /** A 4:3 JPEG `width` wide. */
  private def jpeg(width: Int): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    ImageIO.write(new BufferedImage(width, width * 3 / 4, BufferedImage.TYPE_INT_RGB), "JPEG", out)
    out.toByteArray
  }

  /** A thumbnail's path (`…/500px-Name.jpg`) answered as wide as it says, the file itself 800 wide. */
  private val thumbWidth = raw"/(\d+)px-[^/]*$$".r.unanchored

  private def answer(path: String): HttpResponse =
    if (path.contains("Busy_")) HttpResponse(StatusCodes.TooManyRequests, List(RawHeader("Retry-After", "1")))
    else {
      val width = path match {
        case thumbWidth(px) => px.toInt
        case _              => 800
      }
      HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, jpeg(width)))
    }

  private val binding = Await.result(
    Http().newServerAt("127.0.0.1", 0).bind { request =>
      val path = request.uri.path.toString
      maxSeen.accumulateAndGet(atOnce.incrementAndGet(), math.max)
      val response = work match {
        case Some(time) => after(time)(Future.successful(answer(path)))
        case None       =>
          val promise = Promise[HttpResponse]()
          held.add(path -> promise)
          promise.future
      }
      // seen as arrived only once it is held: a spec that waits for an arrival, then releases it, finds it held
      arrived.add(path)
      response.andThen { case _ => atOnce.decrementAndGet() }
    },
    5.seconds
  )

  /** The paths held now, oldest first. */
  def heldPaths: Seq[String] = held.asScala.map(_._1).toSeq

  /** Answers the oldest held request; its path. */
  def releaseOldest(): String = {
    val (path, promise) = Option(held.poll()).getOrElse(throw new IllegalStateException("no request is held"))
    promise.success(answer(path))
    path
  }

  /** The most requests under way at once so far. */
  def maxAtOnce: Int = maxSeen.get

  /** Whether `name` (of a file) was asked for. */
  def asked(name: String): Boolean = arrived.asScala.exists(_.contains(name))

  def stop(): Unit = {
    held.asScala.foreach { case (path, promise) => promise.trySuccess(answer(path)) }
    Await.result(binding.unbind(), 5.seconds)
  }

  /** An empty thumbnail cache that downloads from this Wikimedia, with the gate's settings `gate` (`fetches`,
    * `miss-wait`, …, under `wlxjury.thumbs`).
    */
  def thumbsConfig(gate: (String, Any)*): Configuration = {
    val dir = Files.createTempDirectory("thumbs").toFile
    dir.deleteOnExit()
    Configuration(gate.map { case (k, v) => s"wlxjury.thumbs.$k" -> v }: _*).withFallback(
      Configuration(ConfigFactory.parseString(
        s"""wlxjury.thumbs.local-path = "${dir.getAbsolutePath.replace("\\", "/")}"
           |wlxjury.thumbs.max-attempts = 1
           |wlxjury.thumbs.parallelism = 2
           |wlxjury.thumbs.rate-per-second = 100
           |wlxjury.thumbs.wiki-base-url = "http://127.0.0.1:${binding.localAddress.getPort}"
           |""".stripMargin)))
  }
}

object HeldWikimedia {

  /** A Commons file of 800 × 600 whose url and title come from `name`. */
  def file(id: Long, name: String): Image =
    Image(id, s"File:${name.replace('_', ' ')}.jpg",
      Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$name.jpg"),
      None, 800, 600)
}
