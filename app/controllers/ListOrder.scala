package controllers

import db.scalikejdbc.VoteSql
import ua.org.wikimedia.wlx.jury.BinaryOrder

/** The order of a list's files.
  *
  * @param param   its value of a list URL's `sort`
  * @param columns its ORDER BY columns and directions (1 ascending, -1 descending)
  */
sealed abstract class ListOrder(val param: String, val columns: Seq[(String, Int)]) {

  /** Its label in an order menu: `sort.<param>`, a binary order's own. */
  def messageKey: String = s"sort.$param"

  /** By when the juror last voted on the files ([[ListOrder.LatestVote]], [[ListOrder.OldestVote]]):
    * a juror's own list's; all the jurors' votes together are by rate instead.
    */
  def byVoteTime: Boolean = false
}

object ListOrder {

  /** By monument, then page id: a vote never moves a file. */
  case object FileOrder extends ListOrder("file", Seq("s.monument_id" -> 1, "s.page_id" -> 1))

  /** The highest rated first; files of a rate in file order. */
  case object ByRate extends ListOrder("rate", Seq("rate" -> -1, "s.monument_id" -> 1, "s.page_id" -> 1))

  /** A juror's unrated files after the rated (0, then 1), in either order by time. */
  val UnratedLast: String = s"(${VoteSql.unrated().value})"

  /** A vote's time (`vote.voted_at`, V97) as a number, exact to the millisecond and
    * independent of the session's time zone; 0 for a vote without one (rated before V97, or
    * unrated), before any real time: an untimed rated vote is older than every timed one. Never
    * NULL, as the large view's places in the order (`ImageDbNew.Keyset`) need.
    */
  val VoteTime: String = "COALESCE(UNIX_TIMESTAMP(s.voted_at), 0)"

  /** A juror's files by when they last changed their rate, the latest first; the untimed rated
    * after the timed, the unrated last; files of the same time in file order, so pages are stable.
    */
  case object LatestVote
      extends ListOrder("latest-vote", Seq(UnratedLast -> 1, VoteTime -> -1) ++ FileOrder.columns) {
    override def byVoteTime: Boolean = true
  }

  /** As [[LatestVote]], the oldest first: the untimed rated first, the unrated still last. */
  case object OldestVote
      extends ListOrder("oldest-vote", Seq(UnratedLast -> 1, VoteTime -> 1) ++ FileOrder.columns) {
    override def byVoteTime: Boolean = true
  }

  /** A yes/no round's files by all the jurors' votes together, ties by page id: a list of
    * them all ([[RoundList.aggregateBinary]]); by rate in any other list.
    */
  final case class Binary(order: BinaryOrder) extends ListOrder(order.param, order.columns :+ ("s.page_id" -> 1)) {
    override def messageKey: String = order.messageKey
  }

  /** The comments report's files by their latest comment in its scope ([[CommentScope]]), the
    * latest first; then in file order. Its column needs the round's contest and the scope, so a
    * list gives it ([[RoundList.orderColumns]], `SelectionQuery.latestComment`); only the
    * comments report ([[GalleryView.comments]]) has it, another view's list is by rate instead.
    */
  case object LatestComment extends ListOrder("latest-comment", Nil)

  // lazy: LatestVote and OldestVote read UnratedLast and VoteTime, so either initialised first
  // initialises ListOrder, whose eager list would then hold it as null
  lazy val all: Seq[ListOrder] =
    Seq(FileOrder, ByRate, LatestVote, OldestVote, LatestComment) ++ BinaryOrder.all.map(Binary)

  def parse(param: String): Option[ListOrder] = all.find(_.param == param)
}
