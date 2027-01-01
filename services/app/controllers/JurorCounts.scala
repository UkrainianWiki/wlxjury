package controllers

/** A juror's files in a round by top-level region (None: without a monument id) and rate
  * ([[db.scalikejdbc.rewrite.ImageDbNew.SelectionQuery.regionRateCounts]]).
  */
final case class JurorCounts(byRegionRate: Map[(Option[String], Int), Int], binary: Boolean = false) {

  /** The files per rate: the juror's tabs ([[RateDistribution]]). */
  def rates: Map[Int, Int] = byRegionRate.groupMapReduce(_._1._2)(_._2)(_ + _)

  /** The files the filter lists per region, every region of the juror's files kept (0 if
    * none), without the files without a monument id: the region nav's counts.
    */
  def regions(filter: VoteFilter): Map[String, Int] =
    byRegionRate.toSeq.collect { case ((Some(region), rate), n) => region -> (if (filter.matches(rate, binary)) n else 0) }
      .groupMapReduce(_._1)(_._2)(_ + _)

  /** The files the filter lists, in the region or in all of them: the list's total. */
  def total(filter: VoteFilter, region: Option[String]): Int =
    byRegionRate.toSeq.collect {
      case ((r, rate), n) if region.forall(r.contains) && filter.matches(rate, binary) => n
    }.sum
}
