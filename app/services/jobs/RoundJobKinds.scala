package services.jobs

/** The kinds of a round's jobs as the `job` table stores them, and the key one of them holds: what the queries over
  * rounds read, without the handlers that do the work (`services.distribution`), which take theirs from here.
  */
object RoundJobKinds {
  // constants (inlined where read), so that no object's start depends on another's
  final val Distribution = "round_distribution"
  final val Rebalance = "round_rebalance"
  final val Membership = "round_membership"
  final val Conflicts = "round_conflicts"

  /** `job.subject_type` of a round's jobs. */
  final val SubjectType = "round"

  /** The kinds that hold their round paused for its jurors
    * ([[services.distribution.RoundRebalanceHandler.PausingKinds]]).
    */
  val Pausing: Seq[String] = Seq(Rebalance, Membership, Conflicts)

  /** What [[distributionKey]] is of, before the round's id: a query appends the id. */
  final val DistributionKeyPrefix = Distribution + ":" + SubjectType + ":"

  /** The one key of a round's active distribution, which its other jobs that move its files hold too (V60). */
  def distributionKey(roundId: Long): String = DistributionKeyPrefix + roundId
}
