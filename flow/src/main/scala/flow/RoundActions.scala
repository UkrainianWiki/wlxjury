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
  * @param busy             a job is on the round's key, in a phase that does not say so itself
  * @param halfApplied      a change of its files or of its jurors per file failed after saving: that refusal's key
  * @param realAdmin        the viewer administers by a real row, or a series grant that reaches the contest
  * @param hasJurors        the round has jurors
  * @param reviewFirst      its creation was to hold it in review
  * @param reapplyCancelled unfinished by a cancelled re-apply, not a failed one
  * @param hasVotes         it has a vote row, of a cast vote or a task of rate 0 a distribution added (`RoundImageJdbc.hasVotes`):
  *                         what the jury's changes and the re-apply read
  * @param reassignable     a juror has unrated files and enough others can take them
  * @param abandonable      its failed change is one root may abandon
  * @param ownVotesOnly     the viewer judges the round while it is open to its jurors: sees only their own votes in it
  * @param failedListCreation a round of a file list whose creation's fill failed: its list can be applied again
  * @param inReview         while a job matches its files or gives them out: the round is held in review (set up in
  *                         steps), not a creation that opens by itself
  * @param votesCast        a vote was cast in it: a rate other than 0, or a criterion's mark, in `vote` or `vote_aside`;
  *                         the rows of rate 0 a distribution adds are tasks, no votes (`hasVotes` counts them): the
  *                         rating's rule reads this
  * @param takenByLaterRound a later round of the contest takes its files
  * @param coiLeftOut       its "Leave out conflicts of interest" is on (`round.exclude_coi`): unticking it is refused by no
  *                         job and to no admin who judges it, only ticking is (the conflicts' own Save)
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
    abandonable: Boolean = false,
    ownVotesOnly: Boolean = false,
    failedListCreation: Boolean = false,
    inReview: Boolean = true,
    votesCast: Boolean = false,
    takenByLaterRound: Boolean = false,
    coiLeftOut: Boolean = false
)

/** For every action of a round: offered, refused with its reason, or hidden, from the round's phase, the viewer and
  * a few facts (docs/plans/2026-12-04-round-pages-d.md §5). Each action follows the function of the application
  * that decides it today, check by check and in its order, as its page shows it: where a page and its POST check in
  * different orders, the page's. `RoundActionsSpec` has each rule's examples; the application's specs that hold
  * the two together are the plan's part B. Every `match` on the phase names all of them: a phase added later does
  * not compile until each action says what it is there.
  *
  * Hidden or refused: an action is `Refused` where its own page, or the page that would link it, says why it can't
  * be done now; `Hidden` where no page has anything to say (not this viewer's; a round not given out has no jurors
  * to change).
  */
object RoundActions {

  import Availability._
  import Phase._

  private type Rule = (Phase, Viewer, RoundFacts) => Availability

  /** Those who administer the round. Of them, one who judges it while it is open (`RoundFacts.ownVotesOnly`,
    * GalleryService.othersVotesVisible) changes neither its jurors per file nor its files.
    */
  private def acts(v: Viewer): Boolean = v == Viewer.Admin || v == Viewer.Root

  private def acting(rule: (Phase, RoundFacts) => Availability): Rule =
    (phase, viewer, facts) => if (acts(viewer)) rule(phase, facts) else Hidden

  private val Frozen    = "job.error.rebalance.frozen"
  private val SettingUp = "job.error.rebalance.setting.up"
  private val OwnVotes  = "round.own.votes.changes"

  /** What a page of the application checks first for a change of the round's jurors or files: a job on the round's
    * key (`busyKey`: each action's own words), then a change half applied (RoundJobGate.refusal), then the rest.
    */
  private def unlessBusy(busyKey: String, facts: RoundFacts)(otherwise: => Availability): Availability =
    if (facts.busy) Refused(busyKey) else facts.halfApplied.fold(otherwise)(Refused(_))

  /** RoundRebalanceService.preview and add, in their order: a job on the round's key; a change half applied; a
    * round held in review, which takes the juror's row without a job (not offered there: its jurors form chooses
    * them); then RoundRebalanceHandler.roundRefusal (frozen by another job, being set up, retired, no jurors' rows).
    */
  private val addJuror: Rule = acting { (phase, facts) =>
    val Busy = "job.error.rebalance.busy"
    phase match {
      case Matching | Distributing | HeldOpen | HeldStopped        => Refused(Busy)
      case NoFiles | Unfinished | Ready                            => Hidden
      case CreationFailed | CreationCancelled | CreationIncomplete => unlessBusy(Busy, facts)(Refused(SettingUp))
      case FrozenForOther | LeftFrozen                             => unlessBusy(Busy, facts)(Refused(Frozen))
      case Open | Stopped =>
        unlessBusy(Busy, facts) {
          if (facts.contestRetired) Refused("job.error.rebalance.retired")
          else if (facts.legacy) Refused("job.error.rebalance.legacy")
          else Offered
        }
    }
  }

  /** RoundRebalanceService.reassignPreview, in its order: a job on the round's key; a change half applied; then
    * RoundRebalanceHandler.reassignRefusal (frozen, not running, no jurors' rows). The statistics' button by
    * RoundReassign.reassignableJurors.
    */
  private val reassign: Rule = acting { (phase, facts) =>
    val Busy = "job.error.rebalance.busy"
    phase match {
      case Matching | Distributing | HeldOpen | HeldStopped => Refused(Busy)
      case FrozenForOther | LeftFrozen                      => unlessBusy(Busy, facts)(Refused(Frozen))
      case NoFiles | Unfinished | Ready | CreationFailed | CreationCancelled | CreationIncomplete | Stopped =>
        unlessBusy(Busy, facts)(Refused("job.error.rebalance.reassign.not.running"))
      case Open =>
        unlessBusy(Busy, facts) {
          if (facts.legacy) Refused("job.error.rebalance.reassign.legacy")
          else if (!facts.reassignable) Hidden
          else Offered
        }
    }
  }

  /** RoundQuorum.preview, in its order: a job on the round's key, in the change's own words; a change half
    * applied; then RoundRebalanceHandler.roundRefusal. RoundQuorum.offered: not for a round being set up or
    * created. One who judges the open round (RoundQuorumController.mayPreview) is told why there is no
    * "Change…" where it would be offered (round/statActions), and has nothing elsewhere.
    */
  private val quorum: Rule = acting { (phase, facts) =>
    val Busy = "round.quorum.refused.busy"
    val seeing = phase match {
      case Matching | NoFiles | Unfinished | Ready | Distributing | CreationFailed | CreationCancelled | CreationIncomplete =>
        Hidden
      case HeldOpen | HeldStopped      => Refused(Busy)
      case FrozenForOther | LeftFrozen => unlessBusy(Busy, facts)(Refused(Frozen))
      case Open | Stopped =>
        unlessBusy(Busy, facts) {
          if (facts.contestRetired) Refused("job.error.rebalance.retired")
          else if (facts.legacy) Refused("job.error.rebalance.legacy")
          else Offered
        }
    }
    if (!facts.ownVotesOnly) seeing else if (seeing == Offered) Refused(OwnVotes) else Hidden
  }

  /** RoundSourcePreviewController.sourceEditState, what the round form and the review page show beside the
    * source: nothing unless the round is distributed, its contest not retired and the viewer a real admin; to one
    * who judges the open round, why there is no link; a change half applied in the link's place. Then a job on the
    * round's key refuses, in the words of the step asked for (`busyKey`); `whileOtherReads`: what a round frozen for
    * another round's job answers.
    */
  private def sourceChange(busyKey: String, whileOtherReads: Availability): Rule = (phase, viewer, facts) =>
    if (!acts(viewer) || !facts.realAdmin || facts.contestRetired) Hidden
    else {
      val Busy = Refused(busyKey)
      def unless(otherwise: Availability) =
        facts.halfApplied.fold[Availability](if (facts.busy) Busy else otherwise)(Refused(_))
      def seeing(a: => Availability) = if (facts.ownVotesOnly) Refused(OwnVotes) else a
      phase match {
        case Matching | NoFiles | Unfinished | Ready | Distributing | CreationFailed | CreationCancelled | CreationIncomplete =>
          Hidden
        case HeldOpen | HeldStopped      => seeing(facts.halfApplied.fold[Availability](Busy)(Refused(_)))
        case FrozenForOther              => seeing(unless(whileOtherReads))
        case Open | Stopped | LeftFrozen => seeing(unless(Offered))
      }
    }

  /** The preview (RoundSourcePreviewController.preview) asks only about the round's own key. */
  private val sourcePreview: Rule = sourceChange("round.source.preview.busy", Offered)

  /** The apply (RoundMembershipHandler.refusal) also refuses while a job of a round linked to it runs: a next round
    * being created from it is what freezes it for another.
    */
  private val sourceApply: Rule =
    sourceChange("round.membership.refused.busy", Refused("round.membership.refused.linked.running"))

  /** Secured.administersRound; RoundRebalanceService.setJurorActive refuses while a job has the round's key. */
  private val pauseJuror: Rule = acting { (phase, facts) =>
    val Busy = Refused("round.juror.busy")
    phase match {
      case Matching | NoFiles | Unfinished | Ready | Distributing | CreationFailed | CreationCancelled | CreationIncomplete =>
        Hidden
      case HeldOpen | HeldStopped                         => Busy
      case Open | Stopped | FrozenForOther | LeftFrozen => if (facts.busy) Busy else Offered
    }
  }

  /** RoundStartBlock.of and refusedKey for a round not given out; RoundService.startOrStop, which saves a start
    * or a stop of a held round for its job's end, and refuses a start in a retired contest (Round.setActiveOutcome:
    * a stop is always done). The button is a Stop for a round open, or held to open again when its job ends; a Start
    * for any other: stopped, held to stay stopped, or frozen (inactive while frozen, Round.freeze).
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
      case Open | HeldOpen => Offered
      case Stopped | HeldStopped | FrozenForOther | LeftFrozen =>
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
          FrozenForOther | LeftFrozen =>
        Hidden
    }
  }

  /** RoundService.reapplyable: in review, or a list round whose creation's fill failed (failedListCreation); no
    * vote, no job. The round form's button is then "Re-apply filters".
    */
  private def reapplies(phase: Phase, facts: RoundFacts): Boolean = phase match {
    case NoFiles | Unfinished | Ready => !facts.hasVotes && !facts.busy
    case CreationFailed               => facts.failedListCreation && !facts.hasVotes && !facts.busy
    case Matching | Distributing | CreationCancelled | CreationIncomplete | Open | Stopped | HeldOpen | HeldStopped |
        FrozenForOther | LeftFrozen =>
      false
  }
  private val reapply: Rule  = acting((phase, facts) => if (reapplies(phase, facts)) Offered else Hidden)
  private val saveForm: Rule = acting((phase, facts) => if (reapplies(phase, facts)) Hidden else Offered)

  /** RoundStartBlock.mayFindFilesAgain: a creation cancelled or unfinished, held for review, with no jurors. */
  private val findAgain: Rule = acting { (phase, facts) =>
    phase match {
      case CreationCancelled | CreationIncomplete => if (facts.reviewFirst && !facts.hasJurors) Offered else Hidden
      case Matching | NoFiles | Unfinished | Ready | Distributing | CreationFailed | Open | Stopped | HeldOpen | HeldStopped |
          FrozenForOther | LeftFrozen =>
        Hidden
    }
  }

  /** RoundConflictsHandler.refusal, read by RoundConflictsService.queueIn under the round's lock, in its order: being
    * set up (`distributing`) or a job on its key; a change half applied; frozen; one who judges the open round
    * (`ownVotesOnly`: as a source change, `round.own.votes.changes`). Offered in an open round as in a stopped one: the
    * job pauses an open round for its jurors and reopens it (docs/plans/2026-12-06-disqualify-open-round.md, part 3).
    * RoundConflictsService.TabKeys has the words.
    */
  private val conflicts: Rule = acting { (phase, facts) =>
    // a job on the round's key, or one that holds it (a distribution, a change of its files, jurors or jurors per
    // file): the tab's own words, not the round form's "Leave out conflicts of interest once it has finished"
    val JobActive = Refused("coi.action.busy")
    def halfAppliedOr(otherwise: Availability) =
      if (facts.busy) JobActive else facts.halfApplied.fold(otherwise)(Refused(_))
    phase match {
      case Matching | NoFiles | Unfinished | Ready | Distributing | CreationFailed | CreationCancelled | CreationIncomplete =>
        Refused("coi.action.setup")
      case HeldOpen | HeldStopped => JobActive
      case FrozenForOther | LeftFrozen => halfAppliedOr(Refused("coi.disqualify.frozen"))
      case Open                   => halfAppliedOr(if (facts.ownVotesOnly) Refused(OwnVotes) else Offered)
      case Stopped                => halfAppliedOr(Offered)
    }
  }

  /** The conflicts' own Save on File rules of a round given out (question B2 of
    * docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): RoundEditState.excludeCoi's locks, then the save's refusals
    * of the tick (RoundController.leaveOutConflictsIn, RoundConflictsService.leaveOutIn: the flag not set), in the save's
    * order. A change of the round half applied refuses any change of the box (the save's RoundJobGate.CoiKey); a job on the
    * round's key, and one who judges the open round (`ownVotesOnly`, while it runs: RoundEditState.coiJudged), only its
    * tick, so that a box ticked already stays theirs to untick (`coiLeftOut`). A round frozen for another round's job, or
    * left frozen, takes the tick as the flag (its disqualify said refused after the save). Hidden while the round is set up
    * or created: its one form's button saves the box with the rest.
    */
  private val coiSave: Rule = acting { (phase, facts) =>
    val Busy = Refused("coi.remove.distributing")
    def ticking(otherwise: => Availability): Availability =
      facts.halfApplied.fold(if (facts.coiLeftOut) Offered else otherwise)(_ => Refused("round.half.applied.coi.locked"))
    phase match {
      case Matching | NoFiles | Unfinished | Ready | Distributing | CreationFailed | CreationCancelled | CreationIncomplete =>
        Hidden
      case HeldOpen | HeldStopped        => ticking(Busy)
      case Stopped | FrozenForOther | LeftFrozen => ticking(if (facts.busy) Busy else Offered)
      case Open => ticking(if (facts.busy) Busy else if (facts.ownVotesOnly) Refused(OwnVotes) else Offered)
    }
  }

  /** "Give out the files" on File rules of a round given out (question B1 of the frame-and-file-rules plan): the round
    * form's "Distribute new files", "Add extra files" and "Also give out the waiting files", refused as
    * RoundService.distributeNewFiles refuses them first (a change of its files half applied, RoundJobGate's key; a job on
    * the round's key, `round.distribute.running`), and as the form locked them (no jurors, `round.new.files.locked`).
    * What else the distribution reads (a failed fill waiting, the rounds it leaves out busy, the jurors unable to take the
    * files) it says after the press. Not refused to one who judges the open round (the maintainer, 2026-12-08: a contest's
    * only admin gives out its files). Hidden while the round is set up or created: its one form has the extra files.
    */
  private val newFiles: Rule = acting { (phase, facts) =>
    val Busy = Refused("round.distribute.running")
    def unlessHalf(otherwise: => Availability): Availability = facts.halfApplied.fold(otherwise)(Refused(_))
    phase match {
      case Matching | NoFiles | Unfinished | Ready | Distributing | CreationFailed | CreationCancelled | CreationIncomplete =>
        Hidden
      case HeldOpen | HeldStopped => unlessHalf(Busy)
      case Open | Stopped | FrozenForOther | LeftFrozen =>
        unlessHalf(if (facts.busy) Busy else if (!facts.hasJurors) Refused("round.new.files.locked") else Offered)
    }
  }

  /** The round form shows the local image cache unless it is the form of a round being set up
    * (RoundEditState.settingUp): held in review, also while a job matches its files or gives them out, or one whose
    * filters can be re-applied.
    */
  private val imageCache: Rule = acting { (phase, facts) =>
    phase match {
      case NoFiles | Unfinished | Ready => Hidden
      case Matching | Distributing      => if (facts.inReview) Hidden else Offered
      case CreationFailed               => if (reapplies(phase, facts)) Hidden else Offered
      case CreationCancelled | CreationIncomplete | Open | Stopped | HeldOpen | HeldStopped | FrozenForOther | LeftFrozen =>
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
            Open | Stopped | HeldOpen | HeldStopped | FrozenForOther =>
          Hidden
      }

  /** Root's: the repair of the round's file list from its votes (RoundImageCheckController.checkRound: root only, no
    * phase check; a repair already queued is not queued again, said after the press). On Matching files' first tab
    * (design D, step 4, task 7).
    */
  private val filesRepair: Rule = (_, viewer, _) => if (viewer == Viewer.Root) Offered else Hidden

  /** Root's: RoundJobGate.abandonOffered, a change of a round given out that failed after saving. */
  private val abandon: Rule = (phase, viewer, facts) =>
    if (viewer != Viewer.Root || !facts.abandonable) Hidden
    else
      phase match {
        case Open | Stopped | HeldOpen | HeldStopped | FrozenForOther | LeftFrozen => Offered
        case Matching | NoFiles | Unfinished | Ready | Distributing | CreationFailed | CreationCancelled | CreationIncomplete =>
          Hidden
      }

  /** The save of the texts for jurors (directions, coordinator note, deadline): the application saves them in any
    * state of a round given out, also while jurors vote, whatever the facts. A round held in review saves them with
    * its Distribute form, so there is no button of their own.
    */
  private val saveTexts: Rule = acting { (phase, _) =>
    phase match {
      case Open | Stopped | HeldOpen | HeldStopped | FrozenForOther | LeftFrozen => Offered
      case Matching | NoFiles | Unfinished | Ready | Distributing | CreationFailed | CreationCancelled | CreationIncomplete =>
        Hidden
    }
  }

  /** The vote type and the highest rate (RoundService.ratingChangeRefusal; the maintainer's decisions of 2026-12-01,
    * 2026-12-03 and 2026-12-04, docs/plans/2026-12-01-rating-lock-new-rounds.md): they change until the first cast
    * vote (`votesCast`: the rows of rate 0 a distribution adds are no votes), also while the round is open; on the
    * jurors form while it is held in review (saved with Distribute), on "Jurors and voting" once it is given out. In
    * this order: one who judges the open round is told why not, whatever else holds (whether the others voted is not
    * theirs to see: the plan's "Own votes"); the lasting reasons, a vote cast and a later round taking its files; then
    * a job that has the round (on its key, holding it or giving its files out), a change half applied, a round frozen.
    * Hidden before its files are found: while they are matched, and for a creation that failed, was cancelled or did
    * not finish (the pages say the round's state there).
    */
  private val ratingSave: Rule = acting { (phase, facts) =>
    val Job = Refused("round.rates.locked.job")
    def lasting(otherwise: => Availability): Availability =
      if (facts.ownVotesOnly) Refused("round.rates.locked.own.votes")
      else if (facts.votesCast) Refused("round.rates.locked.voted")
      else if (facts.takenByLaterRound) Refused("round.rates.locked.taken")
      else otherwise
    def unlessChanging(otherwise: => Availability): Availability =
      if (facts.busy) Job else if (facts.halfApplied.isDefined) Refused("round.rates.locked.half.applied") else otherwise
    phase match {
      case Matching | CreationFailed | CreationCancelled | CreationIncomplete => Hidden
      case NoFiles | Unfinished | Ready                                       => lasting(if (facts.busy) Job else Offered)
      case Distributing | HeldOpen | HeldStopped                              => lasting(Job)
      case Open | Stopped                                                     => lasting(unlessChanging(Offered))
      case FrozenForOther | LeftFrozen => lasting(unlessChanging(Refused("round.rates.locked.frozen")))
    }
  }

  private val rules: Seq[(String, Rule)] = Seq(
    "round-form-save"             -> saveForm,
    "round-texts-save"            -> saveTexts,
    "round-rating-save"           -> ratingSave,
    "round-form-reapply"          -> reapply,
    "round-coi-save"              -> coiSave,
    "round-new-files"             -> newFiles,
    "round-find-again"            -> findAgain,
    "round-jurors-form"           -> distribute,
    "round-start-stop"            -> startStop,
    "round-juror-pause"           -> pauseJuror,
    "round-juror-add-form"        -> addJuror,
    "round-juror-reassign-form"   -> reassign,
    "round-quorum-form"           -> quorum,
    "round-source-preview-submit" -> sourcePreview,
    "round-source-apply-submit"   -> sourceApply,
    "coi-disqualify"              -> conflicts,
    "coi-requalify"               -> conflicts,
    "round-cache-start"           -> imageCache,
    "round-release-freeze"        -> releaseFreeze,
    "round-job-abandon"           -> abandon,
    "round-files-repair"          -> filesRepair
  )

  /** Every action of a round, by its button's id in the models. (A new round's "Save and find matching files" is
    * no round's action: [[withoutRound]].)
    */
  val all: Seq[String] = rules.map(_._1)

  /** A model's buttons that are another action's: "Preview again" on a preview; on the Disqualified tab, "Requalify the
    * files whose conflict has ended" (Requalify of another selection). Every action is its own. (Disqualified files'
    * own Stop, `coi-round-stop`, went with the page: design D, step 4, part 2.)
    */
  val buttons: Map[String, String] =
    all.map(a => a -> a).toMap ++ Map("round-source-preview-again" -> "round-source-preview-submit",
      // the Disqualified tab's "Requalify the N files whose conflict has ended": Requalify with another selection
      "coi-requalify-ended" -> "coi-requalify")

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
