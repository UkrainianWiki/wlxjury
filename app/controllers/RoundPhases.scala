package controllers

import db.scalikejdbc.{Round, RoundImageJdbc}
import flow.Phase
import scalikejdbc.{AutoSession, DBSession}
import services.distribution.{RoundConflictsHandler, RoundDistributionHandler, RoundFreezes, RoundJobHold,
  RoundRebalanceHandler, RoundStartBlock}
import services.jobs.{Job, JobJdbc}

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

  /** The readings of many rounds ([[readings]]), with what they were read from, for a page that shows these too (the
    * Rounds page: its jobs column, its holds, the rounds left frozen, the setup steps' matching files).
    *
    * @param byKind     the rounds' latest job of each kind ([[RoundStartBlock.latestByKind]])
    * @param jobs       each round's latest job of any of those kinds ([[RoundStartBlock.latestOf]])
    * @param holds      the rounds held by a job of their own
    * @param leftFrozen the rounds left frozen, with their excess ([[RoundFreezes.leftFrozen]])
    * @param filesIn    the matching files of the rounds held in review with no job to wait for, by their latest
    *                   distribution job: the only rounds whose count a phase or a setup step reads
    * @param byRound    each round's reading, as [[reading]] reads it alone
    */
  final case class Readings(byKind: Map[String, Map[Long, Job]], jobs: Map[Long, Job], holds: Map[Long, RoundJobHold],
      leftFrozen: Map[Long, Int], filesIn: Map[Long, Int], byRound: Map[Long, Reading]) {

    /** Each round's latest distribution job. */
    def distributions: Map[Long, Job] = byKind.getOrElse(RoundDistributionHandler.Kind, Map.empty)
  }

  /** The reading of each of `rounds`, read together: one statement of each kind for all of them, however many (the
    * latest jobs of each kind, the held rounds, the jobs holding freezes, the matching files), as the Rounds page reads
    * them (docs/db/practices.md §3.6). Each round's is the one [[reading]] gives it alone.
    */
  def readings(rounds: Seq[Round])(implicit session: DBSession = AutoSession): Readings = {
    val byKind  = RoundStartBlock.latestByKind(rounds.flatMap(_.id))
    val jobs    = RoundStartBlock.latestOf(byKind)
    val holds   = RoundJobHold.of(rounds, jobs)
    val frozen  = RoundFreezes.leftFrozen(rounds)
    val counts  = filesInOf(rounds, byKind.getOrElse(RoundDistributionHandler.Kind, Map.empty))
    val read    = readAll(rounds, byKind, jobs, holds, frozen, r => r.id.flatMap(counts.get).getOrElse(0))
    val byRound = rounds.zip(read).flatMap { case (r, rd) => r.id.map(_ -> rd) }.toMap
    Readings(byKind, jobs, holds, frozen, counts, byRound)
  }

  /** [[of]], its inputs read now, with them. */
  def reading(round: Round)(implicit session: DBSession = AutoSession): Reading =
    single(round, RoundStartBlock.latestByKind(round.id.toSeq), r => inCount(r))

  /** [[reading]], with the round's matching files (`filesIn`) as the caller read them already (File rules: with its
    * files' other states, in one statement).
    */
  def readingWith(round: Round, filesIn: Int)(implicit session: DBSession = AutoSession): Reading =
    single(round, RoundStartBlock.latestByKind(round.id.toSeq), _ => filesIn)

  /** [[reading]], with what the caller read already: the round's latest distribution job (`distribution`, as
    * [[RoundStartBlock.latestByKind]] reads it: the latest of its kind, any status) and its matching files
    * (`filesIn`, its `in` files of `round_image`); only the latest jobs of the pausing kinds (in one statement), the
    * hold and the freeze are read. The review page passes the job and the counts it reads for itself, so the header
    * shows the round as the page does.
    */
  def reading(round: Round, distribution: Option[Job], filesIn: => Int)(implicit session: DBSession): Reading = {
    val pausing = JobJdbc.latestBySubjectsOfKinds(RoundRebalanceHandler.PausingKinds,
      RoundDistributionHandler.SubjectType, round.id.toSeq)
    single(round, pausing + (RoundDistributionHandler.Kind -> round.id.flatMap(id => distribution.map(id -> _)).toMap),
      _ => filesIn)
  }

  /** [[of]], its inputs read now. */
  def read(round: Round)(implicit session: DBSession = AutoSession): Phase = reading(round).phase

  /** The matching files ([[RoundNextStep.inCount]]) of the rounds held in review with no job to wait for
    * ([[RoundStartBlock.NotDistributed]]) by their latest distribution job (their phase, and their setup step on the
    * Rounds page, [[RoundController.setupSteps]]), in one statement; none for no such round.
    */
  private def filesInOf(rounds: Seq[Round], distributions: Map[Long, Job])(implicit
      session: DBSession): Map[Long, Int] = {
    val needed = rounds.filter(r =>
      RoundStartBlock.of(r, r.id.flatMap(distributions.get)).contains(RoundStartBlock.NotDistributed)).flatMap(_.id)
    val counts = RoundImageJdbc.statusCountsOf(needed)
    needed.map(id => id -> counts.get(id).flatMap(_.get(RoundImageJdbc.Status.In)).getOrElse(0)).toMap
  }

  /** A round's matching files ([[RoundNextStep.inCount]]), in the caller's session. */
  private def inCount(round: Round)(implicit session: DBSession): Int =
    round.id.fold(0)(id => RoundImageJdbc.statusCounts(id).getOrElse(RoundImageJdbc.Status.In, 0))

  /** One round's reading from its latest jobs of each kind (`byKind`) and its matching files (`filesIn`, read only where
    * its phase asks for them).
    */
  private def single(round: Round, byKind: Map[String, Map[Long, Job]], filesIn: Round => Int)(implicit
      session: DBSession): Reading = {
    val jobs = RoundStartBlock.latestOf(byKind)
    readAll(Seq(round), byKind, jobs, RoundJobHold.of(Seq(round), jobs), RoundFreezes.leftFrozen(Seq(round)),
      filesIn).head
  }

  /** The readings of `rounds`, in their order, from what was read of them: their latest jobs of each kind (`byKind`)
    * and of any of those kinds (`jobs`), their holds, those left frozen and their matching files (`filesIn`, asked only
    * for a round whose phase reads them). Reads nothing itself.
    */
  private def readAll(rounds: Seq[Round], byKind: Map[String, Map[Long, Job]], jobs: Map[Long, Job],
      holds: Map[Long, RoundJobHold], frozen: Map[Long, Int], filesIn: Round => Int): Seq[Reading] = {
    def latestOfKind(kind: String, id: Option[Long]) = id.flatMap(i => byKind.get(kind).flatMap(_.get(i)))
    rounds.map { round =>
      val latestJob    = round.id.flatMap(jobs.get)
      val distribution = latestOfKind(RoundDistributionHandler.Kind, round.id)
      val hold         = round.id.flatMap(holds.get)
      // the phase's start block from the round's latest distribution job ([[of]]); the round's latest conflicts job,
      // read with the other pausing kinds' (no statement of its own): the Disqualified tab shows it, also behind a
      // newer job of another kind (a failed one keeps its Retry)
      Reading(of(round, distribution, hold, round.id.exists(frozen.contains), filesIn(round)), latestJob, distribution,
        hold, latestOfKind(RoundConflictsHandler.Kind, round.id))
    }
  }
}
