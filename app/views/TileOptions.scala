package views

import controllers.RoundList
import db.scalikejdbc.{Round, User}
import ua.org.wikimedia.wlx.jury.ImageWithRating

import java.time.ZonedDateTime

/** What a round's list's tiles show besides their image (the own-gallery plan §3.1): one value per page, from what its
  * controller already knows. The by-rate lists (rated galleries and every by-rate list) show it in their caption, under
  * the image (snippets/tileRankLine); a binary round's gallery on the image (snippets/tileOverlay): the juror's own ✓
  * and ✗, and the chips at the image's lower left. The contest's files and a round's Matching files show no votes, no
  * tally and no caption (`votes = none`): their tiles take no options, only each file's facts
  * ([[TileFile.ofContest]]).
  *
  * @param stars the round whose stars the viewer rates the files with in the caption ([[TileStars.round]]: their own
  *   list of an active rated round, a round of one criterion included); None where the stars are read-only
  * @param tally all the jurors' tally of a binary round ([[RoundList.aggregateBinary]]), in place of one juror's vote
  * @param thumbs the viewer's own ✓ and ✗ on a binary round's tiles ([[GalleryTiles.jury]]: their own list of an
  *   active binary round, as a juror of it); false where one juror's vote is shown read-only, as a chip
  */
final case class TileOptions(stars: Option[Round], tally: Boolean, thumbs: Boolean = false) {

  /** The vote chip's mark of `file`'s vote (snippets.voteChip): one juror's vote on a binary round's file, theirs (the
    * juror's own list) or as the organisers view it; 0 (no mark) on the list of all the jurors' votes (its tally
    * instead) and in a rated round, whose stars are its mark.
    */
  def voteMark(file: ImageWithRating, list: RoundList): Int = if (list.round.isBinary && !tally) file.rate else 0

  /** The vote chip's time of `file`'s vote, in an order by vote time ([[RoundList.showsVoteTimes]]): Some(at) for a
    * vote with one, Some(None) for a rated round's vote without one (its text says so); a binary round's vote without
    * one shows its mark alone. None for an unrated file, or in another order.
    */
  def voteTime(file: ImageWithRating, list: RoundList): Option[Option[ZonedDateTime]] =
    Option
      .when(list.showsVoteTimes && file.rate != 0)(file.votes.headOption.flatMap(_.votedAt))
      .filter(at => at.nonEmpty || !list.round.isBinary)

  /** Whether `file` has a chip (snippets.tileChips): the tally, a vote's mark or time, or its `comments`. */
  def hasChips(file: ImageWithRating, list: RoundList, comments: Int): Boolean =
    tally || voteMark(file, list) != 0 || voteTime(file, list).nonEmpty || comments > 0
}

object TileOptions {

  /** The tiles of a rated round's gallery and of every by-rate list: the viewer's own stars where they rate there,
    * all the jurors' tally on a binary round's list of all their votes.
    */
  def byRate(user: User, list: RoundList): TileOptions =
    TileOptions(TileStars.round(user, list.asUserId, Some(list.round)), list.aggregateBinary)

  /** The tiles of a binary round's gallery: the viewer's own ✓ and ✗ where they vote there ([[GalleryTiles.jury]]),
    * else one juror's vote read-only (their own in a round not active, or one juror's as the organisers view it), or
    * all the jurors' tally on the list of all their votes; never stars.
    */
  def binary(user: User, list: RoundList): TileOptions =
    TileOptions(None, list.aggregateBinary,
      thumbs = list.round.isBinary && GalleryTiles.jury(user, list.asUserId, Some(list.round)))

  /** The class giving a tile of `round` its caption's least width (main.css `--wlx-caption-min`): a rated round's
    * by its number of stars, `wlx-cap-<n>`, which the stars need on one line with the rank; a binary round's by its
    * widest chip, `wlx-cap-0`; none in a round without rates (comments only), whose caption is its chips alone.
    */
  def captionClass(round: Round): Option[String] =
    if (round.isBinary) Some("wlx-cap-0")
    else Option.when(round.isRated)(s"wlx-cap-${round.numberOfStars}")

  /** The least widths of a binary gallery's tile, rem (main.css `.wlx-over-<n>`): what lies on its image kept on one
    * line where a narrow portrait would wrap it.
    */
  val OverlayWidths: Seq[Int] = Seq(5, 8, 11)

  // what may lie on a binary tile's image, rem (measured in Chromium and Firefox on the fixture): the chips' row's
  // margins and the gap between two chips, the ✓ and ✗ side by side, and each chip at its widest: a vote's mark, a
  // vote's mark with its time ("✓ 12 Nov, 14:32"), the tally ("✓ 12 ✗ 3"), the comments ("💬 3")
  private val Margins = 0.75
  private val Gap = 0.25
  private val Buttons = 4.5
  private val Mark = 1.5
  private val MarkAndTime = 7.5
  private val Tally = 4.5
  private val Comments = 2.5

  /** The widest a tile 0.30 wide at the row's 200 px is, rem: what fits in it needs no least width. */
  private val NarrowestTile = 0.30 * 200 / 16

  /** The classes of a binary gallery's tile (snippets/tileOverlay): `wlx-tile-over`, which lays the image, the ✓ and
    * ✗ and the chips out in one cell (main.css), and the least width that keeps them on one line, `wlx-over-<n>`, the
    * narrowest of [[OverlayWidths]] that holds them; none where the narrowest portrait holds them. What the tile can
    * show: the ✓ and ✗ the viewer votes with; the tally, or a vote's mark (a juror's own file may get one), with its
    * time in an order by vote time; the comments' chip.
    */
  def overlayClass(file: ImageWithRating, list: RoundList, options: TileOptions, comments: Int): String = {
    val voted = list.round.isBinary && !options.tally && (options.thumbs || file.rate != 0)
    val vote = Option.when(voted)(if (list.showsVoteTimes) MarkAndTime else Mark)
    val chips = Option.when(options.tally)(Tally).toSeq ++ vote ++ Option.when(comments > 0)(Comments)
    val row = if (chips.isEmpty) 0.0 else Margins + chips.sum + Gap * (chips.size - 1)
    val least = math.max(row, if (options.thumbs) Buttons else 0.0)
    val width = Option.when(least > NarrowestTile)(OverlayWidths.find(_ >= least).getOrElse(OverlayWidths.last))
    "wlx-tile-over" + width.fold("")(n => s" wlx-over-$n")
  }
}
