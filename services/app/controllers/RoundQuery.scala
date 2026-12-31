package controllers

import db.scalikejdbc.Round
import db.scalikejdbc.rewrite.ImageDbNew.SelectionQuery
import ua.org.wikimedia.wlx.jury.BinaryOrder
import ua.org.wikimedia.wlx.jury.ImageWithRating.RankKey

/** The query of a list of a round's files and its order, from the list's conditions: the pages' lists (`RoundList`,
  * which has each condition's meaning, and the URLs) and GraphQL's take it here, so that both list the same files in
  * the same places (an [[graphql.ImageCursor]] holds the order's columns). It doesn't decide who may see the list.
  *
  * @param asUserId            whose votes: a juror's, or all together with 0
  * @param details             the files with their jurors' votes, one row each (a file list, a CSV)
  * @param commentsOnly        only the files with a comment in the round's contest
  * @param commentsReport      the comments report's list, which alone has the order by the latest comment
  * @param commentsRound       with `commentsOnly`, only the comments written in this round
  * @param commentsBy          with `commentsOnly`, only the comments by this account
  * @param pageIds             only these files (a country's); empty: no file
  * @param hiddenCommentRounds the rounds whose comments the viewer doesn't see yet
  */
final case class RoundQuery(
    round: Round,
    asUserId: Long,
    region: Option[String] = None,
    filter: VoteFilter = VoteFilter.All,
    order: ListOrder = ListOrder.ByRate,
    details: Boolean = false,
    commentsOnly: Boolean = false,
    commentsReport: Boolean = false,
    commentsRound: Option[Long] = None,
    commentsBy: Option[Long] = None,
    monument: Option[String] = None,
    author: Option[String] = None,
    pageIds: Option[Seq[Long]] = None,
    hiddenCommentRounds: Seq[Long] = Nil
) {

  /** All the jurors' votes on a yes/no round's files together: ordered by a [[BinaryOrder]]. */
  def aggregateBinary: Boolean = asUserId == 0 && round.isBinary

  /** The list's [[BinaryOrder]]: its own, else the default. */
  def binaryOrder: BinaryOrder = order match {
    case ListOrder.Binary(b) => b
    case _                   => BinaryOrder.Default
  }

  /** The order and ranks of a file list or CSV, by rate whatever the list's order. */
  def rankKey: RankKey = RankKey.of(round, binaryOrder)

  /** The ORDER BY of the list's query: a file list or CSV by its [[rankKey]]; a binary order
    * only for all the jurors' votes on a yes/no round, by rate in a juror's list (a file of
    * theirs has one vote).
    */
  private def orderColumns: Seq[(String, Int)] =
    if (order == ListOrder.LatestComment && commentsReport)
      (SelectionQuery.latestComment(round.contestId, commentsRound, commentsBy, hiddenCommentRounds) -> -1) +:
        ListOrder.FileOrder.columns
    else if (details) rankKey.columns ++ (if (round.isBinary) Seq("s.page_id" -> 1) else ListOrder.FileOrder.columns)
    else if (aggregateBinary && order != ListOrder.FileOrder) ListOrder.Binary(binaryOrder).columns
    // all the jurors' votes on a rated round by rate: by the average under the round's rule, as
    // its ranks and a file list are ([[rankKey]]), then in file order; by vote time is a
    // juror's own list's order, by rate for all the jurors' votes
    else if (asUserId == 0 && !round.isBinary && (order == ListOrder.ByRate || order.byVoteTime))
      rankKey.columns ++ ListOrder.FileOrder.columns
    else order match {
      // the latest comment first is the comments report's (a list built without it: by rate)
      case ListOrder.Binary(_) | ListOrder.LatestComment => ListOrder.ByRate.columns
      case o                                             => o.columns
    }

  def query: SelectionQuery =
    SelectionQuery(
      userId = Some(asUserId).filter(_ != 0),
      roundId = round.id,
      rate = filter.rate,
      rated = filter.rated,
      regions = region.toSet,
      order = orderColumns,
      grouped = asUserId == 0 && !details,
      groupWithDetails = details,
      // all the jurors' votes: the files with a vote the filter matches, counted and ordered
      // by all their votes; a juror's: their one vote on each file
      filesByVotes = asUserId == 0,
      // grouped rows count their approvals and rejections: a yes/no round's tally, a rated
      // round's rated votes (the denominator of AverageRule.Rated)
      tally = true,
      // a rated round's sums are of grades, a ✗ as 0, and its rated votes any vote
      grades = !round.isBinary,
      subRegions = round.specialNomination.contains("Віа Регіа"),
      commentsIn = Option.when(commentsOnly)(round.contestId),
      commentsRound = commentsRound,
      commentsBy = commentsBy,
      monumentId = monument,
      author = author,
      pageIds = pageIds,
      // only a query with the comments filter reads comments (the order by the latest comment is
      // the comments report's, which has it): the hidden rounds only then
      hiddenCommentRounds = if (commentsOnly) hiddenCommentRounds else Nil
    )
}
