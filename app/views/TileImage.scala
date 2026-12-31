package views

import controllers.Global
import ua.org.wikimedia.wlx.jury.{Image, ThumbSizes}

/** A thumbnail's `<img>` as the shared tile and the comments report draw it (snippets/tileImage, the own-gallery
  * plan §3.2–§3.4): its `src`, its width-descriptor `srcset` of this server's proxy URLs at the contest's size scheme
  * and its `sizes`, the box its `width` and `height` attributes give it before it loads, and on a tile its ratio
  * class and whether the file is smaller than the row ([[TileImage.tile]]).
  *
  * @param src the candidate a screen of pixel ratio 1 takes (the narrowest at least `sizes` wide, else the
  *   widest), or without
  *   candidates the thumbnail the page drew before (the file itself if it is that narrow)
  * @param candidates the `srcset`'s widths with their URLs, narrowest first: this server's proxy URLs
  *   ([[Global.tileWidths]], [[Global.boxWidths]]), and the file itself, through the proxy at its own width
  *   ([[Global.fileItself]]), as the widest where a screen of pixel ratio 2 would otherwise enlarge the widest
  *   thumbnail ([[Global.ownCandidate]]); none for a file of unknown width, nor
  *   where none is as wide as the image is shown and the file itself is the thumbnail the page drew before (a file
  *   little wider than that: never one the browser enlarges)
  * @param sizes the widest the image is shown, in CSS px (on a wider screen than a phone, where `phone` is given);
  *   None without candidates
  * @param box the `width` and `height` attributes; None without a stored size (the comments report's thumbnail)
  * @param ratio a tile's width over its height in hundredths, a step of [[TileImage.RatioStep]], from
  *   [[TileImage.MinRatio]] to [[TileImage.MaxRatio]]
  * @param small a tile's file less than [[TileImage.MaxRowPx]] high, shown at its own size at most
  * @param phone the widest the image is shown on a phone, in CSS px, where it differs from `sizes` (the comments
  *   report's thumbnail, [[TileImage.commentsThumb]])
  */
final case class TileImage(
    src: String,
    candidates: Seq[(Int, String)],
    sizes: Option[Int],
    box: Option[(Int, Int)],
    ratio: Int = TileImage.UnknownRatio,
    small: Boolean = false,
    phone: Option[Int] = None) {

  /** The `srcset`: each candidate's URL and width, `/…/330px-A.jpg 330w`; empty without candidates. */
  def srcset: String = candidates.map { case (px, url) => s"$url ${px}w" }.mkString(", ")

  /** The `sizes` attribute: `sizes` px, and where `phone` is given that on a phone (below
    * [[TileImage.PhoneMaxPx]]), the window's width where it is as wide as a phone's window gets; None without
    * candidates. Media conditions and lengths only (no `min()`), within the browser floor (docs/ui/practices.md
    * §6.1a).
    */
  def sizesAttribute: Option[String] = sizes.map { px =>
    phone.fold(s"${px}px") { p =>
      val onPhone = if (p >= TileImage.PhoneMaxPx) "100vw" else s"${p}px"
      s"(max-width: ${TileImage.PhoneMaxPx - 1}.98px) $onPhone, ${px}px"
    }
  }

  /** The tile's ratio class (main.css `.wlx-r-130 { --r: 1.30 }`). */
  def ratioClass: String = f"wlx-r-$ratio%03d"
}

object TileImage {

  /** The tiles' row height, CSS px: a row of full width grows up to [[MaxRowPx]] (main.css `.wlx-tile`). */
  val RowPx = 200

  /** The tallest a full row grows to, CSS px: a 4:3 file is then at most 329 px wide, Wikimedia's 330 at DPR 1
    * (§3.2, "Why 247").
    */
  val MaxRowPx = 247

  val MinRatio = 30
  val MaxRatio = 400
  val RatioStep = 5

  /** A file of no stored size: 4:3, rounded down to the step. */
  val UnknownRatio = 130

  /** A phone's widest window, CSS px: Bootstrap's `sm` breakpoint, below which the comments report shows its
    * thumbnail above the file's text (main.css `@media (max-width: 575.98px)`).
    */
  val PhoneMaxPx = 576

  /** The comments report's thumbnail beside the file's text, at most this wide and high, CSS px (main.css
    * `.wlx-comments-thumb`); on a phone at most [[CommentsPhoneHeightPx]] high, the column's width.
    */
  val CommentsPx = 200
  val CommentsPhoneHeightPx = 240

  /** The tiles loaded at once on a page: the first rows (§3.3); the rest `loading="lazy"`. */
  val EagerCount = 8

  /** A `width` × `height` file's ratio class, in hundredths: rounded down to [[RatioStep]], so that the tile is
    * never wider in proportion than the file, which then fills it (`object-fit: cover`, a sliver of one step at
    * most cropped at its sides); a file narrower than [[MinRatio]] takes it and is shown whole beside grey
    * (`object-fit: contain`), one wider than [[MaxRatio]] takes it, cropped at its sides.
    */
  def ratioOf(width: Int, height: Int): Int =
    if (width <= 0 || height <= 0) UnknownRatio
    else {
      val hundredths = (width.toLong * 100 / height).min(MaxRatio.toLong).toInt
      (hundredths / RatioStep * RatioStep).max(MinRatio)
    }

  /** A file's tile image in the `sizes` scheme: shown at most [[MaxRowPx]] high (`sizes`, the file's own width if it
    * is narrower), the [[Global.tileWidths]] narrower than the file as candidates, its box the size at the base row
    * height [[RowPx]]; a file less than [[MaxRowPx]] high at its own size at most (`small`: a full row would show it
    * larger than it is), its box its own size.
    */
  def tile(image: Image, sizes: ThumbSizes): TileImage = {
    val (w, h) = (image.width, image.height)
    val small = h > 0 && h < MaxRowPx
    val box =
      if (w <= 0 || h <= 0) (UnknownRatio * RowPx / 100, RowPx)
      else if (small) (w, h)
      else (math.max(1L, math.round(w.toDouble * RowPx / h)).toInt, RowPx)
    if (w > 0 && h <= 0) {
      // a width without a height: its tile the unknown size's, its image fitted into the gallery box, whose widths
      // the server serves for such a file (LocalImageCacheService.servedWidths), not as wide as the file
      val (x, y) = (Global.gallerySizeX, Global.gallerySizeY)
      val shown = shownPx(image)
      of(image, Global.boxWidths(image, x, y, sizes), shown, Global.resizeTo(image, x, y, sizes),
        Global.ownCandidate(image, Global.boxSchemeWidths(image, x, y, sizes), shown))
        .copy(box = Some(box), ratio = UnknownRatio)
    } else {
      val shown = shownPx(image)
      of(image, Global.tileWidths(image, sizes), shown, Global.resizeTo(image, Global.gallerySizeY, sizes),
        Global.ownCandidate(image, Global.tileSchemeWidths(image, sizes), shown))
        .copy(box = Some(box), ratio = ratioOf(w, h), small = small)
    }
  }

  /** A tile's image of a file deleted on Commons, whose thumbnails can't be fetched again (the own-gallery plan §3.4,
    * Q5–Q7): its tile's ratio class, box and `sizes` as [[tile]] gives them, its candidates the widths on disk
    * (`onDisk`, narrowest first: [[services.LocalImageCacheService.widthsOnDiskOfDeleted]], those narrower than the
    * file), this server's proxy URLs, which serve a width on disk as it is; never the file itself nor a Wikimedia URL.
    * Its `src` the narrowest of them at least as wide as the image is shown, else the widest, which the browser
    * scales up ([[services.LocalImageCacheService.cachedPx]]). With none on disk, or of unknown width, the legacy
    * thumbnail without a `srcset`, as before, which fails to load and shows its box.
    */
  def deleted(image: Image, onDisk: Seq[Int]): TileImage = {
    val base = tile(image, ThumbSizes.Legacy)
    val shown = shownPx(image)
    if (onDisk.isEmpty || image.width <= 0 || shown <= 0)
      base.copy(src = Global.resizeTo(image, Global.gallerySizeY), candidates = Nil, sizes = None)
    else {
      val candidates = onDisk.map(px => px -> Global.thumbUrl(image, px, 0))
      base.copy(src = candidates.find(_._1 >= shown).getOrElse(candidates.last)._2, candidates = candidates,
        sizes = Some(shown))
    }
  }

  /** The widest a file's tile image is shown, CSS px, as [[tile]] has it: a file less than [[MaxRowPx]] high its own
    * width, a file of a width without a height fitted into the gallery box, any other its width at [[MaxRowPx]] high.
    */
  private def shownPx(image: Image): Int =
    if (image.width > 0 && image.height <= 0) image.resizeTo(Global.gallerySizeX, Global.gallerySizeY)
    else if (image.height > 0 && image.height < MaxRowPx) image.width
    else image.resizeTo(MaxRowPx)

  /** The comments report's thumbnail in the `sizes` scheme (commentsReport, main.css `.wlx-comments-thumb`): the
    * candidates of the 300 × 250 gallery box ([[Global.boxWidths]], narrower than the file), shown at most
    * [[CommentsPx]] wide and high beside the file's text (`sizes`) and on a phone above it at the column's width, at
    * most [[CommentsPhoneHeightPx]] high (`phone`), its box [[Global.thumbBox]] of the gallery box.
    */
  def commentsThumb(image: Image, sizes: ThumbSizes): TileImage = {
    val (x, y) = (Global.gallerySizeX, Global.gallerySizeY)
    val shown = image.resizeTo(CommentsPx, CommentsPx)
    val onPhone = image.resizeTo(PhoneMaxPx, CommentsPhoneHeightPx)
    val t = of(image, Global.boxWidths(image, x, y, sizes), shown, Global.resizeTo(image, x, y, sizes),
      Global.ownCandidate(image, Global.boxSchemeWidths(image, x, y, sizes), math.max(shown, onPhone)))
    t.copy(box = Global.thumbBox(image, x, y), phone = t.sizes.map(_ => onPhone))
  }

  /** The candidates and `src` of a file shown `shown` px wide: the narrowest candidate at least that wide its `src`;
    * where none is, and the `fallback` is the file itself (a file little wider than it is shown), that file without
    * a `srcset`, so that no screen takes a thumbnail smaller than the image and enlarges it; else (a panorama wider
    * than the widest thumbnail, which the page then shows narrower) the widest. With `own`, the file itself is the
    * widest candidate, at its own width ([[Global.ownCandidate]]).
    */
  private def of(image: Image, widths: Seq[Int], shown: Int, fallback: String, own: Boolean): TileImage = {
    val ownFile = !image.thumbnailOnly && image.url.isDefined && Global.fileItself(image) == fallback
    if (widths.isEmpty || image.width <= 0 || shown <= 0 || (ownFile && !widths.exists(_ >= shown)))
      TileImage(fallback, Nil, None, None)
    else {
      val thumbs = widths.map(px => px -> Global.thumbUrl(image, px, 0))
      val candidates =
        if (own && image.width > widths.last) thumbs :+ (image.width -> Global.fileItself(image)) else thumbs
      val src = candidates.find(_._1 >= shown).getOrElse(candidates.last)._2
      TileImage(src, candidates, Some(shown), None)
    }
  }
}
