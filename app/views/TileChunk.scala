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
  * after the first (a list opened at a file goes on from it: its earlier files are a page away, not loaded).
  */
final case class TileMore(next: Option[TileNext], atUrl: String, first: Int, count: Int, earlier: Option[String])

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

  /** The batch after page `page` of the list, if `batch` says more follow. */
  def next(list: RoundList, page: Int, batch: RoundList.Batch): Option[TileNext] =
    Option.when(batch.more)(TileNext(list.pageUrl(page + 1), list.chunkUrl(page + 1, batch.cursor)))

  /** What follows the tiles of a list's page: in continuous loading only. */
  def more(list: RoundList, pager: Pager, next: Option[TileNext]): Option[TileMore] =
    Option.when(list.loadsContinuously)(TileMore(next, list.atUrlTemplate, pager.first, pager.count,
      Option.when(pager.page > 1)(list.pageUrl(pager.page - 1))))

  /** A batch's response: its section, marked. */
  def result(section: Html): Result = Results.Ok(section).withHeaders(Header -> "1")
}
