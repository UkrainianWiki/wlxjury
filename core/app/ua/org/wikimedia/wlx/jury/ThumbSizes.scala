package ua.org.wikimedia.wlx.jury

/** A contest's thumbnail size scheme (the own-gallery plan §3.5, decided Q4): the widths its pages ask for its
  * thumbnails at, and its cache holds.
  *  - [[ThumbSizes.Legacy]]: the widths the views have asked for since before the plan (`Global.thumbnailBoxes`:
  *    250, 375 and 500 high, the 300 × 250 and 150 × 120 boxes and their multiples), different for each file;
  *  - [[ThumbSizes.Standard]]: Wikimedia's own widths, the same for every file (`Global.standardWidths`).
  *
  * The image proxy serves both at all times, so a page rendered in either is answered.
  *
  * @param key its stored value
  */
sealed abstract class ThumbSizes(val key: String)

object ThumbSizes {

  case object Legacy extends ThumbSizes("legacy")

  case object Standard extends ThumbSizes("standard")

  val all: Seq[ThumbSizes] = Seq(Legacy, Standard)

  def parse(key: String): Option[ThumbSizes] = all.find(_.key == key)
}
