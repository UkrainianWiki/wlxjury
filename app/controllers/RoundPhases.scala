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
    * @param distribution the round's latest distribution job, the one its start block reads ([[RoundStartBlock.of]],
    *                     as Distribute's refusal does): a newer job of another kind changes no phase of a round being
    *                     set up
    * @param hold       the job of its own holding it, if one does
    * @param leftFrozen frozen with no job holding it
    * @param filesIn    its matching files, read only for a round held in review with no job to wait for
    */
  def of(round: Round, distribution: Option[Job], hold: Option[RoundJobHold], leftFrozen: Boolean, filesIn: => Int): Phase =
    RoundStartBlock.of(round, distribution) match {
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

  /** A round's phase with what it was read from: the round's latest job ([[RoundStartBlock.latestJobs]]), its latest
    * distribution job (read with it) and the job of its own holding it, for a caller that needs them too (the facts,
    * [[RoundActionFacts.read]]; the round's header, [[RoundHeader.of]]) without reading them again.
    */
  final case class Reading(phase: Phase, latestJob: Option[Job], latestDistribution: Option[Job], hold: Option[RoundJobHold],
      latestConflicts: Option[Job] = None)

  /** [[of]], its inputs read now, with them. */
  def reading(round: Round)(implicit session: DBSession = AutoSession): Reading =
    readingOf(round, RoundStartBlock.latestByKind(round.id.toSeq), RoundNextStep.inCount(round))

  /** [[reading]], with the round's matching files (`filesIn`) as the caller read them already (File rules: with its
    * files' other states, in one statement).
    */
  def readingWith(round: Round, filesIn: Int)(implicit session: DBSession = AutoSession): Reading =
    readingOf(round, RoundStartBlock.latestByKind(round.id.toSeq), filesIn)

  /** [[reading]], with what the caller read already: the round's latest distribution job (`distribution`, as
    * [[RoundStartBlock.latestByKind]] reads it: the latest of its kind, any status) and its matching files
    * (`filesIn`, its `in` files of `round_image`); only the latest jobs of the pausing kinds, the hold and the freeze
    * are read. The review page passes the job and the counts it reads for itself, so the header shows the round as the
    * page does.
    */
  def reading(round: Round, distribution: Option[Job], filesIn: => Int)(implicit session: DBSession): Reading = {
    val ids     = round.id.toSeq
    val pausing = services.distribution.RoundRebalanceHandler.PausingKinds.map(kind =>
      kind -> services.jobs.JobJdbc.latestBySubjects(kind, services.distribution.RoundDistributionHandler.SubjectType, ids)).toMap
    readingOf(round, pausing + (services.distribution.RoundDistributionHandler.Kind ->
      round.id.flatMap(id => distribution.map(id -> _)).toMap), filesIn)
  }

  private def readingOf(round: Round, byKind: Map[String, Map[Long, Job]], filesIn: => Int)(implicit
      session: DBSession): Reading = {
    val jobs      = RoundStartBlock.latestOf(byKind)
    val latestJob = round.id.flatMap(jobs.get)
    val hold      = round.id.flatMap(RoundJobHold.of(Seq(round), jobs).get)
    def latestOfKind(kind: String) = round.id.flatMap(id => byKind.get(kind).flatMap(_.get(id)))
    val distribution = latestOfKind(services.distribution.RoundDistributionHandler.Kind)
    // the round's latest conflicts job, read with the other pausing kinds' (no statement of its own): the Disqualified
    // tab shows it, also behind a newer job of another kind (a failed one keeps its Retry)
    Reading(of(round, distribution, hold, RoundFreezes.leftFrozen(Seq(round)).nonEmpty, filesIn),
      latestJob, distribution, hold, latestOfKind(services.distribution.RoundConflictsHandler.Kind))
  }

  /** [[of]], its inputs read now. */
  def read(round: Round)(implicit session: DBSession = AutoSession): Phase = reading(round).phase
}
