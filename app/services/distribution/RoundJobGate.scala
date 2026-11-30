package services.distribution

import db.scalikejdbc.Round
import scalikejdbc._
import services.jobs.{Job, JobError, JobJdbc}

/** The round's jobs that save a change before they finish it: R4's source edit (`round_membership`) and R5's change
  * of the jurors per file (a `round_rebalance` quorum job). Once one failed after its commit ("half applied"), other
  * changes of the round's files or tasks wait for its Retry (or root's Abandon): a source preview, a source apply,
  * "Distribute new files", a juror's add, a reassign and another quorum change are refused
  * (docs/plans/2026-11-30-round-quorum.md §3). Cancel is hidden once it committed; Abandon is offered to root.
  */
object RoundJobGate {

  /** The round's newest quorum job that failed after saving the new N, also when a newer job of its kind exists: a job
    * that failed before its commit and was retried after a newer add or reassign can commit and fail again (review of
    * #261).
    */
  def quorumHalfApplied(roundId: Long)(implicit session: DBSession = AutoSession): Option[Job] =
    JobJdbc.failedOfSubject(RoundRebalanceHandler.Kind, RoundDistributionHandler.SubjectType, roundId)
      .find(j => RoundRebalanceHandler.isQuorum(j) && RoundRebalanceHandler.quorumStateOf(j).committed)

  /** The round's latest source edit or quorum change if it failed after its commit. */
  def halfApplied(roundId: Long)(implicit session: DBSession = AutoSession): Option[Job] =
    RoundMembershipHandler.halfApplied(roundId).orElse(quorumHalfApplied(roundId))

  /** The refusals' keys ([[keyOf]]). */
  val HalfAppliedKeys: Set[String] = Set(RoundMembershipHandler.HalfAppliedKey, RoundQuorum.HalfAppliedKey)

  /** The refusal's key for such a job: the source edit's or the quorum change's text. */
  def keyOf(job: Job): String =
    if (job.kind == RoundMembershipHandler.Kind) RoundMembershipHandler.HalfAppliedKey else RoundQuorum.HalfAppliedKey

  /** [[halfApplied]] as a refusal of the round's number. */
  def refusal(round: Round)(implicit session: DBSession = AutoSession): Option[JobError] =
    halfApplied(round.getId).map(j => JobError(keyOf(j), Seq(round.number.toString)))

  /** [[halfApplied]] as a distribution's refusal (the round form, the preview's POST and "Distribute new files" show
    * its key).
    */
  def requireNotHalfApplied(round: Round)(implicit session: DBSession = AutoSession): Unit =
    halfApplied(round.getId).foreach { j =>
      throw RoundDistributionHandler.ExcludeRoundsRefused(
        RoundDistributionHandler.ExcludeRoundsRefusal(keyOf(j), Seq(round.number.toString)),
        s"round ${round.getId}: job ${j.id} (${j.kind}) failed after saving its change, retry it first")
    }

  /** Whether the job's status may offer Cancel: not once a source edit or a quorum change saved its change. */
  def cancellable(job: Job): Boolean =
    RoundMembershipHandler.cancellable(job) &&
      !(job.kind == RoundRebalanceHandler.Kind && RoundRebalanceHandler.isQuorum(job) &&
        RoundRebalanceHandler.quorumStateOf(job).committed)

  /** Whether root may be offered Abandon beside the job: a source edit or a quorum change failed after its commit
    * (the POST checks that no Retry is possible). From the job's own row: no query.
    */
  def abandonOffered(job: Job): Boolean =
    RoundMembershipHandler.abandonOffered(job) || quorumAbandonOffered(job)

  def quorumAbandonOffered(job: Job): Boolean =
    job.kind == RoundRebalanceHandler.Kind && RoundRebalanceHandler.isQuorum(job) && job.isFailed &&
      RoundRebalanceHandler.quorumStateOf(job).committed
}
