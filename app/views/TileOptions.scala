package views

import controllers.RoundList
import db.scalikejdbc.{Round, User}

/** What a round's list's tiles show besides their image, in their caption (snippets/tileRankLine, the own-gallery plan
  * §3.1): one value per page, from what its controller already knows. Today the by-rate lists' (rated galleries and
  * every by-rate list); G-3 adds a binary round's ✓ and ✗ and its chips on the image. The contest's files and a
  * round's Matching files show no votes, no tally and no caption (`votes = none`): their tiles take no options, only
  * each file's facts ([[TileFile.ofContest]]).
  *
  * @param stars the round whose stars the viewer rates the files with in the caption ([[TileStars.round]]: their own
  *   list of an active rated round, a round of one criterion included); None where the stars are read-only
  * @param tally all the jurors' tally of a binary round in the caption ([[RoundList.aggregateBinary]]), in place of
  *   one juror's vote
  */
final case class TileOptions(stars: Option[Round], tally: Boolean)

object TileOptions {

  /** The tiles of a rated round's gallery and of every by-rate list: the viewer's own stars where they rate there,
    * all the jurors' tally on a binary round's list of all their votes.
    */
  def byRate(user: User, list: RoundList): TileOptions =
    TileOptions(TileStars.round(user, list.asUserId, Some(list.round)), list.aggregateBinary)

  /** The class giving a tile of `round` its caption's least width (main.css `--wlx-caption-min`): a rated round's
    * by its number of stars, `wlx-cap-<n>`, which the stars need on one line with the rank; a binary round's by its
    * widest chip, `wlx-cap-0`; none in a round without rates (comments only), whose caption is its chips alone.
    */
  def captionClass(round: Round): Option[String] =
    if (round.isBinary) Some("wlx-cap-0")
    else Option.when(round.isRated)(s"wlx-cap-${round.numberOfStars}")
}
