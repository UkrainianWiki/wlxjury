package controllers

import db.scalikejdbc.Round
import ua.org.wikimedia.wlx.jury.Vote

/** Which of a round's files a list has, by the viewer's votes on them: all, the unrated, the
  * rated (a rated round's: any vote, stars or a ✗; the filter is a rated round's only), or those
  * of one rate (a binary round's selected or rejected, a rated round's stars).
  *
  * @param param its value of a list URL's `filter`
  */
sealed abstract class VoteFilter(val param: String) {

  /** As [[db.scalikejdbc.rewrite.ImageDbNew.SelectionQuery]] has it. */
  def rate: Option[Int] = None
  def rated: Option[Boolean] = None

  /** Whether a file of this rate is in the list, as the query's `rate` and `rated` have it: rated
    * is a rated round's any vote (a ✗ included), a yes/no round's (`binary`) yes, as
    * `SelectionQuery.grades` reads them.
    */
  def matches(rate: Int, binary: Boolean): Boolean =
    this.rate.forall(_ == rate) && rated.forall(r =>
      if (!r) Vote.isUnrated(rate) else if (binary) Vote.isPositive(rate) else Vote.isVoted(rate))

  /** The filter in a round: itself if a round of its kind has it ([[VoteFilter.ofRound]]),
    * else all files. A binary round's selected (`Rate(1)`) is not a rated round's "rated 1",
    * nor the rated a binary round's selected: each goes by the round's kind, so a list
    * switched to a round of the other kind, or a URL of the other kind's filter, shows one of
    * the round's tabs.
    */
  def in(round: Round): VoteFilter = if (VoteFilter.ofRound(round).contains(this)) this else VoteFilter.All
}

object VoteFilter {

  case object All extends VoteFilter("all")

  case object Unrated extends VoteFilter("unrated") {
    override def rate: Option[Int] = Some(0)
  }

  case object Rated extends VoteFilter("rated") {
    override def rated: Option[Boolean] = Some(true)
  }

  final case class Rate(value: Int)
      extends VoteFilter(value match {
        case 1  => "selected"
        case -1 => "rejected"
        case n  => n.toString
      }) {
    override def rate: Option[Int] = Some(value)
  }

  def ofRate(rate: Int): VoteFilter = if (rate == 0) Unrated else Rate(rate)

  /** A round's filters, as its tabs have them: all files and the unrated, and the selected and
    * rejected (a binary round) or the rated: no link names one rate of a rated round.
    */
  def ofRound(round: Round): Seq[VoteFilter] =
    Seq(All, Unrated) ++ (if (round.isBinary) Seq(Rate(1), Rate(-1)) else Seq(Rated))

  def parse(param: String): Option[VoteFilter] = param match {
    case "all"      => Some(All)
    case "unrated"  => Some(Unrated)
    case "rated"    => Some(Rated)
    case "selected" => Some(Rate(1))
    case "rejected" => Some(Rate(-1))
    case n          => n.toIntOption.map(ofRate)
  }
}
