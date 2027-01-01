package controllers

import db.scalikejdbc.User

/** A trial a root account switches on for itself, to try a change on real rounds before anyone else sees it
  * (docs/plans/2026-11-19-own-gallery-tiles.md, G-5 (d), decided 2026-12-26: "Show earlier files" behind a root-only
  * flag). The flags are the account's (`users.feature_flags`, V130, a `SET` of [[All]]'s values; POST `/feature-flag`,
  * the account's own row only), off for every account until its root switches one on. A flag is on only for a root
  * account that switched it on ([[isOn]]): a flag left in the row of an account that is not, or no longer, root does
  * nothing. Only these fixed strings are ever written into a page or the column.
  *
  * A new flag is a case object here, in [[All]], its texts (`feature.<value>`, its switch's name, and
  * `feature.help.<value>`, what it changes, in the four `conf/messages.*` files) and
  * a migration that appends its value to the column's `SET` (MariaDB changes it in place, `ALGORITHM = INSTANT`, while
  * the list stays at eight values or fewer).
  */
sealed abstract class FeatureFlag(val value: String)

object FeatureFlag {

  /** "Show earlier files" above a list opened in the middle in continuous loading (G-5 (d), #642), and the pager's
    * links following the batch at the window's top.
    */
  case object ShowEarlier extends FeatureFlag("show_earlier")

  /** Windowing of a continuous list's tiles (G-5b, decided 2026-12-26 after the spike, #643: "need to test on an
    * opportunity", behind a root-only flag): rows of tiles far from the window taken off the page, a spacer of their
    * height in their place, and put back as the window nears them (tile-window.js, driven by tile-loader.js). V131.
    */
  case object Windowing extends FeatureFlag("windowing")

  /** In the switch's order, which is the column's `SET` order. */
  val All: Seq[FeatureFlag] = Seq(ShowEarlier, Windowing)

  /** One of the values, exactly (no trimming, no case folding), else none. */
  def find(value: String): Option[FeatureFlag] = All.find(_.value == value)

  /** The flags of a stored value (MariaDB's `SET`, its members joined by commas): those the app knows, in [[All]]'s
    * order; none for an empty value or NULL.
    */
  def parse(stored: Option[String]): Set[FeatureFlag] = {
    val members = stored.fold(Set.empty[String])(_.split(',').toSet)
    All.filter(f => members.contains(f.value)).toSet
  }

  /** The column's value for `flags`: their values in [[All]]'s order, joined by commas; empty for none. */
  def stored(flags: Set[FeatureFlag]): String = All.filter(flags.contains).map(_.value).mkString(",")

  /** Whether `flag` is on for `user`: a root account only, one that switched it on. */
  def isOn(user: User, flag: FeatureFlag): Boolean =
    Option(user).exists(u => u.isRoot && u.featureFlags.contains(flag))
}
