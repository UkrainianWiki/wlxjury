package ua.org.wikimedia.wlx.jury

/** An account's coarse screen profile (the own-gallery plan §3.5, "Screen profile and prefetch", decided 2026-11-23),
  * table `screen_profile` (V128): two values only, not a fingerprint, no exact sizes. A juror's gallery reports it by
  * script (`screen-profile.js`) when it differs from the stored one; the paced prefetch of the thumbnail sizes it needs
  * reads it.
  *
  * @param density the screen's pixel ratio as a class, one of [[ScreenProfile.Densities]]: 1 up to 1.5, 2 up to 2,
  *                3 above (the srcset candidate the browser takes: the smallest density at least the ratio)
  * @param width   the screen's width as a bucket, one of [[ScreenProfile.Widths]]
  */
final case class ScreenProfile(density: Int, width: String)

object ScreenProfile {

  /** The density classes: 1x, 2x and 3x. */
  val Densities: Seq[Int] = Seq(1, 2, 3)

  /** The width buckets, which don't turn with the screen: a phone (its narrower side under 768 CSS px), a laptop (its
    * wider side under 1600) and a large screen.
    */
  val Widths: Seq[String] = Seq("phone", "laptop", "large")

  /** The profile of a reported `density` and `width`, exactly one of each's values; None for anything else. */
  def parse(density: String, width: String): Option[ScreenProfile] =
    Densities.find(_.toString == density).filter(_ => Widths.contains(width)).map(ScreenProfile(_, width))
}
