package services.distribution

import db.scalikejdbc.Round
import scalikejdbc._
import services.jobs.{Job, JobJdbc}

/** A round held by a job of its own that moves its files ([[Round.heldCond]], the one definition: a juror's add or
  * reassign, a change of its jurors per file, an apply of a change of its files), as the Rounds page shows it
  * (finding F11 of the round-editing workflow review; the maintainer's decision of 2026-12-01): "Paused while …"
  * for a round that opens again when the job ends, "Stopped – …" for one that stays stopped, naming the job; the
  * action for that state (Stop, or Start), which is saved for the job's end ([[Round.setActiveOutcome]]), and a line
  * saying what happens when the job ends.
  *
  * @param job  the job holding the round
  * @param open the round opens to its jurors when the job ends (`active_before_freeze`: open when the job froze it,
  *             or started since)
  */
final case class RoundJobHold(job: Job, open: Boolean) {

  /** The Rounds page's state, with [[whatKey]]'s text as its argument. */
  def stateKey: String = if (open) RoundJobHold.PausedKey else RoundJobHold.StoppedKey

  /** What happens when the job ends. */
  def afterKey: String = if (open) RoundJobHold.AfterOpenKey else RoundJobHold.AfterStoppedKey

  /** What the job does, a clause ("a juror is being added"). */
  def whatKey: String = RoundJobHold.whatKey(job)
}

object RoundJobHold {

  val PausedKey = "round.held.paused"
  val StoppedKey = "round.held.stopped"
  val AfterOpenKey = "round.held.after.open"
  val AfterStoppedKey = "round.held.after.stopped"

  /** A start or a stop saved for the job's end (the flash): the round's number, its name, and [[whatKey]]'s text. */
  val SavedStartKey = "round.held.saved.start"
  val SavedStopKey = "round.held.saved.stop"

  /** What the job does ([[whatKey]]). */
  val SourceKey = "round.held.source"
  val QuorumKey = "round.held.quorum"
  val ReassignKey = "round.held.reassign"
  val AddKey = "round.held.add"
  val OtherKey = "round.held.other"
  val WhatKeys: Seq[String] = Seq(SourceKey, QuorumKey, ReassignKey, AddKey, OtherKey)

  /** Every key the hold is shown with (the messages files' completeness check). */
  val Keys: Seq[String] =
    Seq(PausedKey, StoppedKey, AfterOpenKey, AfterStoppedKey, SavedStartKey, SavedStopKey) ++ WhatKeys

  /** What the job does: an apply of a change of the round's files, or, by the rebalance job's action
    * ([[RoundRebalanceHandler.actionOf]], matched exactly), a juror's add, a reassign of a juror's files or a change of
    * its jurors per file.
    */
  def whatKey(job: Job): String =
    if (job.kind == RoundMembershipHandler.Kind) SourceKey
    else
      RoundRebalanceHandler.actionOf(job) match {
        case RoundRebalanceHandler.Action.Quorum   => QuorumKey
        case RoundRebalanceHandler.Action.Reassign => ReassignKey
        case RoundRebalanceHandler.Action.Add      => AddKey
        // an action this binary doesn't know (a later one's job): said in general
        case _                                     => OtherKey
      }

  /** Of `rounds`, those held ([[Round.heldByJob]], one read), each with its job: the Rounds page's latest one of the
    * round ([[RoundStartBlock.latestJobs]]) when it is an active job of the pausing kinds, else the one holding its
    * key, read.
    */
  def of(rounds: Seq[Round], latestJobs: Map[Long, Job])(implicit session: DBSession = AutoSession): Map[Long, RoundJobHold] =
    Round.heldByJob(rounds.flatMap(_.id)).flatMap { case (id, open) =>
      latestJobs.get(id).filter(j => j.isActive && RoundRebalanceHandler.PausingKinds.contains(j.kind))
        .orElse(JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(id)))
        .map(job => id -> RoundJobHold(job, open))
    }

  /** [[of]] for one round, read now. */
  def of(round: Round): Option[RoundJobHold] =
    round.id.flatMap(id => of(Seq(round), Map.empty[Long, Job]).get(id))

  /** The flash of a start or stop saved for the job's end. */
  def savedKey(active: Boolean): String = if (active) SavedStartKey else SavedStopKey
}
