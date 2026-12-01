package controllers

import db.scalikejdbc.{Round, RoundCriterion, User}
import play.api.i18n.Messages
import scalikejdbc.DBSession
import services.distribution.{RoundJobGate, RoundJobHold, RoundQuorum, SourcePreview}
import services.jobs.{Job, JobError}

/** Whether one of a round's settings can change now, and if not, why ([[RoundEditState]]). */
sealed trait SettingLock {

  /** Changed on the round form now. */
  def editable: Boolean = false

  /** Why it isn't changed on the round form now: a message key and its arguments. None when it is. */
  def reason: Option[(String, Seq[String])] = None

  /** [[reason]] in the viewer's language; empty when it is editable. */
  def text(implicit messages: Messages): String = reason.fold("") { case (key, args) => messages(key, args: _*) }
}

object SettingLock {

  /** Changed on the round form now. */
  case object Editable extends SettingLock {
    override def editable: Boolean = true
  }

  /** Locked on the round form, changed now on a page of its own: the source and filters by "Edit source and
    * filters…" (R2b, R4), the jurors per file by "Change…" (R5). `key`: the form's text saying so.
    */
  final case class Elsewhere(key: String) extends SettingLock {
    override def reason: Option[(String, Seq[String])] = Some(key -> Nil)
  }

  /** Not changeable now: `key` (with `args`) says why. */
  final case class Locked(key: String, args: Seq[String] = Nil) extends SettingLock {
    override def reason: Option[(String, Seq[String])] = Some(key -> args)
  }
}

/** Which of a round's settings can change now, where, and why not: the one computation of the round form's locks
  * (round info plan, docs/plans/2026-12-01-round-settings-page.md §5 and I1), which the form and the Round info page
  * both read, so that neither offers a change the other would refuse.
  *
  * The facts are read once by [[RoundEditState.load]]; the locks are pure functions of them. A new round's form is
  * [[RoundEditState.NewRound]].
  *
  * @param stored         the round as saved; None for a new round's form (or a round no longer found)
  * @param isNew          the form of a new round
  * @param reapply        held in review with no vote and no job ([[services.RoundService.reapplyable]]): its filters
  *                       editable, "Re-apply filters" (P3-5)
  * @param takenFrom      a later round of the contest takes its files ([[RoundController.takenFrom]])
  * @param startedCriteria a rated round's stored criteria once it is started ([[RoundCriterion.started]]: running or
  *                       with a vote, criterion rates included, as the save checks): they can't change
  *                       ([[RoundCriterion.update]]), so the form lists them read only. None for a round not started
  *                       (stopped before its first vote: the selects) and for a yes/no or comments-only round
  * @param quorumChange   a running or stopped round whose jurors per file can change ([[RoundQuorum.offered]]): whether
  *                       the viewer sees the other jurors' votes in it ([[RoundQuorumController.mayPreview]]; false: an
  *                       admin who is a juror of the round); None: not offered
  * @param sourceEdit     beside a distributed round's source: "Edit source and filters…", or why not
  *                       ([[RoundSourcePreviewController.sourceEditState]])
  * @param halfApplied    the round's source edit or change of its jurors per file that failed after its commit
  *                       ([[RoundJobGate.halfApplied]])
  * @param scoreRuleRefusal why its file score can't change now: a change to a round taking its files half applied
  *                       ([[RoundJobGate.scoreRuleRefusal]], the save's refusal)
  * @param hold           a job of its own holding the round, as the Rounds page shows it ([[RoundJobHold]])
  */
final case class RoundEditState(
    stored: Option[Round] = None,
    isNew: Boolean = true,
    reapply: Boolean = false,
    takenFrom: Boolean = false,
    startedCriteria: Option[Seq[Long]] = None,
    quorumChange: Option[Boolean] = None,
    sourceEdit: Option[SourceEditState] = None,
    halfApplied: Option[Job] = None,
    scoreRuleRefusal: Option[JobError] = None,
    hold: Option[RoundJobHold] = None
) {
  import RoundEditState._
  import SettingLock._

  /** The rating type of a round being set up can change (#184): a re-apply's round no later round takes files from. */
  def ratesEditable: Boolean = reapply && !takenFrom

  /** An existing yes/no or comments-only round, by its stored rating (which the form doesn't change unless the round
    * is being set up): no criteria, no worst mark.
    */
  def unratedRound: Boolean = stored.exists(!_.isRated) && !ratesEditable

  /** A started rated round's stored criteria, listed read only. */
  def lockedCriteria: Option[Seq[Long]] = startedCriteria

  /** While a change to the round is half applied: "Leave out conflicts of interest" held at its stored value. */
  def coiHeld: Option[Boolean] = for (s <- stored; _ <- halfApplied) yield s.excludeCoi

  /** Distributed: running or stopped after its first distribution ([[SourcePreview.editable]]). */
  def distributed: Boolean = stored.exists(SourcePreview.editable)

  // ── the locks, a setting each (or a group of settings changed together) ─────────────────────────

  /** The name, the track label, the directions, the coordinator note and the deadline: saved any time. */
  def details: SettingLock = Editable

  /** The file source and everything that chooses the files: previous rounds and their vote filters, the cut, the
    * filters, "Leave out files in rounds" (V95). A new round's and a round being set up's on the form; a distributed
    * round's by "Edit source and filters…", or why not (half applied, a juror of the open round: the note beside the
    * source, [[sourceEdit]], says it); else locked.
    */
  def filters: SettingLock =
    if (isNew || reapply) Editable
    else sourceEdit match {
      case Some(SourceEditState.Offered) => Elsewhere(FiltersSourceEditKey)
      case Some(_)                       => Locked(FiltersSourceNoteKey)
      case None                          => Locked(FiltersLockedKey)
    }

  /** The upload dates (V121): chosen for a new round and a re-apply, else read only. */
  def uploadDates: SettingLock = if (isNew || reapply) Editable else Locked(UploadLockedKey)

  /** The rating type: a new round's, and a round being set up's (#184); else locked. */
  def rates: SettingLock = if (isNew || ratesEditable) Editable else Locked(RatesLockedHelpKey)

  /** A rated round's criteria: locked once it is started. */
  def criteria: SettingLock = if (startedCriteria.isDefined) Locked(CriteriaLockedKey) else Editable

  /** The file score (V90): refused while a change to a round taking its files is half applied (the save's refusal,
    * whose text says "Nothing was saved"; the form shows no lock for it).
    */
  def scoreRule: SettingLock = scoreRuleRefusal.fold[SettingLock](Editable)(e => Locked(e.key, e.args))

  /** The worst mark (V92), of a rated round: saved any time. */
  def worstMark: SettingLock = Editable

  /** "Leave out conflicts of interest": held while a change to the round is half applied (decision Q2). */
  def excludeCoi: SettingLock = if (coiHeld.isDefined) Locked(CoiLockedKey) else Editable

  /** The jurors per file: chosen with the jurors on the jurors form before the round is distributed; then "Change…"
    * on its own page for those who see the other jurors' votes, or why not; never on the round form.
    */
  def jurorsPerFile: SettingLock = quorumChange match {
    case Some(true)  => Elsewhere(QuorumChangeKey)
    case Some(false) => Locked(OwnVotesKey)
    case None        => Locked(QuorumLockedKey)
  }

  /** The reason under the form's jurors per file, if any: [[jurorsPerFile]]'s, but for an admin who is a juror of the
    * round, who is told once, beside the source (the note's own text, [[SourceEditState.Juror]]).
    */
  def jurorsPerFileSaidBesideSource: Boolean =
    quorumChange.contains(false) && sourceEdit.contains(SourceEditState.Juror)
}

object RoundEditState {

  /** A new round's form: all its settings chosen there (the jurors and their number on the jurors form). */
  val NewRound: RoundEditState = RoundEditState()

  val FiltersLockedKey = "round.filters.locked"
  val FiltersSourceEditKey = "round.filters.locked.source.edit"
  val FiltersSourceNoteKey = "round.filters.locked.source.note"
  val UploadLockedKey = "round.upload.locked"
  val RatesLockedHelpKey = "round.rates.locked.help"
  val CriteriaLockedKey = "criteria.locked"
  val CoiLockedKey = "round.half.applied.coi.locked"
  val QuorumLockedKey = "round.distribution.locked"
  val QuorumChangeKey = "round.distribution.change"
  val OwnVotesKey = "round.own.votes.changes"

  /** Every reason's key but the score rule's ([[RoundJobGate.ScoreRuleKey]]). */
  val Keys: Seq[String] = Seq(FiltersLockedKey, FiltersSourceEditKey, FiltersSourceNoteKey, UploadLockedKey,
    RatesLockedHelpKey, CriteriaLockedKey, CoiLockedKey, QuorumLockedKey, QuorumChangeKey, OwnVotesKey)

  /** The state of a saved round for `user`: its facts read here, in plain reads on `session` (never a write
    * transaction's: the viewer's checks, [[RoundSourcePreviewController.sourceEditState]] and
    * [[RoundQuorumController.mayPreview]], read the viewer's memberships and votes on their own connections).
    *
    * @param rounds         the round's contest's rounds (the later rounds taking its files)
    * @param storedCriteria the round's stored criteria, if already read
    */
  def load(user: User, stored: Round, rounds: Seq[Round], storedCriteria: Option[Seq[Long]] = None)(implicit
      session: DBSession): RoundEditState = {
    val id = stored.getId
    RoundEditState(
      stored = Some(stored),
      isNew = false,
      reapply = services.RoundService.reapplyable(stored),
      takenFrom = RoundController.takenFrom(id, rounds),
      startedCriteria = Option.when(stored.isRated && RoundCriterion.started(id, criteriaRates = true))(
        storedCriteria.getOrElse(RoundCriterion.idsOf(id))),
      quorumChange = Option.when(RoundQuorum.offered(stored))(RoundQuorumController.mayPreview(user, stored)),
      sourceEdit = RoundSourcePreviewController.sourceEditState(user, stored),
      halfApplied = RoundJobGate.halfApplied(id),
      scoreRuleRefusal = RoundJobGate.scoreRuleRefusal(stored, rounds),
      hold = RoundJobHold.of(Seq(stored), Map.empty[Long, Job]).get(id)
    )
  }

  /** Whether a save may change the stored round's rating type (#184): being set up, no later round taking its files.
    * The form's [[RoundEditState.ratesEditable]], read for one save.
    */
  def ratesEditable(stored: Round, rounds: => Seq[Round])(implicit session: DBSession): Boolean =
    services.RoundService.reapplyable(stored) && !RoundController.takenFrom(stored.getId, rounds)
}
