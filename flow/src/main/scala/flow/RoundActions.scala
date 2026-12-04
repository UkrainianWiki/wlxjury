package flow

/** Whether an action of a round is there for a viewer now. */
sealed trait Availability

object Availability {

  /** Shown, and it would be done. */
  case object Offered extends Availability

  /** It is this viewer's to ask for, and it would be refused now, with this message key: a page shows the reason
    * in the button's place.
    */
  final case class Refused(key: String) extends Availability

  /** Not there: not this viewer's, or nothing to do in this state. */
  case object Hidden extends Availability
}

/** What the round's phase does not say. The defaults are the favourable case.
  *
  * @param contestRetired   the round's contest is retired
  * @param legacy           no jurors' rows (`round_user`): a round from before them
  * @param busy             a job has the round's key and does not hold the round yet
  * @param halfApplied      a change of its files or of its jurors per file failed after saving: that refusal's key
  * @param realAdmin        the viewer administers by a real row, or a series grant that reaches the contest
  * @param hasJurors        the round has jurors
  * @param reviewFirst      its creation was to hold it in review
  * @param reapplyCancelled unfinished by a cancelled re-apply, not a failed one
  * @param hasVotes         a vote was cast in it
  * @param reassignable     a juror has unrated files and enough others can take them
  * @param abandonable      its failed change is one root may abandon
  */
final case class RoundFacts(
    contestRetired: Boolean = false,
    legacy: Boolean = false,
    busy: Boolean = false,
    halfApplied: Option[String] = None,
    realAdmin: Boolean = true,
    hasJurors: Boolean = true,
    reviewFirst: Boolean = true,
    reapplyCancelled: Boolean = false,
    hasVotes: Boolean = false,
    reassignable: Boolean = true,
    abandonable: Boolean = false
)

/** For every action of a round: offered, refused with its reason, or hidden, from the round's phase, the viewer and
  * a few facts (docs/plans/2026-12-04-round-pages-d.md §5). Each action follows the function of the application
  * that decides it today, check by check and in its order; the application's specs hold the two together. Every
  * `match` on the phase names all of them: a phase added later does not compile until each action says what it is
  * there.
  */
object RoundActions {

  import Availability._
  import Phase._

  private type Rule = (Phase, Viewer, RoundFacts) => Availability

  /** Those who administer the round; of them, those who see the other jurors' votes in it. */
  private def acts(v: Viewer): Boolean      = v == Viewer.Admin || v == Viewer.Root || v == Viewer.AdminJuror
  private def seesVotes(v: Viewer): Boolean = v == Viewer.Admin || v == Viewer.Root

  private def acting(rule: (Phase, RoundFacts) => Availability): Rule =
    (phase, viewer, facts) => if (acts(viewer)) rule(phase, facts) else Hidden

  private val Frozen    = "job.error.rebalance.frozen"
  private val SettingUp = "job.error.rebalance.setting.up"

  /** RoundRebalanceHandler.roundRefusal, then addOffered's job on the round's key. */
  private val addJuror: Rule = acting { (phase, facts) =>
    phase match {
      case HeldOpen | HeldStopped | LeftFrozen                                              => Refused(Frozen)
      case Matching | NoFiles | Unfinished | Ready | Distributing | CreationFailed | CreationCancelled | CreationIncomplete =>
        Refused(SettingUp)
      case Open | Stopped =>
        if (facts.contestRetired) Refused("job.error.rebalance.retired")
        else if (facts.legacy) Refused("job.error.rebalance.legacy")
        else if (facts.busy) Refused("job.error.rebalance.busy")
        else Offered
    }
  }

  /** RoundRebalanceHandler.reassignRefusal; the statistics' button by RoundReassign.reassignableJurors. */
  private val reassign: Rule = acting { (phase, facts) =>
    val NotRunning = Refused("job.error.rebalance.reassign.not.running")
    phase match {
      case HeldOpen | HeldStopped | LeftFrozen => Refused(Frozen)
      case Matching | NoFiles | Unfinished | Ready | Distributing | CreationFailed | CreationCancelled | CreationIncomplete |
          Stopped =>
        NotRunning
      case Open =>
        if (facts.legacy) Refused("job.error.rebalance.reassign.legacy")
        else if (!facts.reassignable) Hidden
        else Offered
    }
  }

  /** RoundQuorum.offered (not in review, addOffered, editable); RoundQuorumController.mayPreview. */
  private val quorum: Rule = (phase, viewer, facts) =>
    if (!seesVotes(viewer)) Hidden
    else
      phase match {
        case Matching | NoFiles | Unfinished | Ready | Distributing | CreationFailed | CreationCancelled | CreationIncomplete =>
          Hidden
        case HeldOpen | HeldStopped | LeftFrozen => Refused(Frozen)
        case Open | Stopped =>
          if (facts.contestRetired) Refused("job.error.rebalance.retired")
          else if (facts.legacy) Refused("job.error.rebalance.legacy")
          else if (facts.busy) Refused("job.error.rebalance.busy")
          else facts.halfApplied.fold[Availability](Offered)(Refused(_))
      }

  /** RoundSourcePreviewController.sourceEditState (distributed, the contest not retired, a real admin who sees the
    * other jurors' votes, nothing half applied); a job on the round's key refuses the preview and the apply.
    */
  private val sourceChange: Rule = (phase, viewer, facts) =>
    if (!seesVotes(viewer) || !facts.realAdmin || facts.contestRetired) Hidden
    else {
      val Busy = Refused("round.source.preview.busy")
      phase match {
        case Matching | NoFiles | Unfinished | Ready | Distributing | CreationFailed | CreationCancelled | CreationIncomplete =>
          Hidden
        case HeldOpen | HeldStopped => facts.halfApplied.fold[Availability](Busy)(Refused(_))
        case Open | Stopped | LeftFrozen =>
          facts.halfApplied.fold[Availability](if (facts.busy) Busy else Offered)(Refused(_))
      }
    }

  /** Secured.administersRound; RoundRebalanceService.setJurorActive refuses while a job has the round's key. */
  private val pauseJuror: Rule = acting { (phase, facts) =>
    val Busy = Refused("round.juror.busy")
    phase match {
      case Matching | NoFiles | Unfinished | Ready | Distributing | CreationFailed | CreationCancelled | CreationIncomplete =>
        Hidden
      case HeldOpen | HeldStopped       => Busy
      case Open | Stopped | LeftFrozen => if (facts.busy) Busy else Offered
    }
  }

  /** RoundStartBlock.of and refusedKey for a round not given out; RoundService.startOrStop, which saves a start
    * or a stop of a held round for its job's end, and refuses in a retired contest.
    */
  private val startStop: Rule = acting { (phase, facts) =>
    def creation(key: String) =
      Refused(if (facts.hasJurors) key else if (facts.reviewFirst) key + ".no.jurors" else key + ".no.jurors.new")
    phase match {
      case Matching           => Refused("round.start.refused.selecting")
      case Distributing       => Refused("round.still.distributing")
      case NoFiles | Ready    => Refused("round.start.refused.not.distributed")
      case Unfinished =>
        Refused(if (facts.reapplyCancelled) "round.start.refused.reapply.cancelled" else "round.start.refused.reapply.failed")
      case CreationFailed     => Refused("round.start.refused.failed")
      case CreationCancelled  => creation("round.start.refused.cancelled")
      case CreationIncomplete => creation("round.start.refused.incomplete")
      case Open | Stopped | HeldOpen | HeldStopped | LeftFrozen =>
        if (facts.contestRetired) Refused("round.start.refused.retired") else Offered
    }
  }

  /** RoundNextStep: its four states of a round held in review. */
  private val distribute: Rule = acting { (phase, _) =>
    phase match {
      case Ready      => Offered
      case Matching   => Refused("round.next.matching")
      case NoFiles    => Refused("round.next.no.files")
      case Unfinished => Refused("round.review.reapply.unfinished")
      case Distributing | CreationFailed | CreationCancelled | CreationIncomplete | Open | Stopped | HeldOpen | HeldStopped |
          LeftFrozen =>
        Hidden
    }
  }

  /** RoundService.reapplyable: in review, no vote, no job; the round form's button is then "Re-apply filters". */
  private def reapplies(phase: Phase, facts: RoundFacts): Boolean = phase match {
    case NoFiles | Unfinished | Ready => !facts.hasVotes && !facts.busy
    case Matching | Distributing | CreationFailed | CreationCancelled | CreationIncomplete | Open | Stopped | HeldOpen |
        HeldStopped | LeftFrozen =>
      false
  }
  private val reapply: Rule  = acting((phase, facts) => if (reapplies(phase, facts)) Offered else Hidden)
  private val saveForm: Rule = acting((phase, facts) => if (reapplies(phase, facts)) Hidden else Offered)

  /** RoundStartBlock.mayFindFilesAgain: a creation cancelled or unfinished, held for review, with no jurors. */
  private val findAgain: Rule = acting { (phase, facts) =>
    phase match {
      case CreationCancelled | CreationIncomplete => if (facts.reviewFirst && !facts.hasJurors) Offered else Hidden
      case Matching | NoFiles | Unfinished | Ready | Distributing | CreationFailed | Open | Stopped | HeldOpen | HeldStopped |
          LeftFrozen =>
        Hidden
    }
  }

  /** RoundConflicts.gate, under the round's lock, in its order: being created (`distributing`) or a job on its key;
    * a change half applied; frozen; open. RoundConflictsController.refusal has the words.
    */
  private val conflicts: Rule = acting { (phase, facts) =>
    val JobActive = Refused("coi.remove.distributing")
    def halfAppliedOr(otherwise: Availability) =
      if (facts.busy) JobActive else facts.halfApplied.fold(otherwise)(Refused(_))
    phase match {
      case Matching | NoFiles | Unfinished | Ready | Distributing | CreationFailed | CreationCancelled | CreationIncomplete =>
        Refused("coi.action.setup")
      case HeldOpen | HeldStopped => JobActive
      case LeftFrozen             => halfAppliedOr(Refused("coi.disqualify.frozen"))
      case Open                   => halfAppliedOr(Refused("coi.action.open"))
      case Stopped                => halfAppliedOr(Offered)
    }
  }

  /** The round form shows the local image cache of a round not in review (RoundEditState.settingUp). */
  private val imageCache: Rule = acting { (phase, _) =>
    phase match {
      case Matching | NoFiles | Unfinished | Ready => Hidden
      case Distributing | CreationFailed | CreationCancelled | CreationIncomplete | Open | Stopped | HeldOpen | HeldStopped |
          LeftFrozen =>
        Offered
    }
  }

  /** Root's: RoundFreezes.leftFrozen. */
  private val releaseFreeze: Rule = (phase, viewer, _) =>
    if (viewer != Viewer.Root) Hidden
    else
      phase match {
        case LeftFrozen => Offered
        case Matching | NoFiles | Unfinished | Ready | Distributing | CreationFailed | CreationCancelled | CreationIncomplete |
            Open | Stopped | HeldOpen | HeldStopped =>
          Hidden
      }

  /** Root's: RoundJobGate.abandonOffered, a change of a round given out that failed after saving. */
  private val abandon: Rule = (phase, viewer, facts) =>
    if (viewer != Viewer.Root || !facts.abandonable) Hidden
    else
      phase match {
        case Open | Stopped | HeldOpen | HeldStopped | LeftFrozen => Offered
        case Matching | NoFiles | Unfinished | Ready | Distributing | CreationFailed | CreationCancelled | CreationIncomplete =>
          Hidden
      }

  private val rules: Seq[(String, Rule)] = Seq(
    "round-form-save"             -> saveForm,
    "round-form-reapply"          -> reapply,
    "round-find-again"            -> findAgain,
    "round-jurors-form"           -> distribute,
    "round-start-stop"            -> startStop,
    "round-juror-pause"           -> pauseJuror,
    "round-juror-add-form"        -> addJuror,
    "round-juror-reassign-form"   -> reassign,
    "round-quorum-form"           -> quorum,
    "round-source-preview-submit" -> sourceChange,
    "round-source-apply-submit"   -> sourceChange,
    "coi-disqualify"              -> conflicts,
    "coi-requalify"               -> conflicts,
    "round-cache-start"           -> imageCache,
    "round-release-freeze"        -> releaseFreeze,
    "round-job-abandon"           -> abandon
  )

  /** Every action of a round, by its button's id in the models. (A new round's "Save and find matching files" is
    * no round's action: [[withoutRound]].)
    */
  val all: Seq[String] = rules.map(_._1)

  /** A model's buttons that are another action's on another page: its Stop on Disqualified files, "Preview again"
    * on a preview, design D's Save of the texts and the rating on "Jurors and voting". Every action is its own.
    */
  val buttons: Map[String, String] =
    all.map(a => a -> a).toMap ++ Map("coi-round-stop" -> "round-start-stop",
      "round-source-preview-again" -> "round-source-preview-submit", "round-voting-save" -> "round-form-save")

  /** Buttons of the models that act on no round yet. */
  val withoutRound: Set[String] = Set("round-form-save-find")

  /** The facts under which an action shows at all, where the favourable defaults hide it. */
  val showing: Map[String, RoundFacts] = Map(
    "round-find-again"  -> RoundFacts(hasJurors = false),
    "round-job-abandon" -> RoundFacts(abandonable = true)
  ).withDefaultValue(RoundFacts())

  def of(phase: Phase, viewer: Viewer, facts: RoundFacts = RoundFacts()): Map[String, Availability] =
    rules.map { case (action, rule) => action -> rule(phase, viewer, facts) }.toMap
}
