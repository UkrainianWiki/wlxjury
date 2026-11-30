package services.distribution

import db.scalikejdbc.Round
import scalikejdbc._
import services.jobs.Job

/** A round held by a job of its own that moves its files ([[RoundRebalanceHandler.PausingKinds]]: a juror's add or
  * reassign, a change of its jurors per file, an apply of a change of its files), as the Rounds page shows it
  * (finding F11 of the round-editing workflow review): "Paused while …" for a round that was open (its jurors get
  * the paused page), "Stopped – …" for one that was stopped, with no Start or Stop; a start or stop posted anyway
  * is refused with [[RefusedKey]], changing nothing ([[Round.setActiveGuarded]] `refuseWhileHeld`).
  *
  * @param job  the job holding the round
  * @param open the round was open to its jurors when the job froze it (`active_before_freeze`), and opens again when
  *             it ends
  */
final case class RoundJobHold(job: Job, open: Boolean) {

  /** The Rounds page's state, with [[whatKey]]'s text as its argument. */
  def stateKey: String = if (open) RoundJobHold.PausedKey else RoundJobHold.StoppedKey

  /** What the job does, a clause ("a juror is being added"). */
  def whatKey: String = RoundJobHold.whatKey(job)
}

object RoundJobHold {

  val PausedKey = "round.held.paused"
  val StoppedKey = "round.held.stopped"

  /** A refused start or stop: the round's number, its name, and [[whatKey]]'s text. */
  val RefusedKey = "round.held.refused"

  /** What the job does ([[whatKey]]). */
  val SourceKey = "round.held.source"
  val QuorumKey = "round.held.quorum"
  val ReassignKey = "round.held.reassign"
  val AddKey = "round.held.add"
  val WhatKeys: Seq[String] = Seq(SourceKey, QuorumKey, ReassignKey, AddKey)

  /** Every key the hold is shown and refused with (the messages files' completeness check). */
  val Keys: Seq[String] = Seq(PausedKey, StoppedKey, RefusedKey) ++ WhatKeys

  /** What the job does: an apply of a change of the round's files, a change of its jurors per file, a reassign of a
    * juror's files, or a juror's add.
    */
  def whatKey(job: Job): String =
    if (job.kind == RoundMembershipHandler.Kind) SourceKey
    else if (RoundRebalanceHandler.isQuorum(job)) QuorumKey
    else if (RoundRebalanceHandler.fromOf(job).isDefined) ReassignKey
    else AddKey

  /** Of `rounds`, those held, from the Rounds page's latest jobs ([[RoundStartBlock.latestJobs]]): frozen, not being
    * created ([[Round.mayBePaused]]), their latest job an active one of the pausing kinds; whether each was open,
    * read in one query ([[Round.openToJurorsIds]]: a frozen round is open to its jurors as stored only if it was).
    */
  def of(rounds: Seq[Round], latestJobs: Map[Long, Job])(implicit session: DBSession = AutoSession): Map[Long, RoundJobHold] = {
    val held = rounds.flatMap(r => holding(r, latestJobs.get(r.getId)).map(r -> _))
    if (held.isEmpty) Map.empty
    else {
      val open = Round.openToJurorsIds(held.map(_._1))
      held.map { case (r, job) => r.getId -> RoundJobHold(job, open.contains(r.getId)) }.toMap
    }
  }

  /** [[of]] for one round, its latest job read now. */
  def of(round: Round): Option[RoundJobHold] =
    if (!round.mayBePaused) None
    else round.id.flatMap(id => of(Seq(round), RoundStartBlock.latestJobs(Seq(id))).get(id))

  private def holding(round: Round, latestJob: Option[Job]): Option[Job] =
    latestJob.filter(j => round.mayBePaused && j.isActive && RoundRebalanceHandler.PausingKinds.contains(j.kind))
}
