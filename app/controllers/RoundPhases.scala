package controllers

import db.scalikejdbc.Round
import flow.Phase
import scalikejdbc.{AutoSession, DBSession}
import services.distribution.{RoundFreezes, RoundJobHold, RoundStartBlock}
import services.jobs.Job

/** A round's phase as the round pages' model names it (`flow.Phase`), from what the Rounds page already reads of
  * the round: its start block ([[RoundStartBlock.of]]), the job of its own that holds it ([[RoundJobHold]]) and
  * whether it was left frozen ([[RoundFreezes.leftFrozen]]); one frozen otherwise is frozen for a job of another
  * round. It adds no rule of its own, and every round has a
  * phase: one in a state nobody listed falls under the last rule that fits it (given out and not open: stopped).
  * Read by "Jurors and voting" ([[RoundJurorsPage]]) and by specs (docs/plans/2026-12-04-round-actions-core.md).
  */
object RoundPhases {

  /** The phase of `round`.
    *
    * @param latestJob  the round's latest job, as the Rounds page has it ([[RoundStartBlock.latestJobs]])
    * @param hold       the job of its own holding it, if one does
    * @param leftFrozen frozen with no job holding it
    * @param filesIn    its matching files, read only for a round held in review with no job to wait for
    */
  def of(round: Round, latestJob: Option[Job], hold: Option[RoundJobHold], leftFrozen: Boolean, filesIn: => Int): Phase =
    RoundStartBlock.of(round, latestJob) match {
      case Some(block) =>
        block match {
          case RoundStartBlock.Selecting                                        => Phase.Matching
          case RoundStartBlock.Distributing                                     => Phase.Distributing
          case RoundStartBlock.Cancelled                                        => Phase.CreationCancelled
          case RoundStartBlock.ReapplyFailed | RoundStartBlock.ReapplyCancelled => Phase.Unfinished
          case RoundStartBlock.NotDistributed                                   => if (filesIn == 0) Phase.NoFiles else Phase.Ready
          case RoundStartBlock.Failed                                           => Phase.CreationFailed
          case RoundStartBlock.Incomplete                                       => Phase.CreationIncomplete
        }
      case None =>
        hold match {
          case Some(h)            => if (h.open) Phase.HeldOpen else Phase.HeldStopped
          case None if leftFrozen => Phase.LeftFrozen
          // frozen, and a job holds each of its freezes: a job of another round that reads it
          case None if round.freezeCount > 0 => Phase.FrozenForOther
          case None                          => if (round.active) Phase.Open else Phase.Stopped
        }
    }

  /** [[of]], its inputs read now. */
  def read(round: Round)(implicit session: DBSession = AutoSession): Phase = {
    val jobs = RoundStartBlock.latestJobs(round.id.toSeq)
    of(round, round.id.flatMap(jobs.get), round.id.flatMap(RoundJobHold.of(Seq(round), jobs).get),
      RoundFreezes.leftFrozen(Seq(round)).nonEmpty, RoundNextStep.inCount(round))
  }
}
