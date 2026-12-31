package controllers

import org.scalawiki.MwBot
import services.LocalImageCacheService
import services.imports.{AnonymousBots, CommonsFileCheck}
import ua.org.wikimedia.wlx.jury._

import java.net.URLEncoder

object Global {
  final val COMMONS_WIKIMEDIA_ORG = "commons.wikimedia.org"

  val gallerySizeX = 300
  val gallerySizeY = 250
  val thumbSizeX = 150
  val thumbSizeY = 120
  val largeSizeX = 1280
  val largeSizeY = 1100

  val sizeFactors = Seq(1.0, 1.5, 2.0)

  /** The boxes the views fit thumbnails into, (width, height), at each of [[sizeFactors]]:
    * [[gallerySizeY]] tall at any width in a binary round's gallery, the gallery box in a
    * rated one and the thumbnail box in the large view's bar.
    */
  val thumbnailBoxes: Seq[(Option[Int], Int)] =
    sizeFactors.flatMap { factor =>
      def scaled(size: Int) = (size * factor).toInt
      Seq(
        None -> scaled(gallerySizeY),
        Some(scaled(gallerySizeX)) -> scaled(gallerySizeY),
        Some(scaled(thumbSizeX)) -> scaled(thumbSizeY)
      )
    }.distinct

  /** The widths the pages ask for a `width` × `height` image's thumbnails at, to show it in the
    * [[thumbnailBoxes]]: no wider than Wikimedia's widest thumbnail ([[thumbnailPx]]), also for a
    * panorama shown wider than that in the height-only box. The image proxy serves these widths
    * and those of them narrower than the file are cached ([[services.LocalImageCacheService]]).
    */
  def thumbnailWidths(width: Int, height: Int): Seq[Int] =
    thumbnailBoxes.map {
      case (None, y)    => ImageUtil.resizeTo(width, height, y)
      case (Some(x), y) => ImageUtil.resizeTo(width, height, x, y)
    }.map(thumbnailPx).distinct.sorted

  /** The standard scheme's widths of every file ([[ThumbSizes.Standard]]): Wikimedia's own sizes from 250 to 960
    * ([[wikimediaSteps]]).
    */
  val standardWidthsBase: Seq[Int] = Seq(250, 330, 500, 960)

  /** The standard scheme's width of a panorama only ([[standardWidths]]): its tile is shown up to about 4 × 247 px
    * wide, which 960 doesn't cover.
    */
  val standardPanoramaPx = 1280

  /** The standard widths a cache fills from one download of Wikimedia's 500 px thumbnail, scaling the smaller ones
    * here; the wider ones are fetched and stored when first asked for (the own-gallery plan's Q11).
    */
  val standardFilledPx = 500

  /** A `width` × `height` file's widths in the standard scheme ([[ThumbSizes.Standard]], the own-gallery plan
    * §3.4): [[standardWidthsBase]], plus [[standardPanoramaPx]] for a file wider than 1.9:1. The image proxy serves
    * these as it does [[thumbnailWidths]]; those narrower than the file are cached.
    */
  def standardWidths(width: Int, height: Int): Seq[Int] =
    if (height > 0 && width.toDouble / height > 1.9) standardWidthsBase :+ standardPanoramaPx else standardWidthsBase

  /** Where the image is shown `px` wide, as [[resizeTo]] gives it. */
  def resizeToPx(info: Image, px: Int): String =
    resizeToPx(info, if (info.width > 0) (info.height.toLong * px / info.width).toInt else 0, px)

  /** The app's Commons bot: `MwBot.fromHost` keeps one bot (and its session cookies) per
    * host, so this is [[modules.AppModule.bot]] too, logged in by the import jobs'
    * [[services.imports.CommonsLogin]] when credentials are set. Anonymous where no app
    * has started (scripts, specs): created by `AnonymousBots`, so scalawiki doesn't log
    * it in as `SCALAWIKI_LOGIN` / `SCALAWIKI_PASSWORD` from the environment.
    */
  lazy val commons: MwBot = AnonymousBots.bot(COMMONS_WIKIMEDIA_ORG)

  /** A thumbnail's url: on this server, through the image proxy ([[ImageProxyController]]). */
  val thumbUrl: (Image, Int, Int) => String = legacyThumbUlr

  def resizeTo(info: Image, resizeToWidth: Int, resizeToHeight: Int): String =
    resizeTo(info, resizeToWidth, resizeToHeight, ThumbSizes.Legacy)

  def resizeTo(info: Image, resizeToHeight: Int): String = resizeTo(info, resizeToHeight, ThumbSizes.Legacy)

  /** The thumbnail of the image fitted into a `resizeToWidth` × `resizeToHeight` box, in the `sizes` scheme
    * ([[schemePx]]).
    */
  def resizeTo(info: Image, resizeToWidth: Int, resizeToHeight: Int, sizes: ThumbSizes): String =
    resizeToPx(info, resizeToHeight, info.resizeTo(resizeToWidth, resizeToHeight), sizes)

  /** The thumbnail of the image `resizeToHeight` high, in the `sizes` scheme ([[schemePx]]). */
  def resizeTo(info: Image, resizeToHeight: Int, sizes: ThumbSizes): String =
    resizeToPx(info, resizeToHeight, info.resizeTo(resizeToHeight), sizes)

  /** The width the thumbnail of the image shown `shownPx` wide is asked for in the `sizes` scheme: in the legacy
    * scheme [[thumbnailPx]] of it, as [[thumbnailWidths]] has it; in the standard one the narrowest of the file's
    * [[standardWidths]] at least that wide, else its widest, which the browser scales up.
    */
  def schemePx(info: Image, shownPx: Int, sizes: ThumbSizes): Int = sizes match {
    case ThumbSizes.Legacy   => thumbnailPx(shownPx)
    case ThumbSizes.Standard =>
      val widths = standardWidths(info.width, info.height)
      widths.find(_ >= shownPx).getOrElse(widths.last)
  }

  /** The thumbnail of the image shown `shownPx` wide, at [[schemePx]] of that; the file itself if it is no wider
    * (unless only thumbnails show it), through the image proxy ([[fileItself]]).
    */
  private def resizeToPx(info: Image, resizeToHeight: Int, shownPx: Int, sizes: ThumbSizes = ThumbSizes.Legacy) = {
    val px = schemePx(info, shownPx, sizes)
    if (px < info.width || info.thumbnailOnly) {
      thumbUrl(info, px, resizeToHeight)
    } else {
      fileItself(info)
    }
  }

  /** The file itself as the pages link it: through the image proxy at its own width, which caches it
    * ([[LocalImageCacheService.ownWidth]], the own-gallery plan's Q3), never `upload.wikimedia.org`; a file the proxy
    * doesn't serve so (not on Commons) at its url, as before. Empty without a url.
    */
  def fileItself(image: Image): String =
    LocalImageCacheService.ownWidth(image).fold(image.url.getOrElse(""))(thumbUrl(image, _, image.height))

  def srcSet(image: Image, resizeToWidth: Int, resizeToHeight: Int): String =
    srcSet(image, resizeToWidth, resizeToHeight, ThumbSizes.Legacy)

  /** The image's thumbnails at 1.5 and 2 times the `resizeToWidth` × `resizeToHeight` box, in the `sizes` scheme. */
  def srcSet(image: Image, resizeToWidth: Int, resizeToHeight: Int, sizes: ThumbSizes): String =
    s"${resizeTo(image, (resizeToWidth * 1.5).toInt, (resizeToHeight * 1.5).toInt, sizes)} 1.5x, " +
      s"${resizeTo(image, resizeToWidth * 2, resizeToHeight * 2, sizes)} 2x"

  /** The image's thumbnails `resizeToHeight` high at 1.5 and 2 times that, in the `sizes` scheme: the binary
    * gallery's.
    */
  def heightSrcSet(image: Image, resizeToHeight: Int, sizes: ThumbSizes): String =
    s"${resizeTo(image, (resizeToHeight * 1.5).toInt, sizes)} 1.5x, ${resizeTo(image, resizeToHeight * 2, sizes)} 2x"

  /** The widths of a file's gallery tile thumbnails in the `sizes` scheme (the own-gallery plan §3.4), each a
    * `srcset` candidate ([[views.TileImage.tile]]): in the legacy scheme those of the tiles' height-only boxes,
    * [[gallerySizeY]] high at each of [[sizeFactors]], as [[thumbnailWidths]] lists them; in the standard one its
    * [[standardWidths]]. Only those narrower than the file ([[below]]).
    */
  def tileWidths(image: Image, sizes: ThumbSizes): Seq[Int] = below(image,
    sizes match {
      case ThumbSizes.Legacy   => sizeFactors.map(f => thumbnailPx(image.resizeTo((gallerySizeY * f).toInt)))
      case ThumbSizes.Standard => standardWidths(image.width, image.height)
    })

  /** The widths of a file's thumbnails fitted into an `x` × `y` box in the `sizes` scheme ([[views.TileImage.box]]):
    * in the legacy scheme the box at each of [[sizeFactors]], as [[thumbnailWidths]] lists them; in the standard one
    * its [[standardWidths]]. Only those narrower than the file ([[below]]).
    */
  def boxWidths(image: Image, x: Int, y: Int, sizes: ThumbSizes): Seq[Int] = below(image,
    sizes match {
      case ThumbSizes.Legacy =>
        sizeFactors.map(f => thumbnailPx(image.resizeTo((x * f).toInt, (y * f).toInt)))
      case ThumbSizes.Standard => standardWidths(image.width, image.height)
    })

  /** Of `widths`, the distinct ones narrower than the file, narrowest first: a thumbnail as wide as the file, or
    * wider, is the file itself ([[resizeTo]]), never a thumbnail candidate (the file itself may be one, at its own
    * width: [[ownCandidate]]); all of them for a file only thumbnails show ([[Image.thumbnailOnly]]); none for a file
    * of unknown width.
    */
  private def below(image: Image, widths: Seq[Int]): Seq[Int] =
    if (image.width <= 0) Nil
    else widths.filter(px => px > 0 && (px < image.width || image.thumbnailOnly)).distinct.sorted

  /** The widths of [[tileWidths]] as the scheme has them for the file's proportions, not cut at its width: where a
    * screen of pixel ratio 2 would find a thumbnail ([[ownCandidate]]).
    */
  def tileSchemeWidths(image: Image, sizes: ThumbSizes): Seq[Int] = sizes match {
    case ThumbSizes.Legacy   => sizeFactors.map(f => thumbnailPx(uncutPx(image, None, (gallerySizeY * f).toInt)))
    case ThumbSizes.Standard => standardWidths(image.width, image.height)
  }

  /** The widths of [[boxWidths]] as the scheme has them for the file's proportions, not cut at its width
    * ([[ownCandidate]]).
    */
  def boxSchemeWidths(image: Image, x: Int, y: Int, sizes: ThumbSizes): Seq[Int] = sizes match {
    case ThumbSizes.Legacy =>
      sizeFactors.map(f => thumbnailPx(uncutPx(image, Some((x * f).toInt), (y * f).toInt)))
    case ThumbSizes.Standard => standardWidths(image.width, image.height)
  }

  /** Whether the file itself is the widest `srcset` candidate of an image shown `shownPx` wide ([[views.TileImage]]):
    * where the file is narrower than the scheme's narrowest width at least twice that (`schemeWidths`, not cut at the
    * file's width), a screen of pixel ratio 2 would otherwise take a thumbnail narrower than the image is shown there
    * and enlarge it (a 400 × 300 file: 333 px, or 330, for a 329 px tile), where the file is as sharp as it gets.
    * Through the image proxy, which caches it ([[fileItself]]): only a file it serves at its own width
    * ([[LocalImageCacheService.ownWidth]]), never one only thumbnails show, one not on Commons or of unknown width; a
    * wider file has a thumbnail as wide.
    */
  def ownCandidate(image: Image, schemeWidths: Seq[Int], shownPx: Int): Boolean =
    LocalImageCacheService.ownWidth(image).isDefined && shownPx > 0 &&
      schemeWidths.filter(_ >= 2 * shownPx).minOption.exists(image.width < _)

  /** The width of the file fitted `y` high, and into `x` wide where given, as [[ImageUtil.resizeTo]] has it but not
    * cut at the file's width; `x` (else as wide as an Int goes) for a file of unknown height.
    */
  private def uncutPx(image: Image, x: Option[Int], y: Int): Int = {
    val byHeight =
      if (image.height > 0) (image.width / (image.height.toDouble / y)).min(Int.MaxValue.toDouble).toInt
      else Int.MaxValue
    x.fold(byHeight)(_.min(byHeight))
  }

  /** The file's page on Commons (with its deletion log, if it was deleted there). */
  def commonsPageUrl(image: Image): String =
    s"https://$COMMONS_WIKIMEDIA_ORG/wiki/${encodedTitle(image)}"

  /** Commons' page where anyone asks for a deleted file's undeletion, Commons:Undeletion requests (the own-gallery
    * plan's C3, decided 2026-12-23: not `Special:Undelete`, which restores only for Commons' admins): a deleted file's
    * tile and its large view link it. The same page for every file: its address holds nothing of the file.
    */
  val commonsUndeletionUrl: String = s"https://$COMMONS_WIKIMEDIA_ORG/wiki/Commons:Undeletion_requests"

  private def encodedTitle(image: Image): String =
    URLEncoder.encode(image.title.replace(" ", "_"), "UTF8")

  /** The widths Wikimedia serves thumbnails at ($wgThumbnailSteps): it refuses others. */
  val wikimediaSteps: Seq[Int] = Seq(20, 40, 60, 120, 250, 330, 500, 960, 1280, 1920, 3840)

  /** The widest thumbnail: Wikimedia's widest size ([[wikimediaSteps]]). */
  val maxThumbnailPx: Int = wikimediaSteps.last

  /** The width the thumbnail of an image shown `px` wide is asked for, cached and served at: `px`,
    * but no wider than [[maxThumbnailPx]], which the browser scales up. A wider one would have no
    * Wikimedia thumbnail to come from: the cache would download the file itself, a panorama's tens
    * of thousands of pixels wide, and decode all of it ([[services.LocalImageCacheService]]).
    */
  def thumbnailPx(px: Int): Int = math.min(px, maxThumbnailPx)

  /** The narrowest of [[wikimediaSteps]] at least `px` wide, else the widest. */
  def wikimediaStep(px: Int): Int = wikimediaSteps.find(_ >= px).getOrElse(wikimediaSteps.last)

  private val WikimediaUpload = "https://upload.wikimedia.org"

  /** The large view's image, as the browser loads it from Wikimedia, not from this server:
    * at Wikimedia's sizes ([[wikimediaSteps]]) only, so nothing is fetched or scaled here.
    *
    * @param sizes    the width the image is shown at in the large box: of `srcset`, the
    *                 browser loads the narrowest at least that times the screen's pixel
    *                 ratio wide
    * @param fallback the image's thumbnail on this server, to load if Wikimedia doesn't have
    *                 it (`onerror`): the file may have been renamed or deleted on Commons,
    *                 which the proxy finds out ([[ImageProxyController]])
    * @param width    the width the browser shows it at before the large box fits it, whichever
    *                 of `srcset` it loads: `sizes`'s. None where that isn't known (the srcset's
    *                 densities, whose widths depend on the screen): [[largeImageBox]]
    */
  final case class LargeImage(src: String, srcset: String, sizes: Option[String], fallback: Option[String],
      width: Option[Int] = None)

  /** [[LargeImage]] of a Commons file of known width: Wikimedia's sizes from the one the
    * large box needs to twice that, the file itself in place of those no narrower than it
    * (unless only thumbnails show it, [[Image.thumbnailOnly]]). Other files' as before,
    * through this server.
    */
  def largeImage(image: Image): LargeImage =
    if (image.width <= 0 || !image.url.exists(CommonsFileCheck.isCommonsUrl))
      LargeImage(resizeTo(image, largeSizeX, largeSizeY), srcSet(image, largeSizeX, largeSizeY), None, None)
    else {
      val px = image.resizeTo(largeSizeX, largeSizeY)
      val (from, to) = (largeFallbackPx(image), wikimediaStep(2 * px))
      val candidates = wikimediaSteps
        .filter(step => step >= from && step <= to)
        .map { step =>
          if (!image.thumbnailOnly && step >= image.width) image.width -> image.url.getOrElse("")
          else step -> (WikimediaUpload + legacyThumbUrl(image, step))
        }
        .distinctBy(_._1)
      LargeImage(
        src = candidates.head._2,
        srcset = candidates.map { case (width, url) => s"$url ${width}w" }.mkString(", "),
        sizes = Some(s"${px}px"),
        fallback = Some(legacyThumbUrl(image, from)),
        width = Some(px)
      )
    }

  /** The large views' image's `width` and `height` attributes (large.scala.html,
    * large/contestFile.scala.html): its box at its loaded height before the file arrives, so
    * that what is below it (the comments, which a link to #comments scrolls to) doesn't move when
    * it does. Shown `width` wide in the stored proportions, which the attributes give; main.css
    * makes the height follow the width (`height: auto`), so that `mw-100 mh-100` fit the box
    * into the column as they fit the loaded file: as tall, if wider while the file is on its way
    * (`object-fit: contain` for a file drawn while it loads). large-view.js removes them once
    * the file has loaded: the view's rules then size the file as they did before, also one
    * whose proportions differ from the stored ones. None, the box empty until the file arrives,
    * without a width or a stored size. Attributes, not a style (UI practices §2.1).
    */
  def largeImageBox(image: Image, width: Option[Int]): Option[(Int, Int)] =
    width.filter(_ > 0 && image.width > 0 && image.height > 0).map { w =>
      w -> math.max(1L, math.round(w.toDouble * image.height / image.width)).toInt
    }

  /** The size a thumbnail is shown at in a `x` × `y` box ([[Image.resizeTo]], as [[resizeTo]]
    * fetches it), for its `width` and `height` attributes: its place is known before it loads.
    * None without a stored size.
    */
  def thumbBox(image: Image, x: Int, y: Int): Option[(Int, Int)] =
    largeImageBox(image, Some(image.resizeTo(x, y)))

  /** The width of the large view's [[LargeImage.fallback]], on this server: the narrowest of
    * Wikimedia's sizes the large box needs.
    */
  def largeFallbackPx(image: Image): Int = wikimediaStep(image.resizeTo(largeSizeX, largeSizeY))

  def legacyThumbUlr(info: Image, px: Int, resizeToHeight: Int): String =
    legacyThumbUrl(info, px)

  private[controllers] def legacyThumbUrl(info: Image, px: Int): String = {
    val url = CommonsFileCheck.withoutQuery(info.url.getOrElse(""))
    val urlName = url.substring(url.lastIndexOf("/") + 1)

    url.replaceFirst(
      "(?:https?:)?//upload\\.wikimedia\\.org/wikipedia/commons/",
      "/wikipedia/commons/thumb/"
    ) + "/" + ImageUtil.thumbName(info.title, urlName, px)
  }
}
