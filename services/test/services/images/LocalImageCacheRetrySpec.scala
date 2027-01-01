package services
package images

import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.headers.RawHeader
import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCode, StatusCodes}
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import org.specs2.mutable.Specification

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.Await
import scala.concurrent.duration._

/** [[LocalImageCacheService]]'s downloads from Wikimedia retried after a 429, and the waits between them: out of the
  * serial group (testing practices §2.7), as nothing here decodes a large image or starts threads of its own. The
  * services that retry wait a millisecond for each second of a retry's wait (`retryUnit`), so their retries take no
  * seconds; [[LocalImageCacheService.retryDelay]]'s own examples are at production's second, the default.
  */
class LocalImageCacheRetrySpec extends Specification with LocalImageCacheFixture {

  sequential

  /** A retry's second, in this spec's services that retry. */
  private val Instant = 1.millisecond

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
          mkService(mkTempDir(), serverPort = Some(port), retryUnit = Some(Instant)).downloadWithRetry(
            s"http://localhost:$port/img", attempt = 1),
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
          mkService(mkTempDir(), maxAttempts = 3, serverPort = Some(port), retryUnit = Some(Instant)).downloadWithRetry(
            s"http://localhost:$port/img", attempt = 1),
          10.seconds
        )
        result must beNone
        requestsSeen.get() === 3
      }
    }

    "wait its retry unit for each second of the backoff after a 429 with no Retry-After" in {
      // the backoff of attempt 5 is 32 s or more at production's second: well past the wait here, which a busy computer
      // doesn't use up
      withServer { n =>
        if (n == 1) HttpResponse(StatusCodes.TooManyRequests)
        else HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, okBytes))
      } { port =>
        val result = Await.result(
          mkService(mkTempDir(), maxAttempts = 6, serverPort = Some(port), retryUnit = Some(Instant))
            .downloadWithRetry(s"http://localhost:$port/img", attempt = 5),
          10.seconds
        )
        result must beSome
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

    "fail with ThumbnailNotFound on a 404, without retrying, its answer read by readInFull" in {
      val requestsSeen = new AtomicInteger(0)
      val read = new AtomicInteger(0)
      withServer { n =>
        requestsSeen.set(n)
        HttpResponse(StatusCodes.NotFound)
      } { port =>
        val svc = new LocalImageCacheService(mkConfig(mkTempDir(), 3, Some(port)), system) {
          override private[services] def readInFull(response: HttpResponse) = {
            read.incrementAndGet()
            super.readInFull(response)
          }
        }
        Await.result(svc.downloadWithRetry(s"http://localhost:$port/img", attempt = 1), 10.seconds) must
          throwA[ThumbnailNotFound]
        (requestsSeen.get() === 1) and (read.get === 1)
      }
    }

    "keep a 404's or a 429's status when its body breaks off, not a 200's" in {
      val svc = mkService(mkTempDir())
      def broken(status: StatusCode) = HttpResponse(status,
        headers = List(RawHeader("Retry-After", "7")),
        entity = HttpEntity.Chunked.fromData(ContentTypes.`text/plain(UTF-8)`,
          Source.single(ByteString("not ")).concat(Source.failed(new IOException("the body breaks off")))))
      val notFound = Await.result(svc.readInFull(broken(StatusCodes.NotFound)), 10.seconds)
      val tooMany = Await.result(svc.readInFull(broken(StatusCodes.TooManyRequests)), 10.seconds)
      (notFound.status === StatusCodes.NotFound) and
        (tooMany.status === StatusCodes.TooManyRequests) and
        (tooMany.headers.find(_.is("retry-after")).map(_.value) must beSome("7")) and
        (Await.result(svc.readInFull(broken(StatusCodes.OK)), 10.seconds) must throwAn[IOException])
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

    "count its seconds in the service's retry unit" in {
      mkService(mkTempDir(), retryUnit = Some(Instant)).retryDelay(Nil, attempt = 2) === 4.milliseconds
    }

    "fall back to exponential backoff when Retry-After is non-numeric" in {
      val delay = svc.retryDelay(List(RawHeader("Retry-After", "Wed, 01 Jan 2025 00:00:00 GMT")), attempt = 1)
      delay === 2.seconds
    }
  }

  step(shutdown())
}
