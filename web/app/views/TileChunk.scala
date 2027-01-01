package views

import controllers.{Pager, RoundList}
import play.api.mvc.{Result, Results}
import play.twirl.api.Html

/** The next batch of a list in continuous loading (the own-gallery plan §3.6): the page it is without script
  * (`pageUrl`, the link's own address, which is also where loading goes on after [[TileChunk.Cap]]), and its tiles
  * alone, which tile-loader.js adds (`chunkUrl`).
  */
final case class TileNext(pageUrl: String, chunkUrl: String)

/** What a page of continuous loading has after its tiles (snippets/tileMore): the next batch, if any; the address of
  * the list at a file, which the script keeps the browser's address at ([[RoundList.atUrlTemplate]]); the pager's
  * range from the page's first file, which follows the files added; the list's total; the page before, on a page
  * after the first (a list opened at a file goes on from it: its earlier files are a page away, not loaded); and, for
  * a viewer with the trial on ([[controllers.FeatureFlag.ShowEarlier]], root only), "Show earlier files" in its place
  * ([[TileShowEarlier]]); and whether the viewer has the windowing trial on ([[controllers.FeatureFlag.Windowing]],
  * root only), whose script (tile-window.js) the page then loads and tile-loader.js drives.
  */
final case class TileMore(next: Option[TileNext], atUrl: String, first: Int, count: Int, earlier: Option[String],
    showEarlier: Option[TileShowEarlier] = None, windowing: Boolean = false)

/** "Show earlier files" on a page of continuous loading, for a viewer with its trial on (the own-gallery plan's G-5
  * (d), decided 2026-12-26: [[controllers.FeatureFlag.ShowEarlier]]): the page's number, whose neighbours the pager's
  * links follow as batches are added, and before its tiles (snippets/tileSkip) the batch before it, where the page
  * does not start the list, which tile-loader.js adds above them; the page before's plain link is not shown then.
  */
final case class TileShowEarlier(page: Int, batch: Option[TileNext])

object TileChunk {

  /** The response header that marks a batch's tiles, which tile-loader.js takes nothing without (a page, a sign-in
    * form, a proxy's error page are no tiles).
    */
  val Header = "X-Wlx-Chunk"

  /** The tiles a page holds before its script stops loading by itself and leaves the link, "Continue with the next
    * files", which opens them as a page of their own: below the point where the slowed laptop degrades (§9.7: between
    * 500 and 1,000 tiles), a placeholder until G-5b's measurement.
    */
  val Cap = 480

  /** The batch after page `page` of the list, if `batch` says more follow: a juror's list's from the cursor of the
    * batch's last file, its page too ([[RoundList.pageUrlAfter]]), so that the link the script leaves at the cap or on
    * a failed load skips no file a vote took out of the list; any other list's by the next page's offset.
    */
  def next(list: RoundList, page: Int, batch: RoundList.Batch): Option[TileNext] =
    Option.when(batch.more)(TileNext(batch.cursor.fold(list.pageUrl(page + 1))(list.pageUrlAfter(page + 1, _)),
      list.chunkUrl(page + 1, batch.cursor)))

  /** The batch before page `page`'s batch, for a viewer with the trial on ([[RoundList.showEarlier]]) and if `batch`
    * says earlier files come before it: a juror's list's from the cursor of the batch's first file
    * ([[RoundList.batchBefore]]), any other list's by the page before's offset; as a page without script, the page
    * before (a juror's list's at its offset: where the votes have left it).
    */
  def earlier(list: RoundList, page: Int, batch: RoundList.Batch): Option[TileNext] = {
    val before = math.max(1, page - 1)
    Option.when(list.showEarlier && batch.earlier)(
      TileNext(list.pageUrl(before), list.chunkUrlBefore(before, batch.firstCursor)))
  }

  /** What follows the tiles of a list's page: in continuous loading only. `start`: the index of the page's first
    * file where the page goes on from a cursor (its files are not the page number's offset), else the pager's.
    */
  def more(list: RoundList, pager: Pager, next: Option[TileNext], earlier: Option[TileNext],
      start: Option[Int] = None): Option[TileMore] =
    Option.when(list.loadsContinuously)(TileMore(next, list.atUrlTemplate, start.fold(pager.first)(_ + 1),
      pager.count, Option.when(pager.page > 1)(list.pageUrl(pager.page - 1)),
      Option.when(list.showEarlier)(TileShowEarlier(pager.page, earlier)), list.windowing))

  /** A batch's response: its section, marked. */
  def result(section: Html): Result = Results.Ok(section).withHeaders(Header -> "1")
}
