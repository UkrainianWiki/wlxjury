package services.distribution

import db.scalikejdbc._
import play.api.Logger
import scalikejdbc._
import services.jobs.{Job, JobError, JobScheduler}

import javax.inject.{Inject, Singleton}

/** Disqualifying a round's conflicts of interest, and requalifying its disqualified files, as the admin asks for them
  * (docs/plans/2026-12-06-disqualify-open-round.md, part 1, task 3): the Disqualified tab's two buttons and the round
  * form's "Leave out conflicts of interest". No request writes the files: under the round's lock the refusals are
  * checked and the files fixed, then a `round_conflicts` job is queued ([[RoundConflictsHandler]]), which writes them a
  * window at a time, holding the round.
  *
  * An open round and a stopped one are both taken (part 3): the job pauses an open round for its jurors and reopens it.
  * A refusal met here, before any job exists, has the tab's words ([[RoundConflictsService.pressed]]: `coi.action.setup`,
  * `coi.action.busy`, a change half applied's own key, `coi.disqualify.frozen`, and `round.own.votes.changes` for an
  * admin who judges the open round); the job's own keys (`job.error.coi.*`) are for a job refused at its "pause".
  */
@Singleton
class RoundConflictsService @Inject() (jobs: JobScheduler) {

  import RoundConflictsService._

  /** [[queueIn]] in its own transaction, then the job started and logged after the commit. */
  def queue(user: User, round: Round, action: String, selection: Selection, reason: Option[String],
      source: String): Either[JobError, Job] = {
    val result = WriteTx.write(implicit session => queueIn(user, round, action, selection, reason, source))
    result.foreach(started)
    result
  }

  /** In the caller's transaction: the round locked first ([[RoundRebalanceHandler.lockRun]], recorded), the refusal
    * ([[RoundConflictsHandler.refusal]], in the tab's words), the files fixed from `selection` as they are now, and the
    * job queued (the round's dedupe key: a second press finds the first job, [[JobScheduler.enqueue]]'s `Left`). The
    * caller starts it after its commit ([[started]]).
    *
    * @return the job, or why not: a refusal, no file to do ([[staleKey]]), a requalify's reason missing
    */
  def queueIn(user: User, round: Round, action: String, selection: Selection, reason: Option[String], source: String,
      ask: Option[NewFilesAsk] = None)(implicit session: DBSession): Either[JobError, Job] = {
    val roundId = round.getId
    val n = round.number.toString
    RoundRebalanceHandler.lockRun(roundId) match {
      case None => Left(JobError("error.round.not.found"))
      case Some(run) =>
        val now = Round.findById(roundId).getOrElse(round)
        val requalify = action == RoundConflictsHandler.Action.Requalify
        if (!RoundConflictsHandler.Action.All.contains(action)) Left(JobError("error.invalid"))
        else if (requalify && !reason.exists(RoundConflicts.RequalifyReason.All.contains))
          Left(JobError("coi.requalify.reason.missing"))
        else RoundConflictsHandler.refusal(now, run, frozenByUs = false, by = user.id).map(pressed) match {
          case Some(refused) => Left(refused)
          case None =>
            filesOf(now, action, selection) match {
              case None                         => Left(JobError("error.invalid"))
              case Some(ids) if ids.isEmpty     => Left(JobError(staleKey(action, selection), Seq(n)))
              case Some(ids) =>
                jobs.enqueue(RoundConflictsHandler.newJob(now, action, ids, reason.filter(_ => requalify), source,
                  user.getId, ask.filter(_ => !requalify))).left.map(_ => JobError("coi.action.busy", Seq(n)))
            }
        }
    }
  }

  /** The round form's "Leave out conflicts of interest" newly ticked on an existing round, in the save's transaction:
    * a job of every conflict of interest of the round now ([[queueIn]], source `form`), and the flag
    * ([[Round.writeExcludeCoi]]) under the round's lock, unless a job holds the round's key, it is being set up, a
    * change of it is half applied, or the admin judges the open round ([[FlagUnset]]): its later distributions read the
    * flag, also on a round frozen for another round's job and on one with no conflicts (review finding 4). An open round
    * is taken as a stopped one: the job pauses it for its jurors meanwhile (part 3). The caller starts the job after its commit ([[started]]). `ask`: the
    * form's "Distribute new files", "Add files" or "Also give out the waiting files" asked with the tick, which the job
    * queues as its follow-up once done ([[NewFilesAsk]]): the job holds the round's key until then.
    *
    * The distribution asked is checked first, as a dry run under the round's lock, by the function the job's last step
    * asks ([[RoundDistributionHandler.newFilesRefusal]]: the jury, a failed fill, the rounds it leaves out or that leave
    * it out, a previous round held): refused, the job is queued without it, and the refusal comes back with the job
    * (`notAsked`) for the form to say, as a refused "Distribute new files" is said (refix V1). A job refused itself
    * returns no such refusal: the caller distributes after its commit as without the tick, and that distribution says its
    * own refusal.
    */
  def leaveOutIn(user: User, round: Round, ask: Option[NewFilesAsk] = None)(implicit
      session: DBSession): LeaveOut = {
    val refused = ask.flatMap(a => Round.findById(round.getId).flatMap(now => RoundDistributionHandler.newFilesRefusal(now, a)))
    val queued = queueIn(user, round, RoundConflictsHandler.Action.Disqualify, Selection.All, None,
      RoundConflictsHandler.Source.Form, if (refused.isEmpty) ask else None)
    if (queued.fold(e => !FlagUnset(e.key), _ => true)) Round.writeExcludeCoi(round.getId, excludeCoi = true)
    LeaveOut(queued, refused.filter(_ => queued.isRight))
  }

  /** After the commit of the transaction that queued `job`: it is logged (ids and counts) and started. */
  def started(job: Job): Unit = {
    logger.info(s"coi_job_queued roundId=${RoundConflictsHandler.roundIdOf(job)} jobId=${job.id} " +
      s"action=${RoundConflictsHandler.loggedAction(job)} accountId=${job.createdBy.getOrElse(0L)} " +
      s"asked=${RoundConflictsHandler.askedOf(job)} source=${RoundConflictsHandler.loggedSource(job)}")
    jobs.started(job.id)
  }
}

object RoundConflictsService {

  private val logger: Logger = RoundConflicts.logger

  /** [[RoundConflictsService.leaveOutIn]]'s outcome: the job queued, or why not; with the job, the refusal of the
    * distribution asked with the tick, queued without it then (refix V1).
    */
  final case class LeaveOut(queued: Either[JobError, Job], notAsked: Option[JobError] = None)

  /** Which files the admin asked for. */
  sealed trait Selection
  object Selection {

    /** Every one: a disqualify's every conflict of interest of the round now, a requalify's every disqualified file. */
    case object All extends Selection

    /** A disqualify's conflicts of interest whose author is one of these people (account ids: the Disqualified tab's
      * people ticked, part 2). Only the contest's people with a conflict of interest are matched: an id of anyone else
      * (another contest's account, someone with no conflict, no account) selects nothing. Not for a requalify.
      */
    final case class People(userIds: Seq[Long]) extends Selection

    /** A requalify's files disqualified as conflicts of interest whose conflict has ended: their author is no one's
      * account of the contest's people now ([[RoundConflicts.endedFiles]]; the tab's "Requalify the files whose
      * conflict has ended", part 2). Not for a disqualify.
      */
    case object Ended extends Selection

    /** These files (the tab's ticked ones): a disqualify's those that are conflicts of interest now and `in` or
      * `deleted`; a requalify's those disqualified now. Any other (another round's, crafted, stale) is left out.
      */
    final case class Pages(pageIds: Seq[Long]) extends Selection
  }

  /** The tab's and the round form's words for an admin who judges the open round (a constant: [[TabKeys]] and
    * [[FlagUnset]] read it as the object starts).
    */
  final val OwnVotesKey = "round.own.votes.changes"

  /** The words the tab shows for a refusal met when the admin presses (the job's own key → the tab's): one mapping, the
    * parity spec holds it to `flow.RoundActions`. A change half applied keeps its own key.
    */
  val TabKeys: Map[String, String] = Map(
    RoundConflictsHandler.SetupKey  -> "coi.action.setup",
    RoundConflictsHandler.BusyKey   -> "coi.action.busy",
    RoundConflictsHandler.FrozenKey -> "coi.disqualify.frozen",
    // an admin who judges the open round: as a source change tells them (RoundEditState.OwnVotesKey)
    RoundConflictsHandler.OwnVotesKey -> OwnVotesKey)

  /** The refusals after which the round form's tick sets no flag ([[RoundConflictsService.leaveOutIn]]): a job of the
    * round's key, being set up, a change half applied (refused before as a whole, `RoundJobGate.CoiKey`), an admin who
    * judges the open round (who changes neither its source and filters nor its files).
    */
  val FlagUnset: Set[String] = Set("coi.action.busy", "coi.action.setup", OwnVotesKey) ++ RoundJobGate.HalfAppliedKeys

  /** Said after "queued" of a round open to its jurors when the admin pressed (`round` as the request read it): it is
    * paused for them while the job runs. Empty for any other round.
    */
  def pausedNote(round: Round)(implicit messages: play.api.i18n.Messages): String =
    if (round.active && !round.distributing && round.freezeCount == 0) " " + messages(PausedKey, round.number) else ""

  /** [[pausedNote]]'s words. */
  val PausedKey: String = "coi.paused.meanwhile"

  /** A refusal of the job ([[RoundConflictsHandler.refusal]]) in the tab's words ([[TabKeys]]). */
  def pressed(error: JobError): JobError = error.copy(key = TabKeys.getOrElse(error.key, error.key))

  /** Nothing to do: none of the files asked is a conflict of interest now (a disqualify; of the people ticked, for
    * theirs) or disqualified now (a requalify; none whose conflict has ended, for those).
    */
  def staleKey(action: String, selection: Selection = Selection.All): String =
    (action == RoundConflictsHandler.Action.Requalify, selection) match {
      case (true, Selection.Ended)      => "coi.requalify.ended.stale"
      case (true, _)                    => "coi.requalify.stale"
      case (false, Selection.People(_)) => "coi.disqualify.people.stale"
      case (false, _)                   => "coi.disqualify.stale"
    }

  /** The files of `selection` as they are now, under the caller's round lock (plain reads: every writer of the round's
    * rows holds it); None for a selection the action doesn't take (people for a requalify, ended for a disqualify).
    * Nothing of the request reaches SQL but numbers (page ids) and the requalify reason's code, one of a fixed list
    * (stored with the job): the people are matched among the contest's own in memory, and only their accounts, as
    * stored, are read by.
    */
  private[distribution] def filesOf(round: Round, action: String, selection: Selection)(implicit session: DBSession): Option[Seq[Long]] = {
    val roundId = round.getId
    lazy val members = CoiMembers.forContest(round.contestId)
    def conflicts(of: Map[String, CoiMembers.Member], only: Option[Seq[Long]]) = CoiMembers.roundFiles(roundId, of, only = only)
    if (action == RoundConflictsHandler.Action.Requalify) selection match {
      case Selection.All         => Some(RoundImageJdbc.disqualified(roundId).map(_.pageId))
      case Selection.Pages(ids)  =>
        Some(RoundImageJdbc.statuses(roundId, ids).collect { case (p, RoundImageJdbc.Status.Dq) => p }.toSeq.sorted)
      case Selection.Ended       => Some(RoundConflicts.endedFiles(roundId, members))
      case Selection.People(_)   => None
    }
    else selection match {
      case Selection.All          => Some(conflicts(members, None).map(_._1))
      case Selection.People(ids)  =>
        val wanted = ids.toSet
        Some(conflicts(members.filter { case (_, m) => wanted(m.userId) }, None).map(_._1))
      case Selection.Pages(ids)   => Some(if (ids.isEmpty) Nil else conflicts(members, Some(ids)).map(_._1))
      case Selection.Ended        => None
    }
  }
}
