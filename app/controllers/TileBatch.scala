package controllers

import db.scalikejdbc.User
import play.api.mvc.RequestHeader

/** How many files a batch of a tile gallery holds in Continuous loading ([[TileLoading.Continuous]], the own-gallery
  * plan §3.6, Q15): about one screen of tiles, so that the first batch fills the window and each next one the next
  * screen. A batch is a page of the list at that size: `/gallery/round/7/user/12/page/5?n=24` is page 5 of 24 files,
  * with or without script, and where continuous loading starts.
  *
  * A list's batch is, in this order: the URL's `n` (any viewer, either way of loading: a link keeps showing the files
  * it showed); for a viewer who loads continuously, the window's size the gallery's script stored ([[CookieName]],
  * tile-loader.js) or the browser's client hints of it (`Sec-CH-Viewport-Width` / `-Height`, which a Continuous page
  * asks for: [[AcceptHints]]); else [[Default]]. Always between [[Min]] and [[Max]]: a value outside is capped, one
  * that is not a number of up to four digits is ignored.
  */
object TileBatch {

  /** A list URL's parameter of its batch size. */
  val Param = "n"

  /** The cookie the gallery's script stores the window's batch size in: not a secret, read only as a number. */
  val CookieName = "wlx-tiles"

  val Min = 10
  val Max = 80

  /** A batch where nothing gives the window's size: a page of the pager ([[Pager.pageSize]]), so that a list loads
    * the same files a page or a batch at a time.
    */
  val Default: Int = Pager.pageSize

  /** A tile's width and height with its caption, about (main.css .wlx-tile: a ratio of 1.4 at 200 px high). */
  val TileWidth = 280
  val RowHeight = 230

  /** The client hints a Continuous page asks for (its `Accept-CH`), giving the next requests' window size. */
  val AcceptHints = "Sec-CH-Viewport-Width, Sec-CH-Viewport-Height"

  def capped(n: Int): Int = math.min(Max, math.max(Min, n))

  /** A size of up to four digits, capped; None for anything else. */
  def parse(value: String): Option[Int] =
    Option(value).map(_.trim).filter(v => v.nonEmpty && v.length <= 4 && v.forall(_.isDigit)).map(v => capped(v.toInt))

  /** The batch of a window `width` × `height` CSS pixels: its rows of tiles and one more, capped. */
  def ofViewport(width: Int, height: Int): Int = {
    val columns = math.max(1, width / TileWidth)
    val rows = (math.max(0, height) + RowHeight - 1) / RowHeight + 1
    capped(columns * rows)
  }

  /** The URL's batch ([[Param]]), if it gives one. */
  def ofParam(request: RequestHeader): Option[Int] = request.getQueryString(Param).flatMap(parse)

  /** The window's batch: the stored one ([[CookieName]]), else the client hints', else None. */
  def ofWindow(request: RequestHeader): Option[Int] =
    request.cookies.get(CookieName).flatMap(c => parse(c.value)).orElse(ofHints(request))

  private def ofHints(request: RequestHeader): Option[Int] =
    for {
      width <- request.headers.get("Sec-CH-Viewport-Width").flatMap(hint)
      height <- request.headers.get("Sec-CH-Viewport-Height").flatMap(hint)
    } yield ofViewport(width, height)

  private def hint(value: String): Option[Int] =
    Option(value.trim).filter(v => v.nonEmpty && v.length <= 5 && v.forall(_.isDigit)).map(_.toInt)

  /** The batch of a tile list the viewer opens: the URL's; for one who loads continuously the window's or
    * [[Default]]; None for one who loads by pages, whose lists keep the pager's pages.
    */
  def of(request: RequestHeader, continuous: Boolean): Option[Int] =
    ofParam(request).orElse(Option.when(continuous)(ofWindow(request).getOrElse(Default)))

  /** [[of]] for the viewer, by their account's way of loading ([[TileLoading]]). */
  def of(request: RequestHeader, viewer: User): Option[Int] =
    of(request, TileLoading.of(viewer) == TileLoading.Continuous)
}
