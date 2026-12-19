package services.distribution

import db.scalikejdbc.{PoolTxRunner, Round}
import scalikejdbc._
import services.jobs.{Job, JobJdbc}

/** A round held by a job of its own that moves its files ([[Round.heldCond]], the one definition: a juror's add or
  * reassign, a change of its jurors per file, an apply of a change of its files), as the Rounds page shows it
  * (finding F11 of the round-editing workflow review; the maintainer's decision of 2026-12-01): "Paused while …"
  * for a round that opens again when the job ends, "Stopped – …" for one that stays stopped, naming the job; the
  * action for that state (Stop, or Start), which is saved for the job's end ([[Round.setActiveOutcome]]), and a line
  * saying what happens when the job ends.
  *
  * @param job       the job holding the round
  * @param open      the round opens to its jurors when the job ends (`active_before_freeze`: open when the job froze
  *                  it, or started since)
  * @param savedStop the latest start or stop saved while the job holds it was a Stop ("will be stopped", not "will
  *                  stay stopped")
  */
final case class RoundJobHold(job: Job, open: Boolean, savedStop: Boolean = false) {

  /** The Rounds page's state, with [[whatKey]]'s text as its argument. */
  def stateKey: String = if (open) RoundJobHold.PausedKey else RoundJobHold.StoppedKey

  /** What happens when the job ends. */
  def afterKey: String =
    if (open) RoundJobHold.AfterOpenKey
    else if (savedStop) RoundJobHold.AfterStoppedKey else RoundJobHold.AfterStaysStoppedKey

  /** What the job does, a clause ("a juror is being added"). */
  def whatKey: String = RoundJobHold.whatKey(job)
}

object RoundJobHold {

  val PausedKey = "round.held.paused"
  val StoppedKey = "round.held.stopped"
  val AfterOpenKey = "round.held.after.open"
  val AfterStoppedKey = "round.held.after.stopped"
  val AfterStaysStoppedKey = "round.held.after.stays.stopped"

  /** A reassign of the round queued, not yet holding it, when the round is stopped (the flash's warning,
    * [[queuedNeedingRunning]]): the round's number and what the job does ([[whatKey]]).
    */
  val QueuedKey = "round.held.queued"

  /** A start or a stop saved for the job's end (the flash): the round (views.RoundLabel) and [[whatKey]]'s text. */
  val SavedStartKey = "round.held.saved.start"
  val SavedStopKey = "round.held.saved.stop"

  /** What the job does ([[whatKey]]). */
  val SourceKey = "round.held.source"
  val QuorumKey = "round.held.quorum"
  val ReassignKey = "round.held.reassign"
  val AddKey = "round.held.add"
  val OtherKey = "round.held.other"

  /** A `round_conflicts` job ([[RoundConflictsHandler]]) disqualifying the round's conflicts of interest. */
  val CoiDisqualifyKey = "round.held.coi.disqualify"

  /** A `round_conflicts` job requalifying the round's disqualified files. */
  val CoiRequalifyKey = "round.held.coi.requalify"
  val WhatKeys: Seq[String] = Seq(SourceKey, QuorumKey, ReassignKey, AddKey, OtherKey, CoiDisqualifyKey, CoiRequalifyKey)

  /** Every key the hold is shown with (the messages files' completeness check). */
  val Keys: Seq[String] =
    Seq(PausedKey, StoppedKey, AfterOpenKey, AfterStoppedKey, AfterStaysStoppedKey, SavedStartKey, SavedStopKey,
      QueuedKey) ++ WhatKeys

  /** What the job does: an apply of a change of the round's files; by the conflicts job's action
    * ([[RoundConflictsHandler.actionOf]]), a disqualify or a requalify; or, by the rebalance job's action
    * ([[RoundRebalanceHandler.actionOf]], matched exactly), a juror's add, a reassign of a juror's files or a change of
    * its jurors per file.
    */
  def whatKey(job: Job): String =
    if (job.kind == RoundMembershipHandler.Kind) SourceKey
    else if (job.kind == RoundConflictsHandler.Kind)
      RoundConflictsHandler.actionOf(job) match {
        case RoundConflictsHandler.Action.Disqualify => CoiDisqualifyKey
        case RoundConflictsHandler.Action.Requalify  => CoiRequalifyKey
        case _                                       => OtherKey
      }
    else
      RoundRebalanceHandler.actionOf(job) match {
        case RoundRebalanceHandler.Action.Quorum   => QuorumKey
        case RoundRebalanceHandler.Action.Reassign => ReassignKey
        case RoundRebalanceHandler.Action.Add      => AddKey
        // an action this binary doesn't know (a later one's job): said in general
        case _ => OtherKey
      }

  /** Of `rounds`, those held ([[Round.heldByJob]], one read), each with its job: the Rounds page's latest one of the
    * round ([[RoundStartBlock.latestJobs]]) when it is an active job of the pausing kinds, else the one holding its
    * key (one read for those rounds); and, for a stopped one, whether a Stop was saved during the job (one read per
    * contest), so that the reads do not grow with the rounds.
    */
  def of(rounds: Seq[Round], latestJobs: Map[Long, Job])(implicit session: DBSession): Map[Long, RoundJobHold] = {
    val byId = rounds.flatMap(r => r.id.map(_ -> r)).toMap
    val held = Round.heldByJob(byId.keys.toSeq)
    def pausing(
        id: Long) = latestJobs.get(id).filter(j => j.isActive && RoundRebalanceHandler.PausingKinds.contains(j.kind))
    val keys = held.keys.toSeq.filter(pausing(_).isEmpty).map(RoundDistributionHandler.dedupeKey)
    val byKey = JobJdbc.activeByDedupeKeys(keys)
    val jobs = held.flatMap { case (id, _) =>
      pausing(id).orElse(byKey.get(RoundDistributionHandler.dedupeKey(id))).map(id -> _)
    }
    // a stopped round: stopped by a Stop saved during the job, or stopped before it (one read per contest, rare)
    val paths = Seq(db.scalikejdbc.RoundChanges.Path.StartDuringJob, db.scalikejdbc.RoundChanges.Path.StopDuringJob)
    val saved = jobs.keys.toSeq.filter(id => !held(id)).groupBy(byId(_).contestId).flatMap { case (contestId, ids) =>
      db.scalikejdbc.ContestChangeJdbc.latestRoundPathsSinceJobs(contestId, ids.map(id => id -> jobs(id).id), paths)
    }
    jobs.map { case (id, job) =>
      val open = held(id)
      id -> RoundJobHold(job, open,
        savedStop = !open && saved.get(id).contains(db.scalikejdbc.RoundChanges.Path.StopDuringJob))
    }
  }

  /** A job of the round's own queued or running that doesn't hold it yet (not frozen) and needs a running round: a
    * reassign ([[RoundRebalanceHandler.reassignRefusal]]; an add, a change of the jurors per file and a source apply
    * take a stopped round). A Stop applies at once, and such a job is refused when it runs, and can be retried (F11).
    */
  def queuedNeedingRunning(round: Round)(implicit session: DBSession): Option[Job] =
    round.id.filterNot(Round.isHeldByJob(_)).flatMap(id =>
      JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(id)))
      .filter(j =>
        j.kind == RoundRebalanceHandler.Kind &&
          RoundRebalanceHandler.actionOf(j) == RoundRebalanceHandler.Action.Reassign)

  /** [[of]] for one round, read now. */
  def of(round: Round): Option[RoundJobHold] =
    round.id.flatMap(id => PoolTxRunner.read(implicit s => of(Seq(round), Map.empty[Long, Job])).get(id))

  /** The flash of a start or stop saved for the job's end. */
  def savedKey(active: Boolean): String = if (active) SavedStartKey else SavedStopKey
}
