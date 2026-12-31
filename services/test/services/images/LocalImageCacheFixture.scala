package services
package images

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.{HttpRequest, HttpResponse, StatusCodes}
import play.api.Configuration

import java.awt.image.BufferedImage
import java.io.{ByteArrayOutputStream, File}
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext}

/** What the specs of [[LocalImageCacheService]] share: a Pekko system of the spec's own, a service over a cache in a
  * temp folder of its own, and a local server in Wikimedia's place. A spec ends with `step(shutdown())`.
  */
trait LocalImageCacheFixture {

  implicit protected val system: ActorSystem = ActorSystem(getClass.getSimpleName)
  implicit protected val ec: ExecutionContext = system.dispatcher

  /** A service whose own start (registry, then the unused-sizes cleanup, which writes the sizes
    * marker through a `.tmp-` file) has finished, so an example's explicit `initRegistry()` doesn't
    * walk the cache while that temp file is moved (`NoSuchFileException` from `Files.walk`, CI
    * run 41693236416 on #249). Its retries after a 429 wait `retryUnit` for each second of their wait, if given;
    * else production's second, the service's default.
    */
  protected def mkService(dir: File, maxAttempts: Int = 3, serverPort: Option[Int] = None,
      on: ExecutionContext = ec, retryUnit: Option[FiniteDuration] = None): LocalImageCacheService = {
    val config = mkConfig(dir, maxAttempts, serverPort)
    val svc = retryUnit.fold(new LocalImageCacheService(config, system)(on))(unit =>
      new LocalImageCacheService(config, system, None, unit)(on))
    Await.result(svc.unusedSizesCleanedUp, 30.seconds)
    svc
  }

  /** The Wikimedia base of a service with no server of the example's: nothing listens there (port 1 can't be bound
    * without root), so a fetch is refused at once and a service built here never reaches live Wikimedia, which
    * `testkit.LiveWikimedia`'s guard doesn't cover for a service built by hand.
    */
  protected val NoWikimedia = "http://127.0.0.1:1"

  protected def mkConfig(dir: File, maxAttempts: Int = 3, serverPort: Option[Int] = None): Configuration = {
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

  protected def mkTempDir(): File = {
    val d = Files.createTempDirectory("wlxjury-test").toFile
    d.deleteOnExit()
    d
  }

  /** Minimal valid JPEG bytes for a synthetic image of given dimensions. */
  protected def jpegBytes(w: Int = 800, h: Int = 600): Array[Byte] = {
    val img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
    val baos = new ByteArrayOutputStream()
    ImageIO.write(img, "JPEG", baos)
    baos.toByteArray
  }

  /** As Wikimedia: 400 for a thumbnail at a width not among its sizes ([[FakeWikimedia.refused]]). */
  protected def asWikimedia(request: HttpRequest)(response: => HttpResponse): HttpResponse =
    if (FakeWikimedia.refused(request.uri.path.toString)) HttpResponse(StatusCodes.BadRequest) else response

  /** Starts a local HTTP server whose response depends on the (1-based) request count; as
    * Wikimedia, it refuses a thumbnail at a width not among its sizes ([[asWikimedia]]).
    * Shuts down the server after the body returns.
    */
  protected def withServer[T](handler: Int => HttpResponse)(body: Int => T): T = {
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

  /** The spec's connection pools and Pekko system, ended. */
  protected def shutdown(): Unit = {
    Await.result(Http().shutdownAllConnectionPools(), 10.seconds)
    Await.result(system.terminate(), 10.seconds)
  }
}
