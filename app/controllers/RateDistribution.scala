package controllers

/** A list's files by the Votes menu's choices (navbar.scala.html votesMenu): what each choice
  * would list ([[count]]), and whether its juror has files in the round ([[hasFiles]]: the
  * juror's menu and order menu show only then).
  */
final class RateDistribution private (counts: VoteFilter => Int, val hasFiles: Boolean) {

  /** From the files per rate (all regions; [[RateDistribution.fromRates]]): a file with any
    * rate counted, also as 0, is the juror's.
    */
  def this(rateMap: Map[Int, Int]) = this(RateDistribution.fromRates(rateMap), rateMap.nonEmpty)

  /** The files the choice would list. */
  def count(filter: VoteFilter): Int = counts(filter)

  def unrated: Int = count(VoteFilter.Unrated)

  def selected: Int = count(VoteFilter.Rate(1))

  def rejected: Int = count(VoteFilter.Rate(-1))

  def all: Int = count(VoteFilter.All)

  def rated: Int = count(VoteFilter.Rated)
}

object RateDistribution {

  /** No counts: all the jurors' votes, or a page without a round's list. */
  val empty: RateDistribution = new RateDistribution(Map.empty[Int, Int])

  /** The choices' counts from the files per rate: rated is every file not unrated. */
  def fromRates(rateMap: Map[Int, Int])(filter: VoteFilter): Int = filter match {
    case VoteFilter.All     => rateMap.values.sum
    case VoteFilter.Unrated => rateMap.getOrElse(0, 0)
    case VoteFilter.Rated   => rateMap.values.sum - rateMap.getOrElse(0, 0)
    case VoteFilter.Rate(n) => rateMap.getOrElse(n, 0)
  }

  /** A juror's counts in the list's region (all of them for None), each choice counting what it
    * opens there (D8 of the navigation proposal v3: a choice keeps the region), as the pager's
    * total ([[JurorCounts.total]]): no query of its own. The juror has files if they have any in
    * the round, in any region.
    */
  def of(counts: JurorCounts, region: Option[String]): RateDistribution =
    new RateDistribution(counts.total(_, region), counts.byRegionRate.nonEmpty)

  /** Each choice's count read on its own (a round of sub-regions in one of them, whose juror
    * counts are by top-level region: one count per choice, [[RoundList.count]]); a choice not
    * given counts 0.
    */
  def ofChoices(counts: Map[VoteFilter, Int], hasFiles: Boolean): RateDistribution =
    new RateDistribution(counts.getOrElse(_, 0), hasFiles)
}
