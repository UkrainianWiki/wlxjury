package controllers

import db.scalikejdbc.{Round, RoundCriterion, User}
import play.api.i18n.Messages
import scalikejdbc.{AutoSession, DBSession}
import services.distribution.{RoundJobGate, RoundJobHold, RoundQuorum, SourcePreview}
import services.jobs.{Job, JobError, JobJdbc}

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
  * (round info plan, docs/plans/2026-12-01-round-settings-page.md §5 and I1; the plan names it `RoundEditState.of`,
  * built as [[RoundEditState.load]]), which the form and the Round info page both read, so that neither offers a
  * change the other would refuse.
  *
  * The facts are read by [[RoundEditState.load]]; the locks are pure functions of them. The facts only the Round info
  * page needs ([[criterionIds]], [[scoreRuleRefusal]], [[hold]]) are read on demand, the first time a lock or the page
  * asks for them, so the round form's GET and its refused saves don't read them. A new round's form is
  * [[RoundEditState.NewRound]].
  *
  * "Being set up" is [[services.RoundService.reapplyable]]: held in review with no vote and no job, or a list round
  * whose creation's fill failed ([[services.RoundService.failedListCreation]]).
  *
  * @param stored         the round as saved; None for a new round's form (or a round no longer found)
  * @param isNew          the form of a new round
  * @param reapply        being set up ([[services.RoundService.reapplyable]]): its filters editable, "Re-apply
  *                       filters" (P3-5)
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
  * @param criterionIds   a rated round's stored criteria, started or not (on demand: the worst mark's lock)
  * @param scoreRuleRefusal why its file score can't change now: a change to a round taking its files half applied
  *                       ([[RoundJobGate.scoreRuleRefusal]], the save's refusal; on demand)
  * @param hold           a job of its own holding the round, as the Rounds page shows it ([[RoundJobHold]]; on
  *                       demand). It locks nothing by itself: its job is active, so the round isn't being set up
  *                       ([[reapply]]), nor offered a change of its jurors per file
  * @param criteriaOff    criteria turned off for new setups ([[services.CriteriaSwitch]]): no round's criteria are
  *                       chosen or changed; a round that has some lists them read only
  * @param ratesFacts     why its rating would be locked: the later rounds taking its files, its job, its files given out
  *                       ([[RoundEditState.RatesFacts]]; on demand, read only when the rating is locked)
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
    criterionIds: RoundEditState.OnDemand[Seq[Long]] = RoundEditState.OnDemand.now(Nil),
    scoreRuleRefusal: RoundEditState.OnDemand[Option[JobError]] = RoundEditState.OnDemand.now(None),
    hold: RoundEditState.OnDemand[Option[RoundJobHold]] = RoundEditState.OnDemand.now(None),
    ratesFacts: RoundEditState.OnDemand[RoundEditState.RatesFacts] = RoundEditState.OnDemand.now(RoundEditState.RatesFacts()),
    criteriaOff: Boolean = false
) {
  import RoundEditState._
  import SettingLock._

  /** The rating type of a round being set up can change (#184): a re-apply's round no later round takes files from. */
  def ratesEditable: Boolean = reapply && !takenFrom

  /** An existing yes/no or comments-only round, by its stored rating (which the form doesn't change unless the round
    * is being set up): no criteria, no worst mark.
    */
  def unratedRound: Boolean = stored.exists(!_.isRated) && !ratesEditable

  /** A rated round's stored criteria listed read only: a started round's, and with criteria turned off any round's. */
  def lockedCriteria: Option[Seq[Long]] = if (criteriaOff && !isNew) Some(criterionIds.value) else startedCriteria

  /** No criteria section on the form: criteria turned off, and the round has none (a new round has none). */
  def criteriaHidden: Boolean = criteriaOff && (isNew || criterionIds.value.isEmpty)

  /** While a change to the round is half applied: "Leave out conflicts of interest" held at its stored value. */
  def coiHeld: Option[Boolean] = for (s <- stored; _ <- halfApplied) yield s.excludeCoi

  /** Distributed: running or stopped after its first distribution ([[SourcePreview.editable]]). */
  def distributed: Boolean = stored.exists(SourcePreview.editable)

  /** Being set up, in steps that each own their settings (docs/plans/2026-12-02-setup-wizard-steps.md D1): a new
    * round, a round held in review (not distributed yet: its jurors form distributes it, also while that job runs), or
    * one [[reapply]] takes (a list round whose creation's fill failed). Its form is step 1's, "Which files": the name,
    * the track and what decides the files; the rating, the jurors and the texts for the jurors (directions, coordinator
    * note, deadline) are the jurors form's, step 3. It ends exactly when the round leaves review, distributed (D4: then
    * the full form).
    */
  def settingUp: Boolean = isNew || reapply || stored.exists(_.inReview)

  /** Given out ([[RoundEditState.givenOut]]): its jury and the texts for its jurors are on "Jurors and voting", not on
    * the form.
    */
  def givenOut: Boolean = stored.exists(RoundEditState.givenOut)

  // ── the locks, a setting each (or a group of settings changed together) ─────────────────────────

  /** The name, the track label, the directions, the coordinator note and the deadline: saved any time (the texts on
    * the jurors form while the round is [[settingUp]], on "Jurors and voting" once it is [[givenOut]]).
    */
  def details: SettingLock = Editable

  /** The file source and everything that chooses the files: previous rounds and their vote filters, the cut, the
    * filters, "Leave out files in rounds" (V95). A new round's and a round being set up's on the form; a distributed
    * round's by "Edit source and filters…", or why not (half applied, a juror of the open round: the note beside the
    * source, [[sourceEdit]], says it); else locked ([[RoundEditState.FiltersLockedKey]]: votes, a job, a round neither
    * set up nor distributed, a viewer offered no source edit, a distributed round of a retired contest).
    */
  def filters: SettingLock =
    if (isNew || reapply) Editable
    else sourceEdit match {
      case Some(SourceEditState.Offered) => Elsewhere(FiltersSourceEditKey)
      case Some(_)                       => Locked(FiltersSourceNoteKey)
      case None                          => Locked(FiltersLockedKey)
    }

  /** The upload dates (V121): chosen for a new round and a round being set up, else read only. */
  def uploadDates: SettingLock = if (isNew || reapply) Editable else Locked(UploadLockedKey)

  /** The rating type: a new round's, and a round being set up's with no later round taking its files (#184); else
    * locked.
    *
    * Two rules decide it:
    *  - this form, the save's check before its transaction ([[RoundEditState.ratesEditable]]) and its check under the
    *    round's lock (`saveEdit`, since I2): being set up ([[services.RoundService.reapplyable]], which counts a list
    *    round whose creation's fill failed) and no later round taking its files;
    *  - the jurors form (`RoundReviewController.jurors`): in review with no active job, no vote, no later round taking
    *    its files. A list round whose creation's fill failed is not in review: its jurors form shows no form (its
    *    creation's state instead), so no rating type. RoundEditStateLoadSpec pins this.
    */
  def rates: SettingLock =
    if (isNew || ratesEditable) Editable
    else ratesReason(stored, ratesFacts.value) match { case (key, args) => Locked(key, args) }

  /** The vote type alone (the highest rate following [[rates]]): [[rates]]'s lock; else, with criteria turned off, held
    * at Rating for a rated round that has criteria (the maintainer's decision of 2026-12-01: its criteria can't be
    * dropped by mistake, as none could be chosen again).
    */
  def voteType: SettingLock =
    if (!rates.editable) rates
    else if (criteriaOff && stored.exists(_.isRated) && criterionIds.value.nonEmpty) Locked(VoteTypeCriteriaKey)
    else Editable

  /** A rated round's criteria: locked with criteria turned off, and once it is started. */
  def criteria: SettingLock =
    if (criteriaOff) Locked(CriteriaOffKey)
    else if (startedCriteria.isDefined) Locked(CriteriaLockedKey)
    else Editable

  /** The file score (V90): refused while a change to a round taking its files is half applied. Its reason is the save's
    * refusal ([[RoundJobGate.ScoreRuleKey]], "Nothing was saved: …") as a state: [[RoundEditState.ScoreRuleLockedKey]],
    * with the same arguments (the round's number, the taking round's), for the Round info page; the form shows no lock
    * for it.
    */
  def scoreRule: SettingLock = scoreRuleRefusal.value.fold[SettingLock](Editable)(e =>
    Locked(if (e.key == RoundJobGate.ScoreRuleKey) ScoreRuleLockedKey else e.key, e.args))

  /** The worst mark (V92): only for a rated round without criteria, as the save checks
    * ([[EditRound.WorstMarkRatedOnly]]); a new round's chosen with its rating. By the stored rating and criteria: a
    * yes/no round being set up gets it only with a rated type chosen on the form.
    */
  def worstMark: SettingLock =
    if (isNew || stored.exists(s => s.isRated && criterionIds.value.isEmpty)) Editable
    else Locked(WorstMarkKey)

  /** "Leave out conflicts of interest": held while a change to the round is half applied (decision Q2). */
  def excludeCoi: SettingLock = if (coiHeld.isDefined) Locked(CoiLockedKey) else Editable

  /** The jurors per file: chosen with the jurors on the jurors form before the round is distributed; then "Change…"
    * on its own page for those who see the other jurors' votes, or why not; never on the round form.
    */
  def jurorsPerFile: SettingLock = quorumChange match {
    case Some(true)  => Elsewhere(QuorumChangeKey)
    case Some(false) => Locked(OwnVotesKey)
    // not changeable here: a new round or one being set up, it is chosen on the jurors form with the jurors (its own reason, the
    // maintainer, 2026-12-02); distributed, no "Change…" now (a later round takes its files, a change half applied…)
    case None        => Locked(if (stored.forall(_.inReview)) QuorumSetupKey else QuorumLockedKey)
  }

  /** The reason under the form's jurors per file, if any: [[jurorsPerFile]]'s, but for an admin who is a juror of the
    * round, who is told once, beside the source (the note's own text, [[SourceEditState.Juror]]).
    */
  def jurorsPerFileSaidBesideSource: Boolean =
    quorumChange.contains(false) && sourceEdit.contains(SourceEditState.Juror)
}

object RoundEditState {

  /** A round given out: its first distribution done, neither being set up nor being created (no start block,
    * `services.distribution.RoundStartBlock.of`): open, stopped, held by a job or frozen. Its jury and the texts for
    * its jurors (directions, coordinator note, deadline) are changed on "Jurors and voting"
    * (docs/plans/2026-12-04-jurors-and-voting.md, part 1): the round form neither shows nor saves the texts.
    */
  def givenOut(round: Round): Boolean = !round.distributing

  /** A fact read the first time it is asked for, then kept. */
  final class OnDemand[+A] private (read: () => A) {
    lazy val value: A = read()
    override def toString: String = "OnDemand"
  }

  object OnDemand {
    def apply[A](read: => A): OnDemand[A] = new OnDemand(() => read)
    def now[A](value: A): OnDemand[A] = new OnDemand(() => value)
  }

  /** A new round's form: all its settings chosen there (the jurors and their number on the jurors form). */
  val NewRound: RoundEditState = RoundEditState()

  val FiltersLockedKey = "round.filters.locked"
  val FiltersSourceEditKey = "round.filters.locked.source.edit"
  val FiltersSourceNoteKey = "round.filters.locked.source.note"
  val UploadLockedKey = "round.upload.locked"
  /** The rating's lock, one reason per state (the maintainer's decision of 2026-12-01, docs/plans/2026-12-01-rating-lock-
    * new-rounds.md): the first that holds ([[ratesReason]]).
    */
  val RatesLockedDistributedKey = "round.rates.locked.distributed"
  val RatesLockedTakenKey = "round.rates.locked.taken"
  val RatesLockedJobKey = "round.rates.locked.job"
  val RatesLockedGivenKey = "round.rates.locked.given"
  val RatesLockedSetupKey = "round.rates.locked.setup"
  val RatesLockedKeys: Seq[String] =
    Seq(RatesLockedDistributedKey, RatesLockedTakenKey, RatesLockedJobKey, RatesLockedGivenKey, RatesLockedSetupKey)
  val CriteriaLockedKey = "criteria.locked"
  val CriteriaOffKey = "criteria.off"
  val VoteTypeCriteriaKey = "round.vote.type.locked.criteria"
  val WorstMarkKey: String = EditRound.WorstMarkRatedOnly
  val CoiLockedKey = "round.half.applied.coi.locked"
  val QuorumLockedKey = "round.distribution.locked"
  val QuorumSetupKey = "round.distribution.locked.setup"
  val QuorumChangeKey = "round.distribution.change"
  val OwnVotesKey = "round.own.votes.changes"
  /** The file score's reason as a state, not the save's refusal (its arguments: the round's number, the taking
    * round's), as "Leave out conflicts of interest" has [[CoiLockedKey]] beside the save's [[RoundJobGate.CoiKey]].
    */
  val ScoreRuleLockedKey: String = RoundJobGate.ScoreRuleKey + ".locked"

  /** Why a round's rating would be locked, beyond its stored state: the lowest number of a later round taking its files,
    * a job of the round queued or running, its files given out to jurors (a vote row: an unfinished distribution).
    */
  final case class RatesFacts(takenBy: Option[Long] = None, jobActive: Boolean = false, given: Boolean = false)

  /** The facts of `roundId`, read in `session` (a save's under the round's lock, or a page's plain reads). */
  def ratesFacts(roundId: Long, rounds: Seq[Round])(implicit session: DBSession): RatesFacts =
    RatesFacts(
      takenBy = rounds.filter(r => !r.id.contains(roundId) && r.deletedAt.isEmpty && r.previousIds.contains(roundId))
        .map(_.number).minOption,
      jobActive = JobJdbc.activeByDedupeKey(services.distribution.RoundDistributionHandler.dedupeKey(roundId)).isDefined,
      given = db.scalikejdbc.RoundImageJdbc.hasVotes(roundId))

  /** Why a locked rating can't change: the first that holds (the maintainer's decision of 2026-12-01) of
    *  1. distributed (not `distributing`: running, stopped, or later), even before any vote;
    *  1. a later round takes its files (the lowest such round's number);
    *  1. a job of the round queued or running;
    *  1. its files given out by a distribution that didn't finish;
    *  1. else: its files not found yet (a setup that failed or was cancelled).
    * The lock's rule itself is [[RoundEditState.ratesEditable]]'s (and the jurors form's and the saves'), unchanged.
    */
  def ratesReason(stored: Option[Round], facts: RatesFacts): (String, Seq[String]) =
    if (stored.exists(!_.distributing)) RatesLockedDistributedKey -> Nil
    else facts.takenBy match {
      case Some(number)          => RatesLockedTakenKey -> Seq(number.toString)
      case None if facts.jobActive => RatesLockedJobKey -> Nil
      case None if facts.given   => RatesLockedGivenKey -> Nil
      case None                  => RatesLockedSetupKey -> Nil
    }

  /** [[ratesReason]] of a stored round, its facts read in `session`. */
  def ratesLockReason(stored: Round, rounds: Seq[Round])(implicit session: DBSession): (String, Seq[String]) =
    ratesReason(Some(stored), ratesFacts(stored.getId, rounds))

  /** A refusal's text: the rating's (`round.rates.locked`, "{0} Nothing was saved.") with its reason (the reason's key and
    * arguments in `args`, translated here); any other key with its arguments as they are.
    */
  def refusalText(key: String, args: Seq[Any])(implicit messages: Messages): String =
    messages(key, refusalArgs(key, args): _*)

  /** A refusal's arguments as its text takes them: the rating's reason (its key and arguments) translated
    * ([[refusalText]]); any other refusal's as they are.
    */
  def refusalArgs(key: String, args: Seq[Any])(implicit messages: Messages): Seq[Any] =
    if (key == RoundController.RatesLockedKey && args.nonEmpty) Seq(messages(args.head.toString, args.tail: _*))
    else args

  /** Every reason's key. */
  val Keys: Seq[String] = Seq(FiltersLockedKey, FiltersSourceEditKey, FiltersSourceNoteKey, UploadLockedKey,
    RatesLockedDistributedKey, RatesLockedTakenKey, RatesLockedJobKey, RatesLockedGivenKey, RatesLockedSetupKey,
    CriteriaLockedKey, CriteriaOffKey, VoteTypeCriteriaKey, WorstMarkKey, CoiLockedKey, QuorumLockedKey, QuorumSetupKey, QuorumChangeKey, OwnVotesKey,
    ScoreRuleLockedKey)

  /** The state of a saved round for `user`, its facts read here in plain reads, each on its own connection
    * ([[scalikejdbc.AutoSession]]; the viewer's checks, [[RoundSourcePreviewController.sourceEditState]] and
    * [[RoundQuorumController.mayPreview]], read the viewer's memberships and votes the same way): never inside a
    * transaction. The on-demand facts are read when first asked for.
    *
    * @param rounds         the round's contest's rounds (the later rounds taking its files)
    * @param storedCriteria the round's stored criteria, if already read
    * @param criteriaEnabled criteria offered ([[services.CriteriaSwitch]]); off: [[criteriaOff]]
    */
  def load(user: User, stored: Round, rounds: Seq[Round], storedCriteria: Option[Seq[Long]] = None,
      criteriaEnabled: Boolean): RoundEditState = {
    implicit val session: DBSession = AutoSession
    val id = stored.getId
    val criterionIds = OnDemand(if (stored.isRated) storedCriteria.getOrElse(RoundCriterion.idsOf(id)) else Nil)
    RoundEditState(
      stored = Some(stored),
      isNew = false,
      reapply = services.RoundService.reapplyable(stored),
      takenFrom = RoundController.takenFrom(id, rounds),
      startedCriteria = Option.when(stored.isRated && RoundCriterion.started(id, criteriaRates = true))(criterionIds.value),
      quorumChange = Option.when(RoundQuorum.offered(stored))(RoundQuorumController.mayPreview(user, stored)),
      sourceEdit = RoundSourcePreviewController.sourceEditState(user, stored),
      halfApplied = RoundJobGate.halfApplied(id),
      criterionIds = criterionIds,
      scoreRuleRefusal = OnDemand(RoundJobGate.scoreRuleRefusal(stored, rounds)),
      hold = OnDemand(RoundJobHold.of(Seq(stored), Map.empty[Long, Job]).get(id)),
      ratesFacts = OnDemand(ratesFacts(id, rounds)),
      criteriaOff = !criteriaEnabled
    )
  }

  /** With criteria turned off, a rated round that has criteria keeps Rating as its vote type ([[voteType]]): a save, a
    * re-apply or Distribute ignores another vote type posted for it (its highest rate may still change).
    */
  def voteTypeHeld(stored: Round, criteriaEnabled: Boolean): Boolean =
    !criteriaEnabled && stored.isRated && stored.hasCriteria

  /** Whether a save may change the stored round's rating type (#184): being set up, no later round taking its files.
    * The form's [[RoundEditState.ratesEditable]], read for one save, before its transaction (plain reads).
    */
  def ratesEditable(stored: Round, rounds: => Seq[Round]): Boolean =
    services.RoundService.reapplyable(stored)(AutoSession) && !RoundController.takenFrom(stored.getId, rounds)
}
