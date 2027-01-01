package controllers

import db.scalikejdbc.ImageJdbc.ThumbnailFile
import db.scalikejdbc.{ImageJdbc, PoolTxRunner}
import play.api.Logger
import play.api.mvc._
import services.LoginNames
import services.imports.FileCheck
import services.{DownloadGate, LocalImageCacheService}
import ua.org.wikimedia.wlx.jury.Image

import java.io.File
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import javax.inject.{Inject, Singleton}
import scala.concurrent.blocking
import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Success
import scala.util.Try

/** Thumbnails, for signed-in users only: only they see the galleries.
  *
  * @param now           milliseconds
  * @param viewerMayView whether the session's user (a [[ImageProxyController.viewerKey]]) may see the galleries
  *                      ([[Secured.mayView]])
  */
@Singleton
class ImageProxyController(
    cc: ControllerComponents,
    cache: LocalImageCacheService,
    now: () => Long,
    viewerMayView: String => Boolean
)(implicit ec: ExecutionContext) extends AbstractController(cc) {

  @Inject() def this(cc: ControllerComponents, cache: LocalImageCacheService)(implicit ec: ExecutionContext) =
    this(cc, cache, () => System.currentTimeMillis(), ImageProxyController.sessionMayView)

  import ImageProxyController._

  private val logger = Logger(getClass)

  // Hard cap: the widest thumbnail, Wikimedia's widest size ($wgThumbnailSteps max = 3840)
  private val MaxAllowedPx = Global.maxThumbnailPx

  /** Private: a shared cache must not serve a thumbnail to someone not signed in. */
  private val CacheControl = "Cache-Control" -> "private, max-age=2592000"

  /** The type the image is served as, never sniffed by the browser: also set by the security headers' filter, here on
    * every image the proxy serves itself.
    */
  private val NoSniff = X_CONTENT_TYPE_OPTIONS -> "nosniff"

  /** A cached file, as the type its first bytes are ([[LocalImageCacheService.imageTypeOf]]: a thumbnail a JPEG, the
    * file itself as it came); 404 if they are of none the cache serves, or it can't be read.
    */
  private def fromDisk(file: File): Result =
    LocalImageCacheService.imageTypeOf(file).fold[Result](NotFound)(
      Ok.sendFile(file, inline = true).as(_).withHeaders(CacheControl, NoSniff))

  /** Image bytes scaled here or fetched, as the type their first bytes are ([[LocalImageCacheService.imageType]]); 404
    * if they are of none the cache serves (the cache passes on no other, [[LocalImageCacheService.fetchAndCacheAll]]).
    */
  private def imageResult(bytes: Array[Byte]): Result =
    LocalImageCacheService.imageType(bytes).fold[Result](NotFound)(Ok(bytes).as(_).withHeaders(CacheControl, NoSniff))

  /** Whether each session user may see thumbnails ([[Secured.mayView]]), or the lookup
    * under way, and when it started.
    */
  private val viewers = new ConcurrentHashMap[String, (Future[Boolean], Long)]()

  /** 401 unless the session's user may see the galleries ([[Secured.mayView]]): as
    * [[SecuredController.withAuth]] would let them in, read at most once per [[ViewerTtl]] per user,
    * as a gallery asks for hundreds of thumbnails at once.
    */
  def serve(path: String): Action[AnyContent] = Action.async { request =>
    // a session past its limits is signed out (SessionLifetime; the filter also takes it out)
    request.session.get(Secured.UserName).filter(_ => SessionLifetime.live(request.session)) match {
      case None       => Future.successful(Unauthorized)
      case Some(name) =>
        mayView(
          viewerKey(name, request.session.get(Secured.AuthVersion), request.session.get(Secured.AccountId))).flatMap(
          allowed => if (allowed) serveThumbnail(path) else Future.successful(Unauthorized))
    }
  }

  /** One lookup per user at a time: a gallery's thumbnails, asked for at once, share it. A
    * failed lookup is forgotten; a refusal is kept only [[RefusedTtl]], so a user just
    * added to a contest sees the thumbnails at once.
    */
  private def mayView(user: String): Future[Boolean] = {
    val at = now()
    if (viewers.size >= MaxViewers) viewers.clear()
    def ttl(allowed: Future[Boolean]) =
      if (allowed.value.contains(Success(false))) RefusedTtl else ViewerTtl
    var started: Option[(Future[Boolean], Long)] = None
    val (allowed, _) = viewers.compute(
      user,
      (_, last) =>
        if (last != null && at - last._2 < ttl(last._1).toMillis) last
        else {
          val entry = (Future(blocking(viewerMayView(user))), at)
          started = Some(entry)
          entry
        }
    )
    started.foreach(entry => entry._1.failed.foreach(_ => viewers.remove(user, entry)))
    allowed
  }

  private def serveThumbnail(path: String): Future[Result] = {
    val segments = path.split("/").toSeq
    // Expect at least: X/XX/filename/Npx-filename (or page1-Npx-filename for PDF/TIF)
    val parsed = for {
      // the last segment is the thumbnail's name, here and in the redirects ([[wikimedia]])
      _ <- Option.when(!path.endsWith("/"))(())
      rawFilename <- if (segments.length >= 2) Some(segments(segments.length - 2)) else None
      // Replace '+' before URLDecoding: '+' in path segments is a literal plus,
      // not a space (URLDecoder follows query-param convention by default).
      filename = URLDecoder.decode(rawFilename.replace("+", "%2B"), "UTF-8").replace('_', ' ')
      lastSeg <- segments.lastOption
      px <- LocalImageCacheService.thumbnailPx(lastSeg)
      if px <= MaxAllowedPx
    } yield (filename, px)

    parsed match {
      case None =>
        Future.successful(NotFound)

      case Some((filename, px)) =>
        // Wrap the blocking JDBC call so it doesn't starve the Play dispatcher
        Future(blocking(
          // Also under a former name: a page rendered before a rename still links it
          Try(PoolTxRunner.read(implicit s => ImageJdbc.findForThumbnail(filename)))
            .recover { case ex =>
              logger.error(s"DB error while looking up filename '$filename': ${ex.getMessage}", ex)
              None
            }
            .getOrElse(None)
        ))
          .flatMap {
            case Some(found) if found.deleted =>
              serveDeleted(found.image, px, path)

            // a width on disk is served as it is, also one no page asks for now (the own-gallery plan §3.4)
            case Some(found)
                if !LocalImageCacheService.servedWidths(found.image).contains(px) && !onDisk(found.image, px) =>
              Future.successful(atServedWidth(found.image, px, path))

            case Some(ThumbnailFile(image, direct, _)) =>
              serveImage(image, px, path) { ex =>
                if (direct) afterFailedFetch(image, ex, px, path) else Future.successful(onWikimedia(image, px, path))
              }

            case None =>
              // Not in DB: redirect to Wikimedia; browser follows transparently for <img>
              Future.successful(wikimedia(path, px))
          }
    }
  }

  /** A thumbnail of a file deleted on Commons, from the cache's disk alone (the own-gallery plan §3.5): Wikimedia no
    * longer has it, and the pages ask for the widths of either scheme or those on disk. The width on disk as it is,
    * also one no page asks for now (a file keeps its thumbnails of an older scheme, §3.4); another width the pages
    * don't ask for redirected as any file's ([[atServedWidth]]); one they do scaled from the narrowest wider on disk
    * ([[LocalImageCacheService.scaledFromDisk]]), else redirected to the widest on disk, which the browser scales up;
    * 404 with none.
    */
  private def serveDeleted(image: Image, px: Int, path: String): Future[Result] =
    cache.fileOnDisk(image, px) match {
      case Some(file) =>
        Future.successful(fromDisk(file))
      case None if !LocalImageCacheService.servedWidths(image).contains(px) =>
        Future.successful(atServedWidth(image, px, path))
      case None =>
        cache.scaledFromDisk(image, px).map {
          case Some(bytes) => imageResult(bytes)
          case None        =>
            val slash = path.lastIndexOf('/')
            cache.widthsOnDisk(image).lastOption.filter(_ != px)
              .flatMap(w => LocalImageCacheService.withThumbnailPx(path.substring(slash + 1), w))
              .fold[Result](NotFound)(name => Redirect(ThumbPrefix + path.substring(0, slash + 1) + name, FOUND))
        }
    }

  /** Whether the image's thumbnail `px` wide is cached and on disk. */
  private def onDisk(image: Image, px: Int): Boolean = cache.fileIfCached(image, px).exists(_.exists())

  /** A width the pages don't ask for the image at (an old page's, or made up): a redirect to
    * the same thumbnail at the nearest one they do ([[LocalImageCacheService.servedWidths]]),
    * so that no other width is scaled here on every request (P5). Nothing is fetched or
    * scaled for this request; a file of unknown size (the pages ask for none of its widths)
    * goes to Wikimedia ([[wikimedia]]); 404 if there is no such width within [[MaxAllowedPx]].
    */
  private def atServedWidth(image: Image, px: Int, path: String): Result = {
    val slash = path.lastIndexOf('/')
    val redirect = for {
      width <-
        LocalImageCacheService.nearestWidth(LocalImageCacheService.servedWidths(image).filter(_ <= MaxAllowedPx), px)
      name <- LocalImageCacheService.withThumbnailPx(path.substring(slash + 1), width)
    } yield Redirect(ThumbPrefix + path.substring(0, slash + 1) + name, FOUND)
    if (LocalImageCacheService.servedWidths(image).isEmpty) wikimedia(path, px) else redirect.getOrElse(NotFound)
  }

  /** The thumbnail from the local cache, else fetched from Wikimedia and cached; else what
    * `onFailure` makes of the failure.
    */
  private def serveImage(image: Image, px: Int, path: String)(onFailure: Throwable => Future[Result]): Future[Result] =
    // Guard against stale registry entries where the file was deleted on disk
    cache.fileIfCached(image, px) match {
      case Some(file) if file.exists() =>
        Future.successful(fromDisk(file))

      case Some(_) | None =>
        // File missing from disk or not cached — fetch from Wikimedia
        cache.fetchAndCacheAll(image, px)
          // A JPEG scaled here, or as Wikimedia sent it (the large view's, the file itself)
          .map(imageResult)
          .recoverWith {
            // past its deadline waiting for one of the few downloads at a time: redirected to Wikimedia, as after its 429s
            case ex: DownloadGate.WaitedTooLong =>
              logger.info(s"thumb_miss_wait page_id=${image.pageId} gave up waiting for a download")
              onFailure(ex)
            case ex =>
              logger.warn(s"Failed to fetch $path: ${ex.getMessage}")
              onFailure(ex)
          }
    }

  /** A stored file's thumbnail could not be fetched: if Wikimedia doesn't have it, perhaps
    * the file was renamed, re-uploaded or deleted on Commons
    * ([[LocalImageCacheService.checkOnCommons]]). A renamed or re-uploaded file's thumbnail
    * is served right away ([[serveCurrent]]), a re-uploaded one's other cached sizes dropped
    * ([[LocalImageCacheService.evict]]); a deleted file's comes from the disk alone ([[serveDeleted]]). Other failures and
    * answers, or none in time, redirect to Wikimedia as before ([[onWikimedia]]).
    */
  private def afterFailedFetch(image: Image, ex: Throwable, px: Int, path: String): Future[Result] =
    cache.checkOnCommons(image, ex).flatMap {
      case FileCheck.Renamed(current) => serveCurrent(current, px, path)
      case FileCheck.Changed(current) =>
        cache.evict(image)
        serveCurrent(current, px, path)
      case FileCheck.Deleted => serveDeleted(image, px, path)
      case _                 => Future.successful(onWikimedia(image, px, path))
    }

  /** The thumbnail of a renamed or re-uploaded file as now stored, no wider than the file
    * now is (unless it is only shown by thumbnails, [[Image.thumbnailOnly]]); if that fails
    * too, a redirect to it on Wikimedia, under its new name: the requested path is the old
    * file's. A size not cached (the large view's) is that redirect right away: the browser
    * loads it from Wikimedia, and nothing is fetched or scaled here.
    */
  private def serveCurrent(current: Image, px: Int, path: String): Future[Result] = {
    val width = if (current.width > 0 && !current.thumbnailOnly) math.min(px, current.width) else px
    // At one of Wikimedia's sizes: it refuses others
    def onWikimedia =
      cache.wikimediaUrl(current, Global.wikimediaStep(width)).fold[Result](NotFound)(Redirect(_, SEE_OTHER))
    if (!cache.cacheable(current, width)) Future.successful(onWikimedia)
    else serveImage(current, width, path)(_ => Future.successful(onWikimedia))
  }

  /** A stored file's thumbnail `px` wide on Wikimedia, as [[serveCurrent]]'s: no wider than the
    * file (unless only thumbnails show it, [[Image.thumbnailOnly]]), at the narrowest of
    * Wikimedia's sizes no narrower, or the file itself once that size reaches the file's width
    * ([[LocalImageCacheService.wikimediaUrl]]). A file of unknown width, or not a Commons file,
    * as [[wikimedia]].
    */
  private def onWikimedia(image: Image, px: Int, path: String): Result = {
    val width = if (image.width > 0 && !image.thumbnailOnly) math.min(px, image.width) else px
    Option.when(image.width > 0)(())
      .flatMap(_ => cache.wikimediaUrl(image, Global.wikimediaStep(width)))
      .fold(wikimedia(path, px))(Redirect(_, SEE_OTHER))
  }

  /** The thumbnail `path` on Wikimedia, at the narrowest of its sizes no narrower than `px`
    * ([[Global.wikimediaStep]]): since 2026-05-13 it answers any other width with 400
    * (https://phabricator.wikimedia.org/T414805), and the browser would show a broken image.
    * For a file not stored or of unknown width; 404 if the last segment isn't a thumbnail's name.
    */
  private def wikimedia(path: String, px: Int): Result = {
    val slash = path.lastIndexOf('/')
    LocalImageCacheService.withThumbnailPx(path.substring(slash + 1), Global.wikimediaStep(px))
      .fold[Result](NotFound)(name =>
        Redirect(s"https://upload.wikimedia.org/wikipedia/commons/thumb/${path.substring(0, slash + 1)}$name", SEE_OTHER))
  }
}

object ImageProxyController {

  /** The viewer cache's key: the session's user name, normalised, its auth version and account
    * id (a session of an old version, or of another account, must not reuse another's answer).
    */
  def viewerKey(name: String, authVersion: Option[String], accountId: Option[String]): String =
    Seq(LoginNames.normalize(name), authVersion.getOrElse(""), accountId.getOrElse("")).mkString("\n")

  /** [[Secured.mayView]] for a [[viewerKey]]. */
  def sessionMayView(key: String): Boolean = {
    val parts = key.split("\n", -1).toSeq
    val (name, Seq(version, accountId)) = parts.splitAt(parts.size - 2)
    Secured.mayView(name.mkString("\n"), Some(version).filter(_.nonEmpty), Some(accountId).filter(_.nonEmpty))
  }

  /** The proxy's path on this server ([[serve]]'s route), where its redirects to another width go. */
  val ThumbPrefix = "/wikipedia/commons/thumb/"

  /** How long a user's access to the thumbnails is taken as read: a removed juror loses it within that. */
  val ViewerTtl: FiniteDuration = 1.minute

  /** How long a refusal is: a gallery's burst of thumbnails shares it. */
  val RefusedTtl: FiniteDuration = 5.seconds

  /** Users' access kept at most; past it, all is read again. */
  val MaxViewers = 10000
}
