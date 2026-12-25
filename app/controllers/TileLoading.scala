package controllers

import db.scalikejdbc.User

/** How a tile gallery loads its files (docs/plans/2026-11-19-own-gallery-tiles.md §3.6, Q16, Q18, Q20, decided): Pages,
  * the pager as always, or Continuous, the next files loaded as the person scrolls. The choice is the account's
  * (`users.tile_loading`, V129; POST `/tile-loading`), so it follows the person between devices; the browser's own
  * storage is not used. Every account is on [[TileLoading.Default]], Pages, until it chooses. The galleries offer it in
  * their Loading files menu before the pager (`snippets/tileLoadingMenu`): a round's gallery and by-rate lists, the
  * contest's files and a round's Matching files. Only these fixed strings are ever written into a page or the column.
  */
sealed abstract class TileLoading(val value: String, val icon: String)

object TileLoading {
  case object Pages extends TileLoading("pages", "files")
  case object Continuous extends TileLoading("continuous", "infinity")

  /** In the menu's order. `icon`: its Bootstrap Icons name. */
  val All: Seq[TileLoading] = Seq(Pages, Continuous)

  /** The pager, as the galleries always were. */
  val Default: TileLoading = Pages

  /** One of the values, exactly (no trimming, no case folding), else none. */
  def find(value: String): Option[TileLoading] = All.find(_.value == value)

  /** The account's choice, else [[Default]]: also for a value the app doesn't know. */
  def of(user: User): TileLoading = Option(user).flatMap(_.tileLoading).flatMap(find).getOrElse(Default)
}
