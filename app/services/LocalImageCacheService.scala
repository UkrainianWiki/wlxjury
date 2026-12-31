package services

import com.typesafe.config.ConfigMemorySize
import controllers.Global
import controllers.Secured.{logValue => q}
import db.scalikejdbc.{ContestJuryJdbc, ImageJdbc, PoolTxRunner}
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model._
import org.apache.pekko.pattern.after
import org.apache.pekko.stream.KillSwitches
import org.apache.pekko.stream.scaladsl._
import play.api.libs.json.{Json, Reads, Writes}
import play.api.{Configuration, Logging}
import services.imports.{CommonsFileCheck, FileCheck}
import services.jobs.JobError
import ua.org.wikimedia.wlx.jury.{Image, ImageUtil, ThumbSizes}

import java.awt.RenderingHints
import java.awt.image.{BufferedImage, DataBuffer}
import java.io.{ByteArrayInputStream, ByteArrayOutputStream, File, IOException}
import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicLong, AtomicReference}
import java.util.concurrent.{
  ConcurrentHashMap,
  LinkedBlockingQueue,
  ThreadFactory,
  ThreadPoolExecutor,
  TimeUnit,
  TimeoutException
}
import javax.imageio.{ImageIO, ImageTypeSpecifier}
import javax.inject.{Inject, Singleton}
import scala.collection.mutable.ArrayBuffer
import scala.concurrent.blocking
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal
import scala.util.{Failure, Random, Success, Try}

case class CacheProgress(
    done: Int,
    total: Int,
    errors: Int,
    running: Boolean,
    startedAtMs: Long = 0L,
    elapsedMs: Long = 0L,
    ratePerSec: Double = 0.0,
    etaSeconds: Long = 0L,
    renamed: Int = 0, // renamed on Commons, downloaded under the new name (in done)
    deleted: Int = 0, // deleted on Commons (in done, not in errors)
    failed: Boolean = false, // stopped by an error (logged), not finished
    cached: Int = 0 // of the run's images, those cached before it started (not in total)
)

/** Wikimedia has no file at `url` (HTTP 404): perhaps the file was renamed or deleted on
  * Commons ([[CommonsFileCheck]]). Other failures (429s, decode errors, no Commons url)
  * say nothing of that.
  */
final class ThumbnailNotFound(val url: String) extends Exception(s"Not found: $url")

/** `ImageIO.write` found no JPEG writer for the image (it gives false, having written nothing): a 16-bit grey
  * image, or one with alpha.
  */
final class NoJpegWriter(imageType: Int) extends IOException(s"No JPEG writer for image type $imageType")

/** A download the cache refused, and does not ask for again ([[LocalImageCacheService.refusedUrls]]): too large
  * ([[TooManyBytes]]), or its header declares more than the cache decodes ([[TooManyPixels]]).
  */
class RefusedImage(message: String) extends IOException(message)

/** A download whose header declares more pixels than the cache decodes ([[LocalImageCacheService.withinPixelLimit]]):
  * refused without decoding it.
  */
final class TooManyPixels(url: String) extends RefusedImage(s"Too many pixels declared by $url")

/** A download larger than `wlxjury.thumbs.download-max-bytes`, by its body or by the file's size in the database:
  * refused before it is read in full, or asked for.
  */
final class TooManyBytes(url: String) extends RefusedImage(s"Too many bytes for $url")

object CacheProgress {
  implicit val writes: Writes[CacheProgress] = Json.writes[CacheProgress]
  implicit val reads: Reads[CacheProgress] =
    Json.reads[CacheProgress]
}

/** @param fileCheck asks Commons about a file whose thumbnail can't be downloaded
  * @param retryUnit what one second of a retry's wait after a 429 is ([[retryDelay]]): a second, but in specs
  */
@Singleton
class LocalImageCacheService(
    config: Configuration,
    actorSystem: ActorSystem,
    fileCheck: Option[CommonsFileCheck],
    retryUnit: FiniteDuration = 1.second
)(implicit ec: ExecutionContext)
    extends Logging {

  import LocalImageCacheService._

  @Inject() def this(config: Configuration, actorSystem: ActorSystem, fileCheck: CommonsFileCheck)(implicit
      ec: ExecutionContext
  ) = this(config, actorSystem, Some(fileCheck))

  /** Without asking Commons (specs). */
  def this(config: Configuration, actorSystem: ActorSystem)(implicit ec: ExecutionContext) =
    this(config, actorSystem, None)

  implicit private val system: ActorSystem = actorSystem

  private val localPath = config.get[String]("wlxjury.thumbs.local-path")

  /** The downloads from Wikimedia a second a run makes at most (`wlxjury.thumbs.rate-per-second`): what a switch's
    * time is told from.
    */
  def downloadsPerSecond: Int = ratePerSec

  /** The gate's and the decode pool's settings, checked here: the cache is built at start (the job scheduler, an eager
    * singleton, takes it through its thumbnail handlers), so a value out of its range fails the start.
    */
  private val limits = Limits.from(config, Some(actorSystem.settings.config.getBytes(Limits.MaxToStrictBytesKey)))
  private val parallelism = limits.parallelism
  private val ratePerSec = limits.ratePerSecond
  private val maxAttempts = limits.maxAttempts
  private val ownFileMaxBytes = limits.ownFileMaxBytes
  private val downloadMaxBytes = limits.downloadMaxBytes

  /** The one limit on the downloads from Wikimedia ([[DownloadGate]]): at most `wlxjury.thumbs.fetches` at once, at most
    * [[ratePerSec]] a second, the gallery's misses first, newest first, each miss given up `wlxjury.thumbs.miss-wait`
    * after it started ([[DownloadGate.miss]]).
    */
  private[services] val downloadGate: DownloadGate = new DownloadGate(
    slots = limits.fetches,
    perSecond = ratePerSec,
    missQueue = limits.missQueue,
    missWait = limits.missWait,
    backgroundQueue = DownloadGate.BackgroundQueue,
    nanoTime = () => System.nanoTime(),
    schedule = (delay, run) => { actorSystem.scheduler.scheduleOnce(delay)(run()); () }
  )

  /** Where a miss and a fill decode, scale and encode their source, and write its sizes, off Play's threads
    * ([[fetchAndCacheAll]], [[scaledFromDisk]], [[downloadAndResize]]): `wlxjury.thumbs.decoders` threads (4 by
    * default), the one budget of every decode's memory. A source is decoded and scaled in one task, which answers and
    * then writes the size that is the source itself (a downloaded one: its sharers scale it in the task that decoded
    * it, and that size is written once all of them have answered); the other sizes are encoded and written as tasks of
    * their own, each holding only its scaled image ([[scaleAndAnswer]]). So at most that many sources are held by
    * running tasks, each at most [[LocalImageCacheService.MaxDecodeBytes]] decoded (about 44 MB, by its header: a
    * larger one is refused before it is decoded, [[LocalImageCacheService.withinPixelLimit]]), a task with its scaling
    * at most [[LocalImageCacheService.decodeTaskBytes]] (about 133 MB; at 4, about 530 MB at most, a source of a
    * gallery's widths far less; a scaled image is never larger than its source, [[scale]]). Its queue holds closures,
    * scaled images, bodies read waiting to be decoded (up to `wlxjury.thumbs.download-max-bytes` each: one a miss's
    * download, bounded by the requests in flight, which Play bounds, and one each of a fill's `parallelism` images)
    * and, rarely, the decoded source of a sharer that joined a download already decoded ([[Flight.scaled]]).
    * Idle threads end after a minute.
    */
  private val decodeEc: ExecutionContext = {
    val threads = limits.decoders
    val count = new AtomicInteger
    val factory: ThreadFactory = { (task: Runnable) =>
      val thread = new DecodeThread(this, task, s"$DecodeThreadPrefix${count.incrementAndGet()}")
      thread.setDaemon(true)
      thread
    }
    val pool =
      new ThreadPoolExecutor(threads, threads, 1L, TimeUnit.MINUTES, new LinkedBlockingQueue[Runnable](), factory)
    pool.allowCoreThreadTimeOut(true)
    ExecutionContext.fromExecutor(pool, ex => logger.warn(s"Decode failed: ${q(String.valueOf(ex.getMessage))}"))
  }

  /** The decode pool, but inline on one of its own threads: a sharer's scaling ([[Flight.scaled]]) runs in the task
    * that decoded the source, or, registered once that task has ended, as a task of the pool; never on the thread that
    * registered it, whichever way registering and the decode's end race.
    */
  private[services] val onDecodePoolEc: ExecutionContext = new ExecutionContext {
    def execute(task: Runnable): Unit = Thread.currentThread() match {
      case own: DecodeThread if own.cache eq LocalImageCacheService.this =>
        // reported, not thrown on: a fatal error of one sharer (its answer failed already, [[failing]]) would stop the
        // other sharers of the decode from being called, and leave them waiting for ever
        try task.run()
        catch {
          case NonFatal(ex)  => reportFailure(ex)
          case ex: Throwable => logger.error(s"Fatal error in a decode task: ${ex.getClass.getName}", ex)
        }
      case _ => decodeEc.execute(task)
    }
    def reportFailure(cause: Throwable): Unit = decodeEc.reportFailure(cause)
  }

  private val userAgent =
    headers.RawHeader("User-Agent", userAgentValue(config.getOptional[String]("wlxjury.userAgent.contact")))

  private[services] val wikiBaseUrl =
    config.getOptional[String]("wlxjury.thumbs.wiki-base-url")
      .getOrElse("https://upload.wikimedia.org")

  private[services] val progressMap = new ConcurrentHashMap[Long, CacheProgress]()
  private[services] val roundProgressMap = new ConcurrentHashMap[Long, CacheProgress]()

  /** The cached files by absolute path: [[Cached]], or the [[Claim]] of the write that is writing it
    * ([[saveResized]]).
    */
  private val registry = new ConcurrentHashMap[String, AnyRef]()

  /** A file in [[registry]] that is on disk (or was when the registry learned of it). */
  private object Cached

  /** A file in [[registry]] being written: each write's own, so that it replaces or removes only its own claim.
    * `settled` completes once the write has moved its file in, dropped it or failed ([[writesSettled]]).
    */
  private final class Claim {
    val settled: Promise[Unit] = Promise[Unit]()
  }

  /** How many times each image directory has been evicted ([[evict]]), by absolute path: a write whose source was
    * read before ([[saveResized]]) is dropped. Only evicted directories: a few, those of files replaced on Commons.
    */
  private val evictions = new ConcurrentHashMap[String, AtomicLong]()

  /** Locks of the image directories, shared by hash: an eviction lists and deletes a directory's files while no
    * write moves one in, and a write moves its file in only under the eviction count it started under. Held for
    * a move or a directory's deletions, never for an encode or a download.
    */
  private val dirLocks = Array.fill(64)(new Object)
  private def dirLock(dir: File): AnyRef = dirLocks(Math.floorMod(dir.getAbsolutePath.hashCode, dirLocks.length))

  private val inFlight = new ConcurrentHashMap[String, Flight]()

  /** The urls the cache refused ([[RefusedImage]]): a download that declared more pixels than the cache decodes
    * ([[refuseIfTooLarge]]) or whose body was longer than `download-max-bytes` ([[downloadWithRetry]]). Not
    * downloaded again until the image is evicted ([[evict]]) or the server restarts. One a file of the database, so a
    * few.
    */
  private val refusedUrls = ConcurrentHashMap.newKeySet[String]()

  /** Throws [[TooManyPixels]], `url` remembered ([[refusedUrls]]), if `bytes`' header declares more pixels than the
    * cache decodes ([[LocalImageCacheService.declaredSize]], [[LocalImageCacheService.withinDecodeLimit]]); throws,
    * not remembering it, if their header can't be read (a broken answer, perhaps not the next one); before they are
    * decoded or cached as they came.
    */
  private def refuseIfTooLarge(url: String, bytes: Array[Byte]): Unit =
    declaredSize(new ByteArrayInputStream(bytes)) match {
      case Success(Some(declared)) if !declared.decodable =>
        refusedUrls.add(url)
        logger.warn(s"image_refused_pixels host=${Try(Uri(url).authority.host.address()).getOrElse("?")}")
        throw new TooManyPixels(url)
      case Failure(ex) => throw new IOException(s"Unreadable image header from $url", ex)
      case Success(_)  => ()
    }

  /** A download from Wikimedia that the concurrent callers for its url share ([[inFlight]]), and
    * its image, decoded once, by the first of them that scales it: every caller that holds the
    * flight shares both, also once it has left [[inFlight]]. The callers only read the image,
    * scaling it down ([[cascadeScale]]) and writing it.
    *
    * @param evictionsAtStart the image's [[evictionCount]] when the download started: its writes are dropped if
    *                         the image is evicted since
    */
  private final class Flight(url: String, val evictionsAtStart: Long, val download: Future[Array[Byte]]) {
    lazy val decoded: Future[BufferedImage] = {
      // completed in the task that decodes it, not linked to it afterwards (as a future returned to `transformWith`
      // is): its sharers' callbacks run in that task, however soon the decode ends
      val image = Promise[BufferedImage]()
      download.onComplete {
        case Failure(ex)    => image.tryFailure(ex): Unit // at once, not behind the pool's queue
        case Success(bytes) =>
          decodeEc.execute { () =>
            val held = ArrayBuffer.empty[Resized]
            heldUntilAnswered.set(held)
            try
              failing(image) {
                refuseIfTooLarge(url, bytes)
                decodes.incrementAndGet()
                val img = Option(decodeBytes(bytes))
                  .getOrElse(throw new Exception(s"Could not decode image from $url"))
                image.success(img): Unit // the sharers registered by now answer in here, inline, holding their writes back
              }
            finally {
              heldUntilAnswered.remove()
              try runHeld(held) // the size that is the source, once every sharer has answered
              finally decodeEnded()
            }
          }
      }(ExecutionContext.parasitic)
      image.future
    }

    /** `f` of the decoded image, in the task that decoded it (its sharers registered by then, one after another), so
      * the image is held only on a thread of the pool; on the pool if it was decoded already (a sharer that came late,
      * which holds the image while its task waits); a failure at once. A sharer answers from within `f`, before `f`
      * ends ([[scaleAndAnswer]]); in the task that decoded the image, the write of the size that is the source waits
      * until every sharer has answered ([[afterAnswers]]).
      */
    def scaled[T](f: BufferedImage => T): Future[T] =
      decoded.transformWith {
        case Failure(ex)  => Future.failed(ex) // at once, not behind the pool's queue
        case Success(img) => Future(f(img))(onDecodePoolEc)
      }(ExecutionContext.parasitic)
  }

  /** A write of `file` starts, on the thread that writes it ([[saveResized]]): a spec holds it. */
  private[services] def writing(file: File): Unit = ()

  /** The task that decoded a download has ended, its sharers answered and its held writes run ([[Flight.decoded]]):
    * a spec sees what ran in it.
    */
  private[services] def decodeEnded(): Unit = ()

  /** The held writes ([[Resized.writeHeld]]) of the sharers answered in the task that decoded their download
    * ([[Flight.decoded]]): run once all of them have answered, so that none waits for another one's write.
    */
  private val heldUntilAnswered = new ThreadLocal[ArrayBuffer[Resized]]

  /** `resized`'s held writes, now, or, in the task that decoded a download, once all its sharers have answered. */
  private def afterAnswers(resized: Resized): Unit = Option(heldUntilAnswered.get) match {
    case Some(held) => held += resized: Unit
    case None       => resized.writeHeld()
  }

  /** The held writes of each of `held`, in turn; if one throws, the claims of those after it are released. */
  private def runHeld(held: Iterable[Resized]): Unit = {
    val rest = held.iterator
    try rest.foreach(_.writeHeld())
    finally rest.foreach(_.releaseHeld())
  }

  /** `body`, failing `promise` with what it throws, a fatal error too, which it then throws on: `Future.apply` and
    * `Try` leave a fatal error's promise pending, and a request, a fill or a miss waiting for a write would wait for
    * ever.
    */
  private def failing(promise: Promise[_])(body: => Unit): Unit =
    try body
    catch {
      case NonFatal(ex)  => promise.tryFailure(ex): Unit
      case ex: Throwable =>
        promise.tryFailure(ex)
        throw ex
    }

  /** A task on `on` that completes its future with `body`'s result, or with what it throws ([[failing]]). */
  private def task(on: ExecutionContext)(body: => Unit): Future[Unit] = {
    val done = Promise[Unit]()
    on.execute(() => failing(done)(done.trySuccess(body): Unit))
    done.future
  }

  /** The downloads under way that misses share ([[Flight]]; specs). */
  private[services] def inFlightCount: Int = inFlight.size

  /** The downloads [[fetchAndCacheAll]] has decoded (specs). */
  private val decodes = new AtomicInteger(0)
  private[services] def decodeCount: Int = decodes.get

  private[services] def registrySize: Int = registry.size()
  private[services] def registryContains(file: File): Boolean =
    registry.containsKey(file.getAbsolutePath)

  def fileIfCached(image: Image, px: Int): Option[File] = {
    val file = localFile(image, px)
    if (registry.containsKey(file.getAbsolutePath)) Some(file) else None
  }

  /** Whether the image's thumbnail `px` wide is cached, or scaled from a cached size: no
    * wider than all the sizes a miss on it fills ([[missWidths]]), or the file itself at its own width
    * ([[ownWidth]]). A wider one (the large view's) is not.
    */
  def cacheable(image: Image, px: Int): Boolean = missWidths(image, px).exists(_ >= px) || ownWidth(image).contains(px)

  /** The image `requestedPx` wide, caching the sizes of its scheme on the way ([[missWidths]]: the legacy set if it
    * is one of its widths, else the standard one): scaled from a cached size of either scheme if one is wide enough
    * ([[localSource]]), else from Wikimedia. A size wider than all of them (the large view's, [[cacheable]]) is
    * fetched on its own and not cached: as Wikimedia sends it, if it is one of its sizes or the file itself, else
    * scaled. The file's own width, where the pages link the file itself, is the file itself, cached ([[ownWidth]],
    * [[fetchOwn]]).
    *
    * Concurrent callers for the same Wikimedia url (a page asks for several widths of a file at
    * once) share one download and, those that scale it, one decoded image ([[Flight]]): the
    * file is decoded once, not once a width.
    *
    * The answer goes out once the requested size is scaled and encoded; the other sizes are encoded and written as
    * tasks of their own on the decode pool, holding only their scaled image ([[scaleAndAnswer]]), their failures
    * logged, not thrown, and dropped if the image is evicted after its source was read ([[saveResized]]). A miss on a
    * file whose writes are still under way waits for them first ([[writesSettled]]), so it finds their files and asks
    * Wikimedia nothing. Fails if the requested size can't be written as a JPEG ([[NoJpegWriter]]).
    */
  def fetchAndCacheAll(image: Image, requestedPx: Int): Future[Array[Byte]] =
    if (ownWidth(image).contains(requestedPx)) fetchOwn(image, requestedPx)
    else fetchThumbnail(image, requestedPx)

  /** [[fetchAndCacheAll]] of a thumbnail: any width but the file's own ([[ownWidth]]). */
  private def fetchThumbnail(image: Image, requestedPx: Int): Future[Array[Byte]] = {
    val evictionsAtRead = evictionCount(image) // before a cached source is read
    val widths = missWidths(image, requestedPx)
    val cacheable = widths.exists(_ >= requestedPx)
    val WikimediaSource(sourcePx, urlOpt, original) = source(image, if (cacheable) widths.max else requestedPx)
    val passOn = !cacheable && (sourcePx == requestedPx || original)
    val fill = if (cacheable) Some(widths) else None

    // the cached sources looked up here (the registry and a stat, no decode); only one to decode goes to the pool, so
    // a cold miss reaches the gate at once, in the order it came
    def fromCache(): Future[Option[Array[Byte]]] = {
      val cached = if (cacheable) localSourceFiles(image, widths, requestedPx).toList else Nil
      if (cached.isEmpty) Future.successful(None)
      else
        onDecodePool[Option[Array[Byte]]] { answer =>
          // decoded and scaled in one task: the source is held only while this thread works on it
          decodedFirst(cached) match {
            case None                      => answer(None)
            case Some((localPx, localImg)) =>
              try scaleAndAnswer(image, localImg, localPx, requestedPx, evictionsAtRead, fill)(b => answer(Some(b)))
              finally sourceLetGo()
          }
        }
    }

    val settled = if (cacheable) writesSettled(image, widths) else Future.unit
    val looked =
      if (settled.isCompleted) fromCache()
      else // at most `miss-wait` (a write that never ends), then it goes on: the cache, else Wikimedia
        downloadGate.untilDeadline(downloadGate.miss(), settled).flatMap(_ => fromCache())(ExecutionContext.parasitic)
    looked.flatMap {
      case Some(bytes) => Future.successful(bytes)
      case None        =>
        urlOpt match {
          case None =>
            Future.failed(new Exception(s"No cacheable URL for ${image.title}"))
          case Some(url) if knownTooLarge(image, url, original) => Future.failed(new TooManyBytes(url))
          case Some(url)                                        =>
            val flight = sharedFlight(url, image)
            // as Wikimedia sent it only if of a type the proxy serves ([[imageType]])
            if (passOn) flight.download.filter(imageType(_).isDefined)(ExecutionContext.parasitic)
            else scaledFrom(flight, image, sourcePx, requestedPx, fill)
        }
    }(ExecutionContext.parasitic)
  }

  /** The download of `url` that the concurrent misses on it share ([[inFlight]]): only one HTTP request fires, and
    * its image is decoded once ([[Flight]]). Its deadline is a fresh one, from when it is asked for: one from before
    * the wait for writes could have passed, and fail the flight, and every sharer's download with it, at once.
    */
  private def sharedFlight(url: String, image: Image): Flight =
    inFlight.computeIfAbsent(url,
      (_: String) =>
        new Flight(url, evictionCount(image),
          downloadWithRetry(url, attempt = 1, priority = downloadGate.miss())
            .flatMap {
              case None    => Future.failed(new Exception(s"Failed to download $url"))
              case Some(b) => Future.successful(b)
            }(ExecutionContext.parasitic)
            // on Play's context, not inside computeIfAbsent: a download failed at once (a url not
            // fetchable) would remove its flight from within its own insertion
            .andThen { case _ => inFlight.remove(url) }(ec))
    )

  /** `requestedPx` of the flight's source `sourcePx` wide, scaled on the decode pool and the sizes of `fill` cached
    * on the way ([[scaleAndAnswer]]): answered from within the sharer's task, which then goes on to write the size
    * that is the source.
    */
  private def scaledFrom(flight: Flight, image: Image, sourcePx: Int, requestedPx: Int,
      fill: Option[Seq[Int]]): Future[Array[Byte]] = {
    val answer = Promise[Array[Byte]]()
    flight.scaled { img =>
      failing(answer) {
        sourceTaken()
        try scaleAndAnswer(image, img, sourcePx, requestedPx, flight.evictionsAtStart, fill)(answer.trySuccess)
        finally sourceLetGo()
      }
    }.failed.foreach(answer.tryFailure)(ExecutionContext.parasitic)
    answer.future
  }

  /** The file itself at its own width `px` ([[ownWidth]], the own-gallery plan's Q3: what a tile shows is cached
    * here): from the cache, else downloaded once from Wikimedia as a miss, through the [[downloadGate]] (its limits,
    * its deadline and its retries), and cached beside its thumbnails. As it came if it is a JPEG, PNG, GIF or WebP by
    * its first bytes ([[imageType]]) of at most `wlxjury.thumbs.own-file-max-bytes`; else (larger: an animated GIF or
    * a PNG can be megabytes at a small size; or of another type) decoded on the decode pool and cached as a JPEG at
    * its own width, as a thumbnail is ([[scaleAndAnswer]]), or failed if it can't be decoded, which the proxy answers
    * as any failed fetch. The misses on the file's thumbnails that take the file as their source share the download
    * ([[sharedFlight]]). A miss whose writes are under way waits for them first, as a thumbnail's
    * ([[writesSettled]]).
    */
  private def fetchOwn(image: Image, px: Int): Future[Array[Byte]] = {
    val settled = writesSettled(image, Seq(px))
    val looked =
      if (settled.isCompleted) Future.unit
      else downloadGate.untilDeadline(downloadGate.miss(), settled)
    looked.flatMap { _ =>
      fileIfCached(image, px).filter(_.exists()) match {
        // as written here: of a type the cache serves, else (a file put there by hand) not served
        case Some(file) =>
          Future(blocking(Files.readAllBytes(file.toPath))).filter(imageType(_).isDefined)(ExecutionContext.parasitic)
        case None =>
          source(image, px) match {
            case WikimediaSource(_, Some(url), true) if knownTooLarge(image, url, original = true) =>
              Future.failed(new TooManyBytes(url))
            case WikimediaSource(_, Some(url), true) =>
              val flight = sharedFlight(url, image)
              flight.download.flatMap { bytes =>
                if (bytes.length <= ownFileMaxBytes && imageType(bytes).isDefined)
                  // its header checked as a decode's would be: the cache decodes it once the file is deleted on
                  // Commons ([[scaledFromDisk]])
                  Future.fromTry(Try(refuseIfTooLarge(url, bytes))).map { _ =>
                    storeOwn(image, px, bytes, flight.evictionsAtStart)
                    bytes
                  }(ExecutionContext.parasitic)
                else scaledFrom(flight, image, px, px, Some(Seq(px)))
              }
            case _ => Future.failed(new Exception(s"No cacheable URL for ${image.title}"))
          }
      }
    }(ExecutionContext.parasitic)
  }

  /** Caches the file itself `px` wide as it came ([[fetchOwn]]): written on the decode pool, off Play's threads, as
    * a thumbnail is ([[saveResized]]'s claim, temp file and move), unless another write has claimed it; a failed
    * write is logged.
    */
  private def storeOwn(image: Image, px: Int, bytes: Array[Byte], startedUnder: Long): Unit = {
    val file = localFile(image, px)
    claim(file).foreach { own =>
      task(decodeEc) {
        file.getParentFile.mkdirs()
        writeFile(file, own, startedUnder)(tmp => Files.write(tmp.toPath, bytes): Unit)
      }.failed.foreach(ex => logger.warn(s"Failed to write ${q(file.getName)}: ${q(String.valueOf(ex.getMessage))}"))(
        ExecutionContext.parasitic)
    }
  }

  /** `requestedPx` of `sourceImg` given to `answer` as soon as it is scaled and encoded, the sizes of `fill` (if a
    * cacheable request) scaled from the source in this task and encoded and written as tasks of their own on the
    * decode pool, each holding only its scaled image. A size that is the source itself is written after the answer,
    * in this task (it would hold the source in the pool's queue), also if the answer failed, and in the task that
    * decoded a download once all its sharers have answered ([[afterAnswers]]). A failed cascade is logged, and the
    * requested size scaled directly.
    */
  private def scaleAndAnswer(image: Image, sourceImg: BufferedImage, sourcePx: Int, requestedPx: Int,
      evictionsAtRead: Long, fill: Option[Seq[Int]])(answer: Array[Byte] => Unit): Unit = {
    val resized = fill.flatMap { widths =>
      try Some(saveResized(image, sourceImg, sourcePx, Some(requestedPx), Some(evictionsAtRead), Some(widths), decodeEc,
          heldSource = Some(sourceImg)))
      catch {
        case ex: Exception =>
          logger.warn(s"Cascade failed for ${q(image.title)}: ${q(String.valueOf(ex.getMessage))}")
          None
      }
    }
    // no wider than the source as it decoded: a file replaced on Commons by a narrower one is answered at its own width
    def direct = scale(sourceImg, math.min(requestedPx, sourceImg.getWidth))
    try answer(jpegBytes(resized.flatMap(_.requested).getOrElse(direct)))
    finally resized.foreach(afterAnswers)
  }

  /** A task on the decode pool that gives its result to the function it is passed, then may go on working: the
    * future completes with that result, or with the task's failure if it gave none.
    */
  private def onDecodePool[T](work: (T => Unit) => Unit): Future[T] = {
    val result = Promise[T]()
    decodeEc.execute(() => failing(result)(work(t => result.trySuccess(t): Unit)))
    result.future
  }

  /** Done when the writes under way of the image's `widths`, or of any width cached in either scheme, are: moved in,
    * dropped or failed. At once if none is. A miss waits for them before it looks for a cached source.
    */
  private[services] def writesSettled(image: Image, widths: Seq[Int]): Future[Unit] = {
    val pending = (widths ++ anySchemeWidths(image)).distinct.flatMap { px =>
      registry.get(localFile(image, px).getAbsolutePath) match {
        case claim: Claim if !claim.settled.isCompleted => Some(claim.settled.future)
        case _                                          => None
      }
    }
    pending.foldLeft(Future.unit)((all, one) => all.flatMap(_ => one)(ExecutionContext.parasitic))
  }

  /** The narrowest cached size of the image, of either scheme ([[cachedWidths]], [[standardCachedWidths]]), no
    * narrower than `atLeast` and than all the `widths` not cached: those can be scaled from it, without asking
    * Wikimedia, and the wider ones are not scaled again. None if none is that wide: only then is Wikimedia asked.
    */
  private def localSourceFile(image: Image, widths: Seq[Int], atLeast: Int = 0): Option[(Int, File)] =
    localSourceFiles(image, widths, atLeast).nextOption()

  /** The cached sizes [[localSourceFile]] may scale from, narrowest first. */
  private def localSourceFiles(image: Image, widths: Seq[Int], atLeast: Int): Iterator[(Int, File)] = {
    def onDisk(px: Int) = fileIfCached(image, px).filter(_.exists())
    val needed = (widths.filter(onDisk(_).isEmpty) :+ atLeast).max
    anySchemeWidths(image).iterator.filter(_ >= needed).flatMap(px => onDisk(px).map(px -> _))
  }

  /** The widths cached in either scheme, narrowest first. */
  private def anySchemeWidths(image: Image): Seq[Int] =
    (cachedWidths(image) ++ standardCachedWidths(image)).distinct.sorted

  /** The narrowest of [[localSourceFiles]] that can be read, decoded. None if none can. */
  private def localSource(image: Image, widths: Seq[Int], atLeast: Int = 0): Option[(Int, BufferedImage)] =
    decodedFirst(localSourceFiles(image, widths, atLeast))

  /** The first of `files` (width, file) that can be read, decoded. None if none can. */
  private def decodedFirst(files: IterableOnce[(Int, File)]): Option[(Int, BufferedImage)] =
    files.iterator.flatMap { case (px, file) =>
      Try(readImage(file)).toOption.flatMap(Option(_)).map(px -> _)
    }.nextOption()

  /** A miss has scaled its cached source and lets it go: with [[readImage]], a spec counts the sources held at once. */
  private[services] def sourceLetGo(): Unit = ()

  /** A sharer of a download starts scaling its decoded source ([[Flight.scaled]]); [[sourceLetGo]] once it is done. */
  private[services] def sourceTaken(): Unit = ()

  /** A cached file, decoded ([[localSource]]); null if it can't be (`ImageIO.read`), or if its header declares more
    * pixels than the cache decodes ([[LocalImageCacheService.withinPixelLimit]]). A spec sees where it runs.
    */
  private[services] def readImage(file: File): BufferedImage =
    if (withinPixelLimit(file)) ImageIO.read(file) else null

  /** A download, decoded (`ImageIO.read`), its header checked before ([[refuseIfTooLarge]]); null if it can't be. A
    * spec sees where it runs: on the decode pool, a miss's and a fill's alike.
    */
  private[services] def decodeBytes(bytes: Array[Byte]): BufferedImage = ImageIO.read(new ByteArrayInputStream(bytes))

  /** Deletes the image's cached sizes, as of a version of the file that Commons has
    * replaced ([[FileCheck.Changed]]): under the same url, they would be served instead of
    * the new version's, and scaled from.
    *
    * A write of the old version not yet moved in is dropped ([[saveResized]]): under the directory's lock, which
    * a write holds while it checks the count and moves its file in (so this waits only for a move under way), the
    * files are unregistered and deleted, and the eviction count goes up last. A reader of the count (it takes no
    * lock) that sees the new count sees the files gone; one that saw the old count, and perhaps an old file, has
    * its writes dropped at their move. The writes' claims of the image's sizes go too, so that the new version's
    * writes can claim them.
    */
  def evict(image: Image): Unit =
    imageDir(image).foreach { dir =>
      dirLock(dir).synchronized {
        evicting(image)
        val listed = Option(dir.listFiles()).toSeq.flatten.filter(_.isFile)
        (anySchemeWidths(image).map(localFile(image, _)) ++ listed).foreach(file => registry.remove(file.getAbsolutePath))
        listed.foreach(file => Try(Files.deleteIfExists(file.toPath)))
        evictions.computeIfAbsent(dir.getAbsolutePath, _ => new AtomicLong).incrementAndGet() // last: see above
      }
      // the new version's downloads are checked afresh
      val thumbs = wikiThumbUrl(image, 1).map(u => u.substring(0, u.lastIndexOf('/') + 1))
      val original = originalUrl(image)
      refusedUrls.removeIf(u => original.contains(u) || thumbs.exists(u.startsWith)): Unit
    }

  /** Called by [[evict]] under the directory's lock, before it touches the files: a spec reads the image there. */
  private[services] def evicting(image: Image): Unit = ()

  /** The directory of the image's cached sizes; none without a Commons url. */
  private def imageDir(image: Image): Option[File] =
    wikiThumbUrl(image, 1).map(_ => localFile(image, 1).getParentFile)

  /** The widths of the image's thumbnails on disk, narrowest first, at most [[Global.maxThumbnailPx]]: from one
    * `Files.list` of its directory, not the widths either scheme lists. For a file deleted on Commons, whose
    * thumbnails can't be fetched again: what its pages may ask for (the own-gallery plan §3.5), which the proxy serves
    * from the disk too ([[fileOnDisk]], [[scaledFromDisk]]), also before the registry is read after a start. Only the
    * files named as the cache names that width today ([[localFile]]): one named by an older rule (a TIFF's `page1-`
    * before `lossy-page1-`, a long title's `thumbnail.jpg`) can't be opened at its width, so it is not listed. None if
    * its directory can't be read.
    */
  def widthsOnDisk(image: Image): Seq[Int] =
    imageDir(image).toSeq.flatMap { dir =>
      Try {
        val stream = Files.list(dir.toPath)
        try
          stream.iterator().asScala.filter(p => Files.isRegularFile(p)).flatMap { p =>
            val name = p.getFileName.toString
            // only a name the cache gives the width today: one of an older rule can't be opened at it
            thumbnailPx(name).filter(px => localFile(image, px).getName == name)
          }.toVector
        finally stream.close()
      }.getOrElse(Vector.empty)
    }.filter(_ <= Global.maxThumbnailPx).distinct.sorted

  /** The image's thumbnail `px` wide on disk, by the disk, not the registry: so also before [[initRegistry]] has read
    * it after a start. None without a Commons url.
    */
  def fileOnDisk(image: Image, px: Int): Option[File] = imageDir(image).map(_ => localFile(image, px)).filter(_.isFile)

  /** A file deleted on Commons `px` wide, scaled from its thumbnails on disk alone ([[widthsOnDisk]], the own-gallery
    * plan §3.5): from the narrowest at least that wide that can be read, caching the widths a miss on it fills
    * ([[missWidths]]) no wider than that one. Wikimedia is not asked: the file is gone there. None if no thumbnail on
    * disk is that wide, or none of those can be read. Until [[initRegistry]] has read the disk after a start, a write
    * claims a width already on disk too, so a width may be written again once, from a wider source.
    */
  def scaledFromDisk(image: Image, px: Int): Future[Option[Array[Byte]]] =
    // decoded, scaled and encoded in one task on the decode pool, as a miss's source ([[scaleAndAnswer]])
    onDecodePool[Option[Array[Byte]]] { answer =>
      val evictionsAtRead = evictionCount(image) // before the source is read
      decodedFirst(widthsOnDisk(image).iterator.filter(_ >= px).map(w => w -> localFile(image, w))) match {
        case None                  => answer(None)
        case Some((sourcePx, img)) =>
          try scaleAndAnswer(image, img, sourcePx, px, evictionsAtRead, Some(missWidths(image, px)))(b => answer(Some(b)))
          finally sourceLetGo()
      }
    }

  /** [[widthsOnDisk]] of each of the files deleted on Commons among `files`, by page id: one directory listed per
    * file deleted, none for the others. Only those narrower than the file (unless only thumbnails show it,
    * [[Image.thumbnailOnly]]): a page links a width no narrower to the file itself ([[Global.resizeToPx]]), gone from
    * Commons; so none for a file of unknown width, shown as a grey box.
    */
  def widthsOnDiskOfDeleted(files: Seq[ImageJdbc.StoredFile]): Map[Long, Seq[Int]] =
    files.filter(_.deletedAt.isDefined).map { f =>
      f.image.pageId -> widthsOnDisk(f.image).filter(px => px < f.image.width || f.image.thumbnailOnly)
    }.toMap

  /** How many times the image's directory has been evicted ([[evict]]). */
  private[services] def evictionCount(image: Image): Long = imageDir(image).fold(0L)(evictionCount)

  private def evictionCount(dir: File): Long = Option(evictions.get(dir.getAbsolutePath)).fold(0L)(_.get)

  private[services] def initRegistry(): Future[Unit] = Future {
    val root = new File(localPath)
    if (root.exists()) {
      val stream = Files.walk(root.toPath)
      try stream.iterator().asScala
          .filter(p => Files.isRegularFile(p))
          .foreach { p =>
            val name = p.getFileName.toString
            if (name.startsWith(".tmp-"))
              Files.deleteIfExists(p) // stale temp file from a prior crash
            else if (name != SizesMarker)
              registry.put(p.toAbsolutePath.toString, Cached)
          }
      finally stream.close()
      logger.info(s"Registry initialized with ${registry.size()} cached files")
    }
  }

  /** The file in the cache's root naming the sizes cached ([[cachedSizes]]) once the files of
    * other sizes are deleted ([[cleanUpUnusedSizes]]). In the cache, not in the config or the
    * database, it goes with the files: a copied or restored cache keeps it, a new cache has
    * its own.
    */
  private[services] val SizesMarker = ".cache-sizes"

  /** The sizes cached, of both schemes (the own-gallery plan §3.5): the legacy boxes ([[Global.thumbnailBoxes]]), the
    * standard widths ([[Global.standardWidths]]) and the cap ([[Global.maxThumbnailPx]]). When they change, the
    * files of sizes in neither are deleted once ([[cleanUpUnusedSizes]]); "v2" is the cleanup that keeps both
    * schemes, the files of files deleted on Commons and every directory's widest file.
    */
  private[services] val cachedSizes: String =
    "v2 legacy=" + Global.thumbnailBoxes.map { case (x, y) => s"${x.fold("*")(_.toString)}x$y" }.mkString(",") +
      " standard=" + (Global.standardWidthsBase :+ Global.standardPanoramaPx).mkString(",") +
      s" max${Global.maxThumbnailPx}"

  /** The files deleted on Commons ([[ImageJdbc.deletedOnCommons]]), whose directories the cleanup never touches: their
    * thumbnails can't be fetched again (the own-gallery plan's Q6).
    */
  private[services] def deletedFiles(): Seq[Image] = PoolTxRunner.read(implicit s => ImageJdbc.deletedOnCommons())

  /** Deletes the files of sizes in neither scheme ([[unusedFiles]]), unless the [[SizesMarker]] says it was done for
    * these sizes; then writes the marker. One image directory at a time, after [[initRegistry]], not delaying it.
    * Interrupted, it runs again at the next start.
    *
    * Fails closed: the directories of the files deleted on Commons ([[deletedFiles]]) are read before the first file
    * is deleted, and skipped; if that read fails, nothing is deleted and no marker is written (the future fails), so
    * it runs again at the next start. A cache with nothing to delete (a new one) doesn't read them.
    */
  private[services] def cleanUpUnusedSizes(): Future[Unit] = Future(blocking {
    val root = new File(localPath)
    val marker = new File(root, SizesMarker)
    val done = Try(new String(Files.readAllBytes(marker.toPath), UTF_8).trim).toOption.contains(cachedSizes)
    if (root.exists() && !done) {
      logger.info(s"Deleting the cached files of sizes no longer cached: other than $cachedSizes")
      val startMs = System.currentTimeMillis()
      lazy val deletedDirs: Set[String] = deletedFiles().flatMap(imageDir).map(_.getAbsolutePath).toSet
      val dirs = {
        val stream = Files.walk(root.toPath)
        try stream.iterator().asScala.filter(p => Files.isDirectory(p)).toVector
        finally stream.close()
      }
      val walkedMs = System.currentTimeMillis() - startMs
      var listed = 0L
      var skipped = 0
      var failed = 0
      val deleted = dirs.map { dir =>
        val files = {
          val stream = Files.list(dir)
          try stream.iterator().asScala.filter(p => Files.isRegularFile(p)).toVector
          finally stream.close()
        }
        listed += files.size
        val unused = unusedFiles(files)
        if (unused.isEmpty) 0
        else if (deletedDirs.contains(dir.toAbsolutePath.toString)) { skipped += 1; 0 }
        else
          unused.count { p =>
            Try(Files.deleteIfExists(p)) match {
              case Success(removed) =>
                // a file on disk only, never a write's claim
                if (removed) registry.remove(p.toAbsolutePath.toString, Cached)
                removed
              case Failure(_) =>
                failed += 1
                false
            }
          }
      }.sum
      val tmp = File.createTempFile(".tmp-", ".marker", root)
      Files.write(tmp.toPath, cachedSizes.getBytes(UTF_8))
      // A failed move (e.g. on Windows, if the marker is being replaced at the same moment) leaves no temp file
      try Files.move(tmp.toPath, marker.toPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      finally Files.deleteIfExists(tmp.toPath)
      logger.info(
        s"Deleted $deleted cached files of sizes no longer cached of $listed files in ${dirs.size} directories " +
          s"($skipped of files deleted on Commons skipped, $failed failed to delete), in ${System.currentTimeMillis() - startMs} ms " +
          s"(the walk $walkedMs ms)"
      )
    }
  })

  /** Of one image directory's files, those of widths in neither scheme ([[Global.standardWidths]], the legacy widths
    * of the image's proportions, within rounding), and those wider than [[Global.maxThumbnailPx]] (a panorama's,
    * cached before the cap), but one: its widest file within the cap, else (all are wider) its narrowest, is kept
    * whatever its width, since it may be the only copy of a file deleted on Commons and not yet marked (the
    * own-gallery plan §3.5, C2). The legacy widths come from the widest file's proportions only, never from its width:
    * a directory of standard files only is not that of an image as narrow as its widest. A directory whose widest
    * file or kept file can't be read is kept.
    */
  private def unusedFiles(files: Seq[Path]): Set[Path] = {
    val sizes = files.flatMap(p => thumbnailPx(p.getFileName.toString).map(p -> _))
    if (sizes.isEmpty) Set.empty
    else {
      val (capped, wider) = sizes.partition(_._2 <= Global.maxThumbnailPx)
      val kept = if (capped.nonEmpty) capped.maxBy(_._2)._1 else wider.minBy(_._2)._1
      val standard = (Global.standardWidthsBase :+ Global.standardPanoramaPx).toSet
      val widest = sizes.maxBy(_._2)._1
      // the kept file read too when it is not the widest (a panorama's cached before the cap): kept, it must be one
      imageSize(widest).filter(_ => kept == widest || imageSize(kept).isDefined).toSeq.flatMap { case (width, height) =>
        // as wide as no box caps: the widths of the proportions alone
        val legacy =
          Global.thumbnailWidths(LegacyProbeWidth, math.max(1, (LegacyProbeWidth.toLong * height / width).toInt))
        sizes.collect {
          case (p, px)
              if p != kept && (px > Global.maxThumbnailPx ||
                !(standard.contains(px) || legacy.exists(w => math.abs(w - px) <= 2 + w / 100))) => p
        }
      }.toSet
    }
  }

  /** The width and height in an image file's header, without decoding the image. */
  private def imageSize(path: Path): Option[(Int, Int)] =
    declaredSize(path.toFile).toOption.flatten.map(d => (d.width, d.height))

  def progress(contestId: Long): CacheProgress =
    Option(progressMap.get(contestId)).getOrElse(CacheProgress(0, 0, 0, running = false))

  def progressForRound(roundId: Long): CacheProgress =
    Option(roundProgressMap.get(roundId)).getOrElse(CacheProgress(0, 0, 0, running = false))

  def startDownload(contestId: Long): Unit = {
    val shouldStart = new AtomicBoolean(false)
    progressMap.compute(contestId,
      (_, prev) => {
        val cur = Option(prev).getOrElse(CacheProgress(0, 0, 0, running = false))
        if (cur.running) cur else { shouldStart.set(true); cur.copy(running = true) }
      })
    if (!shouldStart.get()) return
    Try(contestDownload(contestId)) match {
      case Success(Download(images, sizes)) => runDownload(contestId, images.filter(downloadable), sizes)
      case Failure(ex)                      =>
        logger.warn(s"Failed to load images for contest $contestId", ex)
        progressMap.put(contestId, CacheProgress(0, 0, 0, running = false, failed = true))
    }
  }

  def startDownloadForRound(contestId: Long, roundId: Long): Unit = {
    val shouldStart = new AtomicBoolean(false)
    roundProgressMap.compute(roundId,
      (_, prev) => {
        val cur = Option(prev).getOrElse(CacheProgress(0, 0, 0, running = false))
        if (cur.running) cur else { shouldStart.set(true); cur.copy(running = true) }
      })
    if (!shouldStart.get()) return
    Try(roundDownload(contestId, roundId)) match {
      case Success(Download(images, sizes)) =>
        val filtered = images.filter(downloadable)
        // no images: a run that ended at once, 0 to download and 0 cached ("nothing to download")
        if (filtered.isEmpty)
          roundProgressMap.put(roundId, CacheProgress(0, 0, 0, running = false, startedAtMs = System.currentTimeMillis()))
        else runDownloadForRound(contestId, roundId, filtered, sizes)
      case Failure(ex) =>
        logger.warn(s"Failed to load images for round $roundId", ex)
        roundProgressMap.put(roundId, CacheProgress(0, 0, 0, running = false, failed = true))
    }
  }

  /** The contest's files and its size scheme, which "Download images locally" fills them at (it never switches it:
    * the own-gallery plan's Q8), in one read.
    */
  private[services] def contestDownload(contestId: Long): Download =
    PoolTxRunner.read(implicit s => Download(ImageJdbc.findByContestId(contestId), ContestJuryJdbc.thumbSizes(contestId)))

  /** The round's files and its contest's size scheme, as [[contestDownload]]. */
  private[services] def roundDownload(contestId: Long, roundId: Long): Download =
    PoolTxRunner.read(implicit s => Download(ImageJdbc.byRound(roundId), ContestJuryJdbc.thumbSizes(contestId)))

  private def downloadable(img: Image): Boolean =
    img.isImage && img.url.isDefined && img.width > 0 && img.height > 0

  /** What switching the files `images` to the standard sizes costs ([[services.ThumbSwitchHandler]]), read from the
    * registry, not the disk: the files whose standard set ([[filledWidths]]) is not all cached; of them, those it
    * scales here from a cached width of either scheme wide enough ([[localSourceFile]]'s rule) and those it downloads;
    * and the bytes the missing widths add, at about [[SwitchBytesPerPixel]]. None while the registry is still read at
    * the start: nothing to count from yet.
    */
  def switchCost(images: Seq[Image]): Option[SwitchCost] =
    Option.when(registryReady.isCompleted) {
      def cached(image: Image, px: Int) = registry.containsKey(localFile(image, px).getAbsolutePath)
      images.filter(i => downloadable(i) && CommonsFileCheck.isCommonsFile(i)).foldLeft(SwitchCost()) { (cost, image) =>
        val missing = filledWidths(image, ThumbSizes.Standard).filterNot(cached(image, _))
        if (missing.isEmpty) cost
        else {
          val scaled = anySchemeWidths(image).exists(px => px >= missing.max && cached(image, px))
          val pixels = missing.map(px => px.toLong * math.max(1L, px.toLong * image.height / image.width)).sum
          cost.copy(
            files = cost.files + 1,
            downloads = cost.downloads + (if (scaled) 0 else 1),
            bytes = cost.bytes + (pixels * SwitchBytesPerPixel).toLong
          )
        }
      }
    }

  /** Fills the standard set of each of `images` that lacks one ([[fill]] of [[filledWidths]] in
    * [[ThumbSizes.Standard]]): the switch's steps ([[services.ThumbSwitchHandler]]).
    */
  def fillStandard(images: Seq[Image], logLabel: String): FillRun =
    fill(images, filledWidths(_, ThumbSizes.Standard), logLabel)

  /** Fills the widths `widthsOf` gives each of `images` (narrowest first, each narrower than the file), those it lacks,
    * once the registry is read: of the files [[switchCost]] counts (a Commons file of known size), those with a cached
    * width wide enough first, scaled here, then the others downloaded through the [[downloadGate]], as a "Download images
    * locally" run. A file whose thumbnail Wikimedia doesn't have is checked on Commons as that run checks it
    * ([[afterFailedDownload]]): a renamed one filled under its new name, a deleted one marked so; any other failure
    * is counted, not thrown, and logged with `logLabel` (the job's ids). The switch's steps and the paced prefetch's
    * ([[services.ThumbSwitchHandler]], [[services.ThumbPrefetchHandler]]).
    *
    * One fill runs at a time, over all its callers ([[fillLane]]): the next starts once the one before has ended, a
    * stopped one's download under way included. The rate is the [[downloadGate]]'s, which every download from Wikimedia
    * waits for: the fills, "Download images locally" and the gallery's misses download at most [[ratePerSec]] a second
    * together, the misses first.
    *
    * @return the run: its counts once it ends, and its [[FillRun.stop]], which ends it at the next file (a download
    *         under way finishes): a step that gives up on it stops it, so that a retried step's run is the only one
    *         asking Wikimedia
    */
  def fill(images: Seq[Image], widthsOf: Image => Seq[Int], logLabel: String): FillRun = {
    val switch = KillSwitches.shared("fill")
    val stopped = new AtomicBoolean(false)
    val isStopped = () => stopped.get
    def fillNow(): Future[FillCounts] = {
      val fillable = images.filter(i => downloadable(i) && CommonsFileCheck.isCommonsFile(i))
      val toFill = fillable.filterNot(i => allCached(i, widthsOf(i)))
      val (local, remote) = toFill.partition(image => localSourceFile(image, widthsOf(image)).isDefined)
      val (scaled, downloaded) = (new AtomicInteger, new AtomicInteger)
      val failures = new FailureCounts
      Source(local.map(_ -> scaled))
        .concat(Source(remote.map(_ -> downloaded))) // paced by the gate, as every download
        .via(switch.flow)
        .mapAsyncUnordered(parallelism) { case (image, counter) =>
          downloadAndResizeTo(image, widthsOf(image), isStopped).map(_ => counter.incrementAndGet(): Unit)
            .recoverWith { case NonFatal(ex) =>
              afterFailedDownload(image, widthsOf, ex, failures, Some(logLabel), isStopped)
            }
        }
        .runWith(Sink.ignore)
        .map(_ =>
          FillCounts(images.size - toFill.size, scaled.get, downloaded.get + failures.reuploaded.get,
            failures.renamed.get, failures.deleted.get, failures.errors.get))
    }
    val ended = Promise[Unit]()
    val laneTaken = Promise[Unit]()
    val before = fillLane.getAndSet(ended.future)
    val done = before.flatMap { _ => laneTaken.trySuccess(()); registryReady }.flatMap { _ =>
      // a run stopped while it waited for the lane (its step gave up on it) checks nothing
      if (isStopped()) Future.successful(FillCounts())
      else fillNow()
    }
    done.onComplete(_ => ended.success(()))
    new FillRun(done, laneTaken.future, () => { stopped.set(true); switch.shutdown() })
  }

  /** The end of the last fill started ([[fill]]): the next starts after it. */
  private val fillLane = new AtomicReference[Future[Unit]](Future.unit)

  private[services] def runDownload(contestId: Long, images: Seq[Image],
      sizes: ThumbSizes = ThumbSizes.Legacy): Future[Unit] = {
    logger.info(s"Download config: localPath=$localPath, parallelism=$parallelism, ratePerSec=$ratePerSec, maxAttempts=$maxAttempts")
    runDownloadImpl(images, sizes, progressMap, contestId, s"Contest $contestId")
  }

  private def runDownloadForRound(contestId: Long, roundId: Long, images: Seq[Image], sizes: ThumbSizes): Future[Unit] =
    runDownloadImpl(images, sizes, roundProgressMap, roundId, s"Contest $contestId, Round $roundId")

  /** Caches the `sizes` scheme's filled widths of `images` ([[filledWidths]]), counting the progress in `tracker`. */
  private def runDownloadImpl(
      images: Seq[Image],
      sizes: ThumbSizes,
      tracker: ConcurrentHashMap[Long, CacheProgress],
      key: Long,
      logLabel: String
  ): Future[Unit] = {
    // This run's progress is written only while the run goes on and no other run has
    // written it since (a newer run's start): a download still in flight when the stream
    // failed, finishing after it, leaves the progress stopped.
    val last = new AtomicReference[CacheProgress](tracker.get(key))
    val ended = new AtomicBoolean(false)
    def update(next: CacheProgress => CacheProgress, end: Boolean = false): Unit =
      tracker.compute(key,
        (_, prev) =>
          if (ended.get || (prev ne last.get)) prev
          else {
            val progress = next(prev)
            last.set(progress)
            if (end) ended.set(true)
            progress
          })

    registryReady.flatMap { _ =>
      val toDownload = images.filterNot(allSizesCached(_, sizes))
      val cached = images.size - toDownload.size
      logger.info(s"$logLabel: ${images.size} images total, $cached already cached, ${toDownload.size} to download")

      // Start the clock only after the scan, so elapsed/rate/ETA reflect download time only.
      val startMs = System.currentTimeMillis()
      val total = toDownload.size
      val done = new AtomicInteger(0)
      val counts = new FailureCounts

      def mkProgress(d: Int, running: Boolean): CacheProgress = {
        val elapsed = System.currentTimeMillis() - startMs
        val rate = if (elapsed > 0) d * 1000.0 / elapsed else 0.0
        val eta = if (rate > 0) ((total - d) / rate).toLong else 0L
        CacheProgress(d, total, counts.errors.get, running,
          startedAtMs = startMs, elapsedMs = elapsed, ratePerSec = rate, etaSeconds = eta,
          renamed = counts.renamed.get, deleted = counts.deleted.get, cached = cached)
      }

      update(_ => mkProgress(0, running = true))

      // Those scaled from a cached size don't ask Wikimedia: first; the downloads are paced by the gate.
      val (local, remote) = toDownload.partition(image => localSourceFile(image, filledWidths(image, sizes)).isDefined)
      Source(local)
        .concat(Source(remote))
        .mapAsyncUnordered(parallelism) { image =>
          downloadAndResize(image, sizes)
            .recoverWith { case ex => afterFailedDownload(image, filledWidths(_, sizes), ex, counts) }
            .map { _ =>
              val d = done.incrementAndGet()
              update(_ => mkProgress(d, running = true))
            }
        }
        .runWith(Sink.ignore)
        .map(_ => update(_ => mkProgress(done.get, running = false), end = true))
    }.recover { case NonFatal(ex) =>
      // the registry, the scan or the stream failed: stop showing it as running
      logger.error(s"$logLabel: download failed", ex)
      update(prev => Option(prev).getOrElse(CacheProgress(0, 0, 0, running = false)).copy(running = false, failed = true),
        end = true)
    }
  }

  private final class FailureCounts {
    val errors = new AtomicInteger(0)
    val renamed = new AtomicInteger(0)
    val deleted = new AtomicInteger(0)

    /** Re-uploaded on Commons and downloaded for their new size. */
    val reuploaded = new AtomicInteger(0)
  }

  /** A thumbnail that Wikimedia doesn't have: perhaps its file was renamed, re-uploaded or
    * deleted on Commons ([[checkOnCommons]]). A renamed file is downloaded again under its
    * new name, a re-uploaded one for its new size; a deleted one is counted apart from the
    * errors.
    */
  private def afterFailedDownload(image: Image, widthsOf: Image => Seq[Int], ex: Throwable, counts: FailureCounts,
      logLabel: Option[String] = None, stopped: () => Boolean = NotStopped): Future[Unit] = {
    def error(e: Throwable): Unit = {
      logger.warn(s"${logLabel.fold("")(_ + " ")}Failed to cache ${q(image.title)}: ${q(String.valueOf(e.getMessage))}")
      counts.errors.incrementAndGet()
    }
    // a stopped run's download that never asked: no error, nothing to check
    if (ex.isInstanceOf[StoppedWhileWaiting]) Future.unit
    else checkOnCommons(image, ex)
      .flatMap {
        // a stopped run downloads nothing more; a re-uploaded file's old thumbnails are dropped all the same, as the
        // check has stored its new size: kept, they would pass for the new file's
        case FileCheck.Renamed(_) if stopped() => Future.unit
        case FileCheck.Changed(_) if stopped() =>
          evict(image)
          Future.unit
        case FileCheck.Renamed(current) =>
          downloadAndResizeTo(current, widthsOf(current), stopped)
            .map(_ => counts.renamed.incrementAndGet(): Unit)
            .recover { case e => error(e) }
        case FileCheck.Changed(current) =>
          evict(image)
          downloadAndResizeTo(current, widthsOf(current), stopped)
            .map(_ => counts.reuploaded.incrementAndGet(): Unit)
            .recover { case e => error(e) }
        case FileCheck.Deleted =>
          counts.deleted.incrementAndGet()
          Future.unit
        case _ =>
          Future.successful(error(ex))
      }
  }

  /** What Commons says of a file whose thumbnail failed with `ex` ([[CommonsFileCheck]],
    * which stores what it finds): asked only when Wikimedia doesn't have the thumbnail,
    * [[FileCheck.Unknown]] otherwise, or after [[CommonsFileCheck.Wait]]. For the download
    * job and for [[controllers.ImageProxyController]].
    */
  def checkOnCommons(image: Image, ex: Throwable): Future[FileCheck] =
    (ex, fileCheck) match {
      case (_: ThumbnailNotFound, Some(check)) =>
        Future.fromTry(Try(check.check(image))).flatten.recover { case _ => FileCheck.Unknown }
      case _ => Future.successful(FileCheck.Unknown)
    }

  /** The Wikimedia image to scale down to `px`: the thumbnail of the nearest of its sizes
    * no narrower ([[Global.wikimediaSteps]]), or the file itself if that is no wider, unless
    * only thumbnails show it ([[Image.thumbnailOnly]]: a PDF, TIFF or SVG doesn't decode).
    * The file itself is no wider than Wikimedia's widest size, 3840, for every cached width
    * ([[cachedWidths]], at most [[Global.maxThumbnailPx]]): a wider file's thumbnails come from
    * its thumbnail at one of those sizes.
    */
  private def source(image: Image, px: Int): WikimediaSource = {
    val step = Global.wikimediaSteps.find(_ >= px)
    if (!image.thumbnailOnly && step.forall(_ >= image.width))
      WikimediaSource(image.width, originalUrl(image), original = true)
    else {
      val sourcePx = step.getOrElse(Global.wikimediaSteps.last)
      WikimediaSource(sourcePx, wikiThumbUrl(image, sourcePx), original = false)
    }
  }

  /** Where the cache downloads the file itself: a Commons file's url, on Wikimedia's upload host (P9: not one stored
    * from elsewhere), [[wikiBaseUrl]] in its place.
    */
  private def originalUrl(image: Image): Option[String] =
    image.url.map(CommonsFileCheck.withScheme).filter(CommonsFileCheck.isCommonsUrl)
      .map(_.replaceFirst("^https?://upload\\.wikimedia\\.org", wikiBaseUrl))

  /** Whether the `sizes` scheme's filled widths of the image ([[filledWidths]]) are cached. */
  private[services] def allSizesCached(image: Image, sizes: ThumbSizes = ThumbSizes.Legacy): Boolean =
    allCached(image, filledWidths(image, sizes))

  /** Whether the image's `widths` are cached (of a Commons file only). */
  private[services] def allCached(image: Image, widths: Seq[Int]): Boolean =
    CommonsFileCheck.isCommonsFile(image) && widths.forall(px =>
      registry.containsKey(localFile(image, px).getAbsolutePath))

  /** Where Wikimedia serves the file `px` wide: its thumbnail, or the file itself if it is
    * no wider and a browser can show it ([[Image.thumbnailOnly]], as
    * [[controllers.Global.resizeTo]] does). None without a Commons url.
    */
  def wikimediaUrl(image: Image, px: Int): Option[String] =
    if (px >= image.width && !image.thumbnailOnly) image.url.filter(CommonsFileCheck.isCommonsUrl)
    else wikiThumbUrl(image, px)

  // Mirrors the URL construction in Global.legacyThumbUlr, using wikiBaseUrl as host
  private[services] def wikiThumbUrl(image: Image, px: Int): Option[String] =
    image.url.filter(CommonsFileCheck.isCommonsUrl).map { rawUrl =>
      val url = CommonsFileCheck.withoutQuery(CommonsFileCheck.withScheme(rawUrl))
      val scheme = wikiBaseUrl.takeWhile(_ != ':')
      val host = wikiBaseUrl.replaceFirst("https?://", "")
      url.replaceFirst("https?://upload\\.wikimedia\\.org/wikipedia/commons/",
        s"$scheme://$host/wikipedia/commons/thumb/"
      ) + "/" + ImageUtil.thumbName(image.title, url.substring(url.lastIndexOf("/") + 1), px)
    }

  // Local path mirrors the URL path, so Apache can serve it under the same URL structure.
  // URL-decode the path so Cyrillic/Unicode filenames stay under the 255-byte OS limit
  // (each encoded char is 6 ASCII bytes but only 2 UTF-8 bytes when decoded).
  // Apache URL-decodes request paths before file lookup, so it finds the decoded files.
  private[services] def localFile(image: Image, px: Int): File = {
    val path = wikiThumbUrl(image, px)
      .getOrElse("")
      .replaceFirst("https?://[^/]+", "")
    // Use replace("+", "%2B") before URLDecoder so literal '+' in path segments is not
    // mistakenly decoded as a space (URLDecoder follows query-param rules, not path rules).
    val decoded = URLDecoder.decode(path.replace("+", "%2B"), "UTF-8")
    new File(localPath + decoded)
  }

  /** Caches the `sizes` scheme's filled widths of the image ([[filledWidths]]), asked for explicitly: the rule of a
    * miss ([[missWidths]]) does not apply, so a width in both schemes fills the standard set when it is asked for.
    * Scaled from a cached size of either scheme if one is wide enough ([[localSource]]), else downloaded from
    * Wikimedia. Done once they are written: failed if a write failed ([[saveResized]]).
    */
  private[services] def downloadAndResize(image: Image, sizes: ThumbSizes = ThumbSizes.Legacy,
      stopped: () => Boolean = NotStopped): Future[Unit] =
    downloadAndResizeTo(image, filledWidths(image, sizes), stopped)

  /** Caches the image's `widths` (narrowest first), as [[downloadAndResize]] its scheme's filled widths. */
  private def downloadAndResizeTo(image: Image, widths: Seq[Int], stopped: () => Boolean): Future[Unit] = {
    val evictionsAtRead = evictionCount(image) // before the source is read
    // decoded and scaled in one task on the decode pool, as a miss's source: every decode within its threads' budget
    // (`wlxjury.thumbs.decoders`, [[LocalImageCacheService.decodeTaskBytes]] each); a fatal error in it fails the
    // fill's image too ([[onDecodePool]]), as `Future.apply` would not: the fill, and the lane after it, would wait
    onDecodePool[Option[Future[Unit]]] { answer =>
      answer(localSource(image, widths).map { case (localPx, localImg) =>
        writtenInTask(saveResized(image, localImg, localPx, evictionsAtRead = Some(evictionsAtRead),
          widths = Some(widths), writeOn = decodeEc, heldSource = Some(localImg)))
      })
    }.flatMap {
      case Some(written) => written
      case None          => downloadFromWikimedia(image, widths, evictionsAtRead, stopped)
    }(ExecutionContext.parasitic)
  }

  /** `resized`'s writes, the one of the source's own size ([[saveResized]]'s `heldSource`) run now, in the task that
    * holds the source: never queued on the pool with it.
    */
  private def writtenInTask(resized: Resized): Future[Unit] = {
    resized.writeHeld()
    resized.written
  }

  private def downloadFromWikimedia(image: Image, widths: Seq[Int], evictionsAtRead: Long,
      stopped: () => Boolean): Future[Unit] = {
    val widest = widths.lastOption.getOrElse(image.width)
    val WikimediaSource(sourcePx, urlOpt, original) = source(image, widest)

    urlOpt match {
      case None =>
        logger.warn(s"No cacheable URL for ${q(image.title)} (url=${q(image.url.getOrElse(""))})")
        Future.failed(new Exception(s"No cacheable URL for ${image.title}"))
      case Some(url) if knownTooLarge(image, url, original) => Future.failed(new TooManyBytes(url))
      case Some(url)                                        =>
        downloadWithRetry(url, attempt = 1, stopped).flatMap {
          case None =>
            Future.failed(new Exception(s"Download failed for $url"))
          case Some(bytes) =>
            // decoded and scaled in one task on the decode pool, as a miss's download ([[Flight.decoded]]), failed by a
            // fatal error too ([[onDecodePool]])
            onDecodePool[Future[Unit]] { answer =>
              refuseIfTooLarge(url, bytes)
              val sourceImg =
                Option(decodeBytes(bytes)).getOrElse(throw new Exception(s"Could not decode image from $url"))
              answer(writtenInTask(saveResized(image, sourceImg, sourcePx, evictionsAtRead = Some(evictionsAtRead),
                widths = Some(widths), writeOn = decodeEc, heldSource = Some(sourceImg))))
            }.flatten
        }(ExecutionContext.parasitic)
    }
  }

  /** Downloads a URL, retrying on 429 with exponential backoff + jitter.
    * Respects the Retry-After header if present. Gives up after maxAttempts, or when `stopped` says so at a retry
    * (a [[FillRun]] stopped while it waited): None then; one stopped while it waited for the gate fails with
    * [[StoppedWhileWaiting]], having asked nothing.
    * None on another failed status, but a 404: [[ThumbnailNotFound]].
    *
    * Each attempt waits for the [[downloadGate]] at `priority` (a 429's retry too, so it counts against the limit) and holds
    * its slot until the answer's body is read. A miss has one deadline for all its waits, at the gate and before its
    * retries ([[DownloadGate.miss]]): past it, a wait for the gate fails with [[DownloadGate.WaitedTooLong]], and a
    * retry that would start past it is not made (None). A request under way finishes (its own 60 s limit).
    */
  private[services] def downloadWithRetry(url: String, attempt: Int,
      stopped: () => Boolean = NotStopped,
      priority: DownloadGate.Priority = DownloadGate.Background): Future[Option[Array[Byte]]] =
    if (!fetchable(url)) {
      // P9: only from Wikimedia's upload host (wikiBaseUrl); the url is not logged, only its host
      logger.warn(s"image_fetch_refused host=${Try(Uri(url).authority.host.address()).getOrElse("?")}")
      Future.failed(new IllegalArgumentException("Not a Wikimedia upload url"))
    } else if (refusedUrls.contains(url)) Future.failed(new RefusedImage(s"Refused before: $url")) // asked nothing
    else
      downloadGate(priority)(
        if (stopped()) Future.failed(new StoppedWhileWaiting)
        // read in full while it holds the gate's slot: a 200's body, a 429's or another status's short one
        else Http()
          // a redirect is not followed (singleRequest never does): another host's answer is a failure
          .singleRequest(HttpRequest(uri = url, headers = List(userAgent)))
          .flatMap(readInFull)
          .recoverWith { case _: EntityStreamSizeException =>
            // more than `download-max-bytes`: the stream stopped there, the body never held in full
            refusedUrls.add(url)
            logger.warn(s"image_refused_bytes host=${Try(Uri(url).authority.host.address()).getOrElse("?")}")
            Future.failed(new TooManyBytes(url))
          }(ExecutionContext.parasitic))
        .flatMap {
          case HttpResponse(StatusCodes.OK, _, entity, _) =>
            entity.toStrict(60.seconds).map(e => Some(e.data.toArray))

          case HttpResponse(StatusCodes.TooManyRequests, respHeaders, entity, _) =>
            entity.toStrict(10.seconds).flatMap { strict =>
              val body = strict.data.utf8String
              if (attempt >= maxAttempts) {
                logger.warn(s"Giving up on ${q(url)} after $attempt attempts (429): ${q(body.take(500))}")
                Future.successful(None)
              } else {
                val delay = retryDelay(respHeaders, attempt)
                if (downloadGate.pastDeadline(priority, delay)) {
                  // a miss whose retry would start past its deadline gives up now (a Retry-After capped by it)
                  logger.info(s"Giving up on ${q(url)} after $attempt attempts (429): its retry would wait $delay")
                  Future.successful(None)
                } else {
                  logger.info(
                    s"429 on attempt $attempt for ${q(url)}, retrying in ${delay.toSeconds}s: ${q(body.take(500))}")
                  after(delay)(
                    if (stopped()) Future.successful(None) else downloadWithRetry(url, attempt + 1, stopped, priority))
                }
              }
            }

          case resp if resp.status == StatusCodes.NotFound =>
            resp.entity.discardBytes()
            logger.warn(s"HTTP ${resp.status} for ${q(url)}")
            Future.failed(new ThumbnailNotFound(url))

          case resp =>
            resp.entity.discardBytes()
            logger.warn(s"HTTP ${resp.status} for ${q(url)}")
            Future.successful(None)
        }

  /** `response` with its body read in full, at most `wlxjury.thumbs.download-max-bytes` of it: a longer one fails
    * with an `EntityStreamSizeException` once that many bytes have come (at once if its `Content-Length` says so), not
    * read further; another status than 200 keeps its meaning (a 404's [[ThumbnailNotFound]], a 429's `Retry-After`) if
    * its body can't be read, without the body.
    */
  private[services] def readInFull(response: HttpResponse): Future[HttpResponse] =
    response.withEntity(response.entity.withSizeLimit(downloadMaxBytes)).toStrict(60.seconds).recover {
      case NonFatal(_) if response.status != StatusCodes.OK => response.withEntity(HttpEntity.Empty)
    }(ExecutionContext.parasitic)

  /** Whether the download of `url`, the file itself (`original`), is known to be larger than
    * `wlxjury.thumbs.download-max-bytes` by the file's size in the database: then it is not asked for. Not remembered
    * ([[refusedUrls]]): the size is the caller's, which may be of a version since replaced, and every call checks it.
    */
  private def knownTooLarge(image: Image, url: String, original: Boolean): Boolean =
    original && image.size.exists(_ > downloadMaxBytes)

  /** Whether `url` is on [[wikiBaseUrl]]'s host (scheme, host and port the same), where every
    * thumbnail and original is fetched from: `https://upload.wikimedia.org` (P9). A url stored
    * from elsewhere is never fetched.
    */
  private[services] def fetchable(url: String): Boolean =
    Try {
      val (base, uri) = (Uri(wikiBaseUrl), Uri(url))
      uri.isAbsolute && uri.scheme == base.scheme && uri.authority.host == base.authority.host &&
        uri.effectivePort == base.effectivePort && uri.authority.userinfo.isEmpty
    }.getOrElse(false)

  /** Delay before next retry: Retry-After header value if present, otherwise
    * exponential backoff (2^attempt seconds) capped at 5 minutes, with jitter; each second a `retryUnit`.
    */
  private[services] def retryDelay(respHeaders: Seq[HttpHeader], attempt: Int): FiniteDuration = {
    val retryAfterSeconds = respHeaders
      .find(_.name.toLowerCase == "retry-after")
      .flatMap(h => Try(h.value.trim.toInt).toOption)

    val baseSeconds = retryAfterSeconds.getOrElse {
      math.min(math.pow(2, attempt).toInt, 300) // cap at 5 min
    }
    // Add up to 30% jitter to avoid thundering herd when many images retry simultaneously
    val jitter = Random.nextInt(math.max(1, baseSeconds / 3))
    retryUnit * (baseSeconds + jitter).toLong
  }

  /** Generates all target sizes via cascaded downscaling and saves them asynchronously: those not cached,
    * or cached but deleted from disk, and not being written by another write. Each write claims its file in
    * [[registry]] (a [[Claim]] of its own, replaced by [[Cached]] once moved in, removed if it fails), writes a
    * temp file and moves it in, unless the image was evicted since its source was read ([[evict]]): then it is
    * dropped, as a success.
    *
    * @param requestedPx     if Some(px), returns the BufferedImage for that width if generated
    * @param evictionsAtRead the image's [[evictionCount]] when `sourceImg` was read; if None, now
    * @param widths          the sizes to cache, of one scheme; if None, the legacy ones ([[cachedWidths]])
    * @param writeOn         where the writes run: a miss's as tasks of their own on the decode pool
    * @param heldSource      a write of this image itself (a width the source has already, [[cascadeScale]]) is not
    *                        given to `writeOn` but left to [[Resized.writeHeld]], so that the source is never held by
    *                        a task waiting in `writeOn`'s queue
    * @return the image for the requested width if it was generated, and the writes
    */
  private[services] def saveResized(
      image: Image,
      sourceImg: BufferedImage,
      sourcePx: Int,
      requestedPx: Option[Int] = None,
      evictionsAtRead: Option[Long] = None,
      widths: Option[Seq[Int]] = None,
      writeOn: ExecutionContext = ec,
      heldSource: Option[BufferedImage] = None
  ): Resized = {
    val startedUnder = evictionsAtRead.getOrElse(evictionCount(image))
    // never wider than the image as it decoded, whatever the database says of it ([[scale]])
    val widest = math.min(sourcePx, sourceImg.getWidth)
    if (sourceImg.getWidth < sourcePx)
      logger.warn(s"image_narrower_than_expected page_id=${image.pageId} expected_px=$sourcePx " +
        s"decoded=${sourceImg.getWidth}x${sourceImg.getHeight}")
    val toGenerate = widths.getOrElse(cachedWidths(image))
      .filter(_ <= widest)
      .distinct
      .sorted(Ordering[Int].reverse) // largest first for cascade

    val results = cascadeScale(sourceImg, toGenerate)

    // the held writes: each one's write, and the release of its claim if it is not run
    val held = ArrayBuffer.empty[(() => Unit, () => Unit)]
    val writes = ArrayBuffer.empty[Future[Unit]]
    var taking: Option[(File, Claim)] = None // a claim taken and not yet given to its write
    try results.foreach { case (px, img) =>
        val file = localFile(image, px)
        claim(file).foreach { own =>
          taking = Some(file -> own)
          file.getParentFile.mkdirs()
          val written =
            if (heldSource.exists(_ eq img)) {
              val done = Promise[Unit]()
              held += ((() => failing(done)(done.trySuccess(write(img, file, own, startedUnder)): Unit),
                () => { release(file, own); done.tryFailure(new NotWritten(file.getName)): Unit }))
              done.future
            } else task(writeOn)(write(img, file, own, startedUnder))
          writes += written.transform { result =>
            result.failed.foreach { ex =>
              logger.warn(s"Failed to write ${q(file.getName)}: ${q(String.valueOf(ex.getMessage))}")
            }
            result
          }(ExecutionContext.parasitic)
          taking = None
        }
      }
    catch {
      case ex: Throwable => // its claims released, or the writes of a miss after this one would wait for them
        taking.foreach { case (file, own) => release(file, own) }
        held.foreach(_._2())
        throw ex
    }

    Resized(requestedPx.flatMap(rpx => results.find(_._1 == rpx).map(_._2)), allDone(writes.toSeq),
      writeHeld = () => {
        val rest = held.iterator
        try rest.foreach(_._1())
        finally rest.foreach(_._2()) // those after one that threw
      },
      releaseHeld = () => held.foreach(_._2()))
  }

  /** A write's claim of `file` let go: removed from [[registry]] unless the write moved its file in (replaced by
    * [[Cached]]) or a later write's claim replaced it, and settled ([[writesSettled]]).
    */
  private def release(file: File, own: Claim): Unit = {
    registry.remove(file.getAbsolutePath, own)
    own.settled.trySuccess(()): Unit
  }

  /** A new claim of `file` for a write ([[saveResized]]); none if it is cached and on disk, or another write has
    * claimed it.
    */
  private def claim(file: File): Option[Claim] = {
    val path = file.getAbsolutePath
    val own = new Claim
    registry.putIfAbsent(path, own) match {
      case null                                                            => Some(own)
      case Cached if !file.exists() && registry.replace(path, Cached, own) => Some(own) // deleted from disk
      case _                                                               => None
    }
  }

  /** Writes `img` to a temp file, then moves it to `file` atomically, so a reader (Apache serving the cache
    * directory, or this instance's own lookups) never sees a partial JPEG; unless the image was evicted since
    * `startedUnder`: then drops it.
    */
  private def write(img: BufferedImage, file: File, own: Claim, startedUnder: Long): Unit =
    writeFile(file, own, startedUnder)(writeJpeg(img, _))

  /** [[write]] of what `content` writes to the temp file. */
  private def writeFile(file: File, own: Claim, startedUnder: Long)(content: File => Unit): Unit =
    try {
      writing(file)
      val dir = file.getParentFile
      val tmp = File.createTempFile(".tmp-", ".jpg", dir)
      try {
        content(tmp)
        dirLock(dir).synchronized {
          if (evictionCount(dir) == startedUnder) {
            Files.move(tmp.toPath, file.toPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            registry.replace(file.getAbsolutePath, own, Cached)
          } else tmp.delete()
        }
      } catch {
        case ex: Throwable =>
          tmp.delete()
          throw ex
      }
    } finally release(file, own) // whatever it ended in, a fatal error too: else a miss on the file would wait for it

  /** Done when all `writes` are, failed with the first failure if one failed. */
  private def allDone(writes: Seq[Future[Unit]]): Future[Unit] =
    if (writes.isEmpty) Future.unit
    else Future.sequence(writes.map(_.transform(Success(_)))).flatMap { results =>
      results.collectFirst { case Failure(ex) => ex }.fold(Future.unit)(Future.failed)
    }

  private[services] def scale(src: BufferedImage, targetWidth: Int): BufferedImage =
    scale(src, targetWidth, src)

  /** `src` scaled to `targetWidth`, an RGB image at 4 bytes a pixel. Never wider than `proportions`, nor of more than
    * [[LocalImageCacheService.MaxDecodePixels]] (so at most [[LocalImageCacheService.MaxDecodeBytes]]): any other
    * target is refused ([[RefusedImage]]) before anything is allocated. The output bound
    * [[LocalImageCacheService.decodeTaskBytes]] relies on: a decodable source's scaled copies are no larger than it.
    * The database's width of a file is not trusted for it: a file replaced on Commons may decode narrower and far
    * taller than the database says (170 × 65,000 for 960 × 720), and its height comes from the decoded image.
    *
    * @param proportions the image whose proportions give the height
    */
  private def scale(src: BufferedImage, targetWidth: Int, proportions: BufferedImage): BufferedImage = {
    val targetHeight = math.max(1, (proportions.getHeight.toDouble * targetWidth / proportions.getWidth).toInt)
    if (targetWidth < 1 || targetWidth > proportions.getWidth || targetWidth.toLong * targetHeight > MaxDecodePixels)
      throw new RefusedImage(s"Not scaled to ${targetWidth}x$targetHeight from " +
        s"${proportions.getWidth}x${proportions.getHeight}: wider than it or more than $MaxDecodePixels pixels")
    val out = new BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_RGB)
    val g = out.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
    g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    g.drawImage(src, 0, 0, targetWidth, targetHeight, null)
    g.dispose()
    out
  }

  /** Scales sourceImg down through targetWidths in order (largest first).
    * Each step uses the previous output as source, reducing the downscale ratio
    * and the number of pixels read per step. Each height follows from sourceImg's
    * proportions, so rounding doesn't add up over the steps. A width the previous image
    * has already (the source's own) is that image, unless it has an alpha channel, which a
    * JPEG can't hold, or no JPEG writer takes its type (a 16-bit grey image): then it is drawn
    * as RGB. Pure CPU — no IO.
    *
    * @param sourceImg   the starting (largest) image
    * @param targetWidths widths to generate, sorted descending (largest first)
    * @return (width, image) pairs in the same order as targetWidths
    */
  private[services] def cascadeScale(
      sourceImg: BufferedImage,
      targetWidths: Seq[Int]
  ): Seq[(Int, BufferedImage)] = {
    require(
      targetWidths.isEmpty || targetWidths == targetWidths.sorted(Ordering[Int].reverse),
      "targetWidths must be sorted descending (largest first)"
    )
    var prev = sourceImg
    targetWidths.map { px =>
      val scaled =
        if (px == prev.getWidth && !prev.getColorModel.hasAlpha && jpegWritable(prev)) prev
        else scale(prev, px, sourceImg)
      prev = scaled
      (px, scaled)
    }
  }

  private val registryReady: Future[Unit] = initRegistry()

  private[services] val unusedSizesCleanedUp: Future[Unit] =
    registryReady.flatMap(_ => cleanUpUnusedSizes()).recover { case ex =>
      logger.warn(s"Failed to delete the cached files of sizes no longer cached: ${q(String.valueOf(ex.getMessage))}",
        ex)
    }
}

object LocalImageCacheService {

  /** The width a file deleted on Commons is asked for when shown `shownPx` wide, of its widths on disk
    * ([[LocalImageCacheService.widthsOnDisk]], narrowest first): the narrowest at least that wide, else the widest,
    * which the browser scales up. None if none is on disk.
    */
  def cachedPx(shownPx: Int, onDisk: Seq[Int]): Option[Int] = onDisk.find(_ >= shownPx).orElse(onDisk.lastOption)

  /** The `srcset` of a file deleted on Commons shown in an `x` × `y` box: at 1.5 and 2 times it, each the narrowest
    * of its widths on disk at least that wide, none narrower; empty if none is. Its `src`, at the box itself, is
    * [[cachedPx]]'s.
    */
  def cachedSrcSet(image: Image, x: Int, y: Int, onDisk: Seq[Int]): String =
    Seq(1.5 -> "1.5x", 2.0 -> "2x").flatMap { case (factor, descriptor) =>
      onDisk.find(_ >= image.resizeTo((x * factor).toInt, (y * factor).toInt))
        .map(px => s"${Global.resizeToPx(image, px)} $descriptor")
    }.mkString(", ")

  /** The width the cleanup computes a directory's legacy widths at ([[LocalImageCacheService.cleanUpUnusedSizes]]):
    * wider than every box, so that they follow the proportions alone.
    */
  private val LegacyProbeWidth = 100000

  /** The tool's page on Commons: the User-Agent's contact when no other is set. */
  val ToolPage = "https://commons.wikimedia.org/wiki/Commons:WLX_Jury_Tool"

  /** The User-Agent towards Wikimedia (its policy asks for a way to reach the operator): the
    * tool's page, then the operator's contact (`wlxjury.userAgent.contact`, env
    * `WLXJURY_USER_AGENT_CONTACT`: an address or a URL) if set. A contact with a control
    * character (a line break would add a header) is refused at startup.
    */
  def userAgentValue(contact: Option[String]): String =
    contact.map(_.trim).filter(_.nonEmpty) match {
      case None    => s"WLXJury/1.0 ($ToolPage)"
      case Some(c) =>
        require(!c.exists(Character.isISOControl), "wlxjury.userAgent.contact must not contain control characters")
        s"WLXJury/1.0 ($ToolPage; $c)"
    }

  /** What [[LocalImageCacheService.saveResized]] scaled and writes.
    *
    * @param requested the image at the requested width, if generated
    * @param written   the writes, done when all are, failed if one failed
    */
  /** @param writeHeld   runs the writes [[LocalImageCacheService.saveResized]] held back (its `heldSource`), on the
    *                    caller's thread: the caller runs it once it is done with the source's other work, also if that
    *                    failed, or their claims stay
    * @param releaseHeld releases the claims of the held writes instead, if they are not to be run
    */
  private[services] final case class Resized(requested: Option[BufferedImage], written: Future[Unit],
      writeHeld: () => Unit = () => (), releaseHeld: () => Unit = () => ())

  /** A held write ([[LocalImageCacheService.saveResized]]'s `heldSource`) whose claim was released without its run. */
  final class NotWritten(name: String) extends Exception(s"Not written: $name")

  /** Whether a JPEG writer takes `img`'s type: not a 16-bit grey image, nor one with alpha. */
  def jpegWritable(img: BufferedImage): Boolean =
    ImageIO.getImageWriters(ImageTypeSpecifier.createFromRenderedImage(img), "JPEG").hasNext

  /** Writes `img` to `file` as a JPEG; fails with [[NoJpegWriter]] if no JPEG writer takes it. */
  def writeJpeg(img: BufferedImage, file: File): Unit =
    if (!ImageIO.write(img, "JPEG", file)) throw new NoJpegWriter(img.getType)

  /** `img` as a JPEG; fails with [[NoJpegWriter]] if no JPEG writer takes it. */
  def jpegBytes(img: BufferedImage): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    if (!ImageIO.write(img, "JPEG", out)) throw new NoJpegWriter(img.getType)
    out.toByteArray
  }

  /** The bytes a standard thumbnail stored here takes a pixel, about: the fixture's standard set, 16,601 megapixels in
    * about 4.0 GB (the own-gallery plan §9.6).
    */
  val SwitchBytesPerPixel = 0.25

  /** A download whose run was stopped while it waited for the gate ([[LocalImageCacheService.downloadWithRetry]]): it
    * asked Wikimedia nothing.
    */
  final class StoppedWhileWaiting extends Exception("Stopped while waiting for a Wikimedia download")

  /** A download nothing stops but its own end ([[LocalImageCacheService.downloadWithRetry]]'s default). */
  val NotStopped: () => Boolean = () => false

  /** What a switch to the standard sizes costs ([[LocalImageCacheService.switchCost]]): the files it fills, of them
    * those it downloads (the others scaled here), and the bytes it adds, about.
    */
  final case class SwitchCost(files: Int = 0, downloads: Int = 0, bytes: Long = 0L) {

    /** The downloads' minutes at `perSecond`, rounded up: a few downloads take about 1 min; none, 0. */
    def downloadMinutes(perSecond: Int): Long = {
      val perMinute = math.max(1, perSecond).toLong * 60
      (downloads + perMinute - 1) / perMinute
    }
  }

  /** What a fill of the standard sizes did ([[LocalImageCacheService.fillStandard]]), of its files: those with nothing
    * to do (their standard set cached before, or not a Commons file of known size, which [[LocalImageCacheService.switchCost]]
    * leaves out too); those scaled here; those downloaded (a file re-uploaded on Commons among them, for its new size);
    * those renamed on Commons, filled under their new name; those deleted on Commons, marked so; and those that failed
    * otherwise (logged).
    */
  final case class FillCounts(cached: Int = 0, scaled: Int = 0, downloaded: Int = 0, renamed: Int = 0,
      deleted: Int = 0, failed: Int = 0)

  /** A run of [[LocalImageCacheService.fill]]: its counts once it ends, when it took the fill lane (`started`), and
    * `stop`, which ends it at its next file and keeps its waiting retries and recoveries from asking Wikimedia again (a
    * request under way finishes). Stopping a run that has ended does nothing; one still waiting for the lane ends as
    * soon as it takes it.
    */
  final class FillRun(val done: Future[FillCounts], val started: Future[Unit], stopRun: () => Unit) {
    def stop(): Unit = stopRun()

    /** Its counts, waited for by a job's step for at most `timeout` from when it took the lane, and it stopped in any
      * case, so that none outlives the step: None if it was still waiting for the lane after `timeout` (another fill
      * ahead, perhaps at Wikimedia's 429s), which is no failure of its own and has filled nothing; a step then tries
      * again at its next turn. Throws a `TimeoutException` if it ran longer than `timeout`.
      */
    def await(timeout: FiniteDuration): Option[FillCounts] =
      try {
        val tookLane =
          try { Await.ready(started, timeout); true }
          catch { case _: TimeoutException => false }
        Option.when(tookLane)(Await.result(done, timeout))
      } finally stop()
  }

  /** The steps in a row a job's fill may wait for the fill lane for its whole time ([[FillRun.await]]) before the job
    * fails with `job.error.thumbs.lane`: at the jobs' 10 minutes a step, an hour. A fill ahead that never ends (a lane
    * blocked) so fails the jobs behind it visibly, instead of their trying again for ever.
    */
  val LaneWaitsBeforeFailure = 6

  /** The failure of a job whose fills waited for the lane [[LaneWaitsBeforeFailure]] steps in a row. */
  def laneBlocked(waits: Int): JobError = JobError("job.error.thumbs.lane", Seq(waits.toString))

  /** What a "Download images locally" run caches: the files, at the widths of their contest's scheme. */
  private[services] final case class Download(images: Seq[Image], sizes: ThumbSizes)

  /** The download gate's, the decode pool's and the downloads' settings (`wlxjury.thumbs.*`), each checked against its
    * range: a duration without a unit (`miss-wait = 20`) reads as milliseconds, which the lower bound refuses. Read at
    * start by `modules.AppModule`, so a bad one fails the start.
    */
  final case class Limits(fetches: Int, missWait: FiniteDuration, missQueue: Int, decoders: Int,
      ratePerSecond: Int = 10, maxAttempts: Int = 3, ownFileMaxBytes: Long = Limits.OwnFileMaxBytes,
      downloadMaxBytes: Long = Limits.DownloadMaxBytes, parallelism: Int = 1)

  object Limits {

    /** The largest file itself cached as it came ([[LocalImageCacheService.fetchOwn]]), by default: a larger one is
      * cached as a JPEG.
      */
    val OwnFileMaxBytes: Long = 1024L * 1024

    /** The range of `wlxjury.thumbs.own-file-max-bytes`: a larger file itself is cached as a JPEG, so the cap need not
      * reach the most a download reads (`pekko.http.parsing.max-to-strict-bytes`, 50 MB).
      */
    val OwnFileBytesRange: (Long, Long) = (64L * 1024, 16L * 1024 * 1024)

    /** The largest body a download from Wikimedia reads, by default ([[LocalImageCacheService.readInFull]]): a
      * thumbnail is far smaller, and so is the file itself of a width a tile links (at most a few megabytes).
      */
    val DownloadMaxBytes: Long = 16L * 1024 * 1024

    /** The range of `wlxjury.thumbs.download-max-bytes`: up to `pekko.http.parsing.max-to-strict-bytes` (50 MB), and
      * no smaller than `own-file-max-bytes`.
      */
    val DownloadBytesRange: (Long, Long) = (1024L * 1024, 50L * 1024 * 1024)

    /** The setting Pekko's `toStrict` reads a body to at most, whatever `withSizeLimit` allows: past it, it fails with
      * an `EntityStreamException`, not the size refusal the cache remembers ([[LocalImageCacheService.readInFull]]).
      */
    val MaxToStrictBytesKey = "pekko.http.parsing.max-to-strict-bytes"

    /** [[MaxToStrictBytesKey]]'s default, Pekko's own: what a configuration without it means. */
    val PekkoMaxToStrictBytes: Long = 8L * 1024 * 1024

    /** The range of `wlxjury.thumbs.parallelism`: the images a fill works on at once, each one a body read or a decode
      * waiting for the decode pool at most.
      */
    val ParallelismRange: (Int, Int) = (1, 16)

    /** The settings, checked: `maxToStrictBytes` is the actor system's own [[MaxToStrictBytesKey]], where it is known
      * (the cache's); else `config`'s, else Pekko's default.
      */
    def from(config: Configuration, maxToStrictBytes: Option[Long] = None): Limits = {
      val limits = Limits(
        fetches = config.getOptional[Int]("wlxjury.thumbs.fetches").getOrElse(3),
        missWait = config.getOptional[FiniteDuration]("wlxjury.thumbs.miss-wait").getOrElse(20.seconds),
        missQueue = config.getOptional[Int]("wlxjury.thumbs.miss-queue").getOrElse(100),
        decoders = config.getOptional[Int]("wlxjury.thumbs.decoders").getOrElse(4),
        ratePerSecond = config.getOptional[Int]("wlxjury.thumbs.rate-per-second").getOrElse(10),
        maxAttempts = config.getOptional[Int]("wlxjury.thumbs.max-attempts").getOrElse(3),
        ownFileMaxBytes = config.getOptional[ConfigMemorySize]("wlxjury.thumbs.own-file-max-bytes")
          .fold(OwnFileMaxBytes)(_.toBytes),
        downloadMaxBytes = config.getOptional[ConfigMemorySize]("wlxjury.thumbs.download-max-bytes")
          .fold(DownloadMaxBytes)(_.toBytes),
        parallelism = config.getOptional[Int]("wlxjury.thumbs.parallelism").getOrElse(1)
      )
      val toStrict = maxToStrictBytes
        .orElse(config.getOptional[ConfigMemorySize](MaxToStrictBytesKey).map(_.toBytes))
        .getOrElse(PekkoMaxToStrictBytes)
      require(limits.fetches >= 1 && limits.fetches <= 16,
        s"wlxjury.thumbs.fetches must be from 1 to 16, not ${limits.fetches}")
      require(limits.missWait >= 1.second && limits.missWait <= 5.minutes,
        s"wlxjury.thumbs.miss-wait must be from 1 second to 5 minutes, with its unit (20 seconds), not ${limits.missWait}")
      require(limits.missQueue >= 1 && limits.missQueue <= 10000,
        s"wlxjury.thumbs.miss-queue must be from 1 to 10000, not ${limits.missQueue}")
      require(limits.decoders >= 1 && limits.decoders <= 16,
        s"wlxjury.thumbs.decoders must be from 1 to 16, not ${limits.decoders}")
      require(limits.ratePerSecond >= 1 && limits.ratePerSecond <= 100,
        s"wlxjury.thumbs.rate-per-second must be from 1 to 100, not ${limits.ratePerSecond}")
      require(limits.maxAttempts >= 1 && limits.maxAttempts <= 10,
        s"wlxjury.thumbs.max-attempts must be from 1 to 10, not ${limits.maxAttempts}")
      require(limits.ownFileMaxBytes >= OwnFileBytesRange._1 && limits.ownFileMaxBytes <= OwnFileBytesRange._2,
        s"wlxjury.thumbs.own-file-max-bytes must be from 64 KiB to 16 MiB, not ${limits.ownFileMaxBytes} bytes")
      require(limits.downloadMaxBytes >= DownloadBytesRange._1 && limits.downloadMaxBytes <= DownloadBytesRange._2,
        s"wlxjury.thumbs.download-max-bytes must be from 1 MiB to 50 MiB, not ${limits.downloadMaxBytes} bytes")
      require(limits.downloadMaxBytes >= limits.ownFileMaxBytes,
        s"wlxjury.thumbs.download-max-bytes (${limits.downloadMaxBytes} bytes) must be no smaller than " +
          s"own-file-max-bytes (${limits.ownFileMaxBytes} bytes)")
      require(limits.downloadMaxBytes <= toStrict,
        s"wlxjury.thumbs.download-max-bytes (${limits.downloadMaxBytes} bytes) must be no larger than " +
          s"$MaxToStrictBytesKey ($toStrict bytes)")
      require(limits.parallelism >= ParallelismRange._1 && limits.parallelism <= ParallelismRange._2,
        s"wlxjury.thumbs.parallelism must be from 1 to 16, not ${limits.parallelism}")
      limits
    }
  }

  /** The name of the threads that decode and scale a miss's source ([[LocalImageCacheService.fetchAndCacheAll]]). */
  val DecodeThreadPrefix = "thumb-decode-"

  /** A thread of `cache`'s decode pool. */
  private final class DecodeThread(val cache: AnyRef, task: Runnable, name: String) extends Thread(task, name)

  /** What Wikimedia serves for the image: `px` wide, at `url`, the file itself or not. */
  private final case class WikimediaSource(px: Int, url: Option[String], original: Boolean)

  // A thumbnail's file name: 250px-foo.jpg, or for a PDF or TIFF page1-250px-foo.pdf.jpg
  // and lossy-page1-250px-foo.tif.jpg, a video's 250px--foo.webm.jpg (ImageUtil.thumbName).
  private val pxPattern = """^(?:(?:lossy-)?page\d+-)?(\d+)px-.*""".r

  /** The width in a thumbnail's file name. */
  def thumbnailPx(fileName: String): Option[Int] =
    fileName match {
      case pxPattern(n) => n.toIntOption.filter(_ > 0)
      case _            => None
    }

  private val pxInName = """^((?:lossy-)?page\d+-)?\d+(px-.*)$""".r

  /** The thumbnail's file name `fileName` (as [[thumbnailPx]] reads it) at the width `px`. */
  def withThumbnailPx(fileName: String, px: Int): Option[String] =
    fileName match {
      case pxInName(page, rest) => Some(Option(page).getOrElse("") + px + rest)
      case _                    => None
    }

  /** The widths cached in the legacy scheme ([[ThumbSizes.Legacy]]): those its pages ask for the image's thumbnails at
    * ([[Global.thumbnailWidths]], no wider than [[Global.maxThumbnailPx]]), if narrower than the file, narrowest
    * first. A thumbnail, never a large image: none needs the file itself if that is wider than Wikimedia's widest
    * size (the cache's `source`).
    */
  def cachedWidths(image: Image): Seq[Int] =
    Global.thumbnailWidths(image.width, image.height).filter(px => px > 0 && px < image.width)

  /** The widths cached in the standard scheme ([[ThumbSizes.Standard]], [[Global.standardWidths]]): those narrower
    * than the file, narrowest first.
    */
  def standardCachedWidths(image: Image): Seq[Int] =
    Global.standardWidths(image.width, image.height).filter(_ < image.width)

  /** The widths a scheme's run fills ahead of time ("Download images locally", the switch to the standard sizes):
    * [[cachedWidths]] in the legacy scheme; in the standard one those that one download of Wikimedia's 500 px
    * thumbnail fills ([[Global.standardFilledPx]]), the wider ones stored when first asked for.
    */
  def filledWidths(image: Image, sizes: ThumbSizes): Seq[Int] = sizes match {
    case ThumbSizes.Legacy   => cachedWidths(image)
    case ThumbSizes.Standard => standardCachedWidths(image).filter(_ <= Global.standardFilledPx)
  }

  /** The widths a miss on the image `px` wide fills ([[LocalImageCacheService.fetchAndCacheAll]]): the legacy set
    * if `px` is one of its widths, checked first, so that a legacy contest's misses on a width in both (250, or a
    * 4:3 file's 500) never fill the standard set; else the standard set's filled widths and `px`, if it is a
    * standard width; else (a width cached in neither, the large view's) the legacy set, as before the schemes.
    */
  def missWidths(image: Image, px: Int): Seq[Int] = {
    val legacy = cachedWidths(image)
    if (legacy.contains(px) || !standardCachedWidths(image).contains(px)) legacy
    else (filledWidths(image, ThumbSizes.Standard) :+ px).distinct.sorted
  }

  /** The widths the image proxy serves the image at ([[controllers.ImageProxyController]]), the
    * widths the pages of either scheme ask for, narrowest first: the legacy thumbnails'
    * ([[Global.thumbnailWidths]], [[cachedWidths]] those narrower than the file), the standard ones
    * ([[Global.standardWidths]]) and the large view's fallback ([[Global.largeFallbackPx]]). None for a file of
    * unknown width: the pages ask the proxy for none of its widths (they show the file itself); one of unknown
    * height gets those the pages compute from its width, as they do. Any other width would be scaled again, or
    * fetched from Wikimedia, on every request (P5): the proxy redirects it to the nearest of
    * these ([[nearestWidth]]), unless it is on disk.
    */
  def servedWidths(image: Image): Seq[Int] =
    if (image.width <= 0) Nil
    else
      (Global.thumbnailWidths(image.width, image.height).filter(_ > 0) ++
        Global.standardWidths(image.width, image.height) ++ ownWidth(image) :+ Global.largeFallbackPx(image))
        .distinct.sorted

  /** The width the image proxy serves and caches the file itself at, its own (the own-gallery plan's Q3: what a tile
    * shows is cached here), where the pages link the file itself: a width a legacy box reaches the file's at
    * ([[Global.thumbnailWidths]], capped at it), or one the standard scheme has at least that wide
    * ([[Global.standardWidths]]), as [[Global.resizeTo]] and [[Global.ownCandidate]] link it. Only a JPEG, PNG, GIF
    * or WebP by its name ([[OwnFileExtensions]]) on Commons, of known width and height within what the cache decodes
    * ([[withinDecodeLimit]]): none for a file only thumbnails show ([[Image.thumbnailOnly]]: an SVG, a PDF, a TIFF or
    * a video, which Wikimedia renders) or another type (DjVu, XCF, STL: it couldn't be decoded here), one not on
    * Commons, of unknown size, too large to decode, wider than [[Global.maxThumbnailPx]] or that no page links at its
    * own width (a file wider than every thumbnail): no request makes the cache fetch or store the file itself at
    * another width.
    */
  def ownWidth(image: Image): Option[Int] = {
    val (w, h) = (image.width, image.height)
    def linked = Global.thumbnailWidths(w, h).contains(w) || Global.standardWidths(w, h).exists(_ >= w)
    val title = image.title.toLowerCase
    val served = withinDecodeLimit(w, h) && w <= Global.maxThumbnailPx && OwnFileExtensions.exists(title.endsWith) &&
      CommonsFileCheck.isCommonsFile(image)
    Option.when(served && linked)(w)
  }

  /** The types of file the cache stores as they came, by their name ([[ownWidth]]); by their first bytes:
    * [[imageType]].
    */
  val OwnFileExtensions: Seq[String] = Seq(".jpg", ".jpeg", ".png", ".gif", ".webp")

  /** The most pixels an image the cache decodes may have (a download, a cached file): Wikimedia's widest thumbnail of
    * a 4:3 file, 3840 × 2880. A larger one, by its header ([[withinPixelLimit]]), is refused before it is decoded: a
    * file uploaded to Commons as 480 × 600,000 would take more than a gigabyte. With [[MaxDecodeBytes]], a decode and
    * its scaling hold at most about 133 MB ([[decodeTaskBytes]]).
    */
  val MaxDecodePixels: Long = 3840L * 2880

  /** The most bytes an image the cache decodes may take decoded, by its header's type ([[Declared.bytes]]): 3840 ×
    * 2880 at 4 bytes a pixel, about 44 MB. A 16-bit image takes 6 or 8 bytes a pixel, so it may have fewer pixels: a
    * 16-bit RGBA PNG at most about 5.5 million.
    */
  val MaxDecodeBytes: Long = MaxDecodePixels * 4

  /** The widest and highest image the cache decodes: the most a JPEG can have, so that what it decodes can be cached. */
  val MaxDecodeSide: Int = 65500

  /** The most a decode and its scaling hold at once, by the limits: the decoded source ([[MaxDecodeBytes]]); its
    * first scaled copy, an RGB image at 4 bytes a pixel, as large as the source where the requested width is the
    * source's own (the file itself re-encoded), never larger: a scaled image is never wider than the source as it
    * decoded, whatever the database's width, nor of more than [[MaxDecodePixels]] ([[LocalImageCacheService.scale]]
    * refuses any other), so at most [[MaxDecodeBytes]]; and a temporary of the source as 4-byte ARGB that Java2D may make while
    * it scales a source of an uncommon type (16-bit, grey, indexed). About 133 MB; a source of a common 8-bit type
    * scaled to a gallery's width holds little more than itself. Native memory comes on top: a progressive JPEG's
    * coefficients, about 6 bytes a pixel, about 66 MB at the limit.
    */
  val decodeTaskBytes: Long = MaxDecodeBytes + 2 * MaxDecodePixels * 4

  /** Whether an image `width` × `height` is one the cache decodes: both known, at most [[MaxDecodeSide]], and at most
    * [[MaxDecodePixels]] in all.
    */
  def withinDecodeLimit(width: Int, height: Int): Boolean =
    width > 0 && height > 0 && width <= MaxDecodeSide && height <= MaxDecodeSide &&
      width.toLong * height <= MaxDecodePixels

  /** An image's header, as its reader reads it ([[declaredSize]]): its width, its height and the bytes a pixel takes
    * decoded.
    */
  final case class Declared(width: Int, height: Int, bytesPerPixel: Int) {

    /** The bytes it takes decoded. */
    def bytes: Long = width.toLong * height * bytesPerPixel

    /** Whether the cache decodes it: [[withinDecodeLimit]] and at most [[MaxDecodeBytes]] decoded. */
    def decodable: Boolean = withinDecodeLimit(width, height) && bytes <= MaxDecodeBytes
  }

  /** The bytes a pixel of `spec`'s type takes: its data elements' bits, rounded up to bytes (a packed type's one
    * element, an `int` of 4; a 16-bit RGBA one's four of 2); at least 1.
    */
  private def bytesPerPixel(spec: ImageTypeSpecifier): Int = {
    val model = spec.getSampleModel(1, 1)
    math.max(1, (DataBuffer.getDataTypeSize(model.getDataType) * model.getNumDataElements + 7) / 8)
  }

  /** The first image in `input` (a `File` or an `InputStream`), by its header alone, as the first reader for it reads
    * it: the image `ImageIO.read` decodes (a GIF's first frame, which may be larger than its logical screen), its width
    * and height, and the bytes a pixel takes decoded: the more of its raw type's and of the first type its reader
    * decodes into, which `ImageIO.read` takes; 8, the most, if it names neither. None if no reader here can decode it
    * (none of the types the cache keeps as they came: JPEG, PNG, GIF and WebP all have one); a failure if its header
    * can't be read.
    */
  def declaredSize(input: AnyRef): Try[Option[Declared]] =
    Try {
      val in = Option(ImageIO.createImageInputStream(input)).getOrElse(throw new IOException("No image stream"))
      try {
        val readers = ImageIO.getImageReaders(in)
        if (!readers.hasNext) None
        else {
          val reader = readers.next()
          try {
            reader.setInput(in, true, true)
            val types = Option(reader.getRawImageType(0)).toSeq ++ reader.getImageTypes(0).asScala.take(1)
            Some(Declared(reader.getWidth(0), reader.getHeight(0),
              if (types.isEmpty) 8 else types.map(bytesPerPixel).max))
          } finally reader.dispose()
        }
      } finally in.close()
    }

  /** Whether the image in `input` is one the cache may decode, by its header alone ([[declaredSize]],
    * [[Declared.decodable]]). False if the header can't be read; true if no reader here can decode it (none of the
    * types the cache keeps as they came: there is nothing to bound).
    */
  def withinPixelLimit(input: AnyRef): Boolean =
    declaredSize(input).toOption.exists(_.forall(_.decodable))

  /** Of `widths`, the nearest to `px`; of two as near, the wider. None if there are none. */
  def nearestWidth(widths: Seq[Int], px: Int): Option[Int] =
    widths.sortBy(w => (math.abs(w - px), -w)).headOption

  /** Whether `bytes` hold `magic`'s characters, each a byte, from `offset`. */
  private def starts(bytes: Array[Byte], offset: Int, magic: String): Boolean =
    bytes.length >= offset + magic.length && magic.indices.forall(i => bytes(offset + i) == magic.charAt(i).toByte)

  /** The type of image `bytes` are by their whole signature, of those the cache serves: JPEG, PNG, GIF or WebP. None
    * for any other (an SVG, which can carry script, or HTML): never stored or served as it came.
    */
  def imageType(bytes: Array[Byte]): Option[String] = {
    def startsWith(offset: Int, magic: String) = starts(bytes, offset, magic)
    if (startsWith(0, "\u00ff\u00d8\u00ff")) Some("image/jpeg")
    else if (startsWith(0, "\u0089PNG\r\n\u001a\n")) Some("image/png")
    else if (startsWith(0, "GIF87a") || startsWith(0, "GIF89a")) Some("image/gif")
    else if (startsWith(0, "RIFF") && startsWith(8, "WEBP")) Some("image/webp")
    else None
  }

  /** [[imageType]] of a cached file, by its first bytes; None if it is of none of them or can't be read. */
  def imageTypeOf(file: File): Option[String] =
    Try {
      val in = Files.newInputStream(file.toPath)
      try imageType(in.readNBytes(12))
      finally in.close()
    }.toOption.flatten
}
