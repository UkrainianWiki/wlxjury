package views

import controllers.Global
import org.intracer.wmua.{Image, ThumbSizes}

/** A thumbnail's `<img>` as the shared tile and the comments report draw it (snippets/tileImage, the own-gallery
  * plan §3.2–§3.4): its `src`, its width-descriptor `srcset` of this server's proxy URLs at the contest's size scheme
  * and its `sizes`, the box its `width` and `height` attributes give it before it loads, and on a tile its ratio
  * class and whether the file is smaller than the row ([[TileImage.tile]]).
  *
  * @param src the candidate a screen of pixel ratio 1 takes (the narrowest at least `sizes` wide, else the
  *   widest), or without
  *   candidates the thumbnail the page drew before (the file itself if it is that narrow)
  * @param candidates the `srcset`'s widths with their URLs, narrowest first ([[Global.tileWidths]],
  *   [[Global.boxWidths]]); none for a file of unknown width, nor where none is as wide as the image is shown and
  *   the file itself is the thumbnail the page drew before (a file little wider than that: never one the browser
  *   enlarges)
  * @param sizes the widest the image is shown, in CSS px; None without candidates
  * @param box the `width` and `height` attributes; None without a stored size (the comments report's box)
  * @param ratio a tile's width over its height in hundredths, a step of [[TileImage.RatioStep]], from
  *   [[TileImage.MinRatio]] to [[TileImage.MaxRatio]]
  * @param small a tile's file less than [[TileImage.MaxRowPx]] high, shown at its own size at most
  */
final case class TileImage(
    src: String,
    candidates: Seq[(Int, String)],
    sizes: Option[Int],
    box: Option[(Int, Int)],
    ratio: Int = TileImage.UnknownRatio,
    small: Boolean = false) {

  /** The `srcset`: each candidate's URL and width, `/…/330px-A.jpg 330w`; empty without candidates. */
  def srcset: String = candidates.map { case (px, url) => s"$url ${px}w" }.mkString(", ")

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
    val shown = if (small) w else image.resizeTo(MaxRowPx)
    of(image, Global.tileWidths(image, sizes), shown, Global.resizeTo(image, Global.gallerySizeY, sizes))
      .copy(box = Some(box), ratio = ratioOf(w, h), small = small)
  }

  /** A file's image fitted into an `x` × `y` box in the `sizes` scheme (the comments report's 300 × 250): `sizes`
    * the width it fits at, its [[Global.boxWidths]] narrower than the file as candidates, its box
    * [[Global.thumbBox]].
    */
  def box(image: Image, x: Int, y: Int, sizes: ThumbSizes): TileImage =
    of(image, Global.boxWidths(image, x, y, sizes), image.resizeTo(x, y), Global.resizeTo(image, x, y, sizes))
      .copy(box = Global.thumbBox(image, x, y))

  /** The candidates and `src` of a file shown `shown` px wide: the narrowest candidate at least that wide its `src`;
    * where none is, and the `fallback` is the file itself (a file little wider than it is shown), that file without
    * a `srcset`, so that no screen takes a thumbnail smaller than the image and enlarges it; else (a panorama wider
    * than the widest thumbnail, which the page then shows narrower) the widest.
    */
  private def of(image: Image, widths: Seq[Int], shown: Int, fallback: String): TileImage = {
    val ownFile = !image.thumbnailOnly && image.url.contains(fallback)
    if (widths.isEmpty || image.width <= 0 || shown <= 0 || (ownFile && !widths.exists(_ >= shown)))
      TileImage(fallback, Nil, None, None)
    else {
      val candidates = widths.map(px => px -> Global.thumbUrl(image, px, 0))
      val src = candidates.find(_._1 >= shown).getOrElse(candidates.last)._2
      TileImage(src, candidates, Some(shown), None)
    }
  }
}
