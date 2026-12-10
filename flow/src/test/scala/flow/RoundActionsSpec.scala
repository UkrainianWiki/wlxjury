package flow

import org.specs2.mutable.Specification
import Availability._
import Phase._

/** Each example cites the function of the application that decides the action today (its oracle,
  * docs/plans/2026-12-04-round-actions-core.md): the examples are its checks in its order.
  */
class RoundActionsSpec extends Specification {

  private def of(action: String, phase: Phase, viewer: Viewer = Viewer.Admin, facts: RoundFacts = RoundFacts()) =
    RoundActions.of(phase, viewer, facts)(action)

  private def in(action: String, phases: Iterable[Phase], viewer: Viewer = Viewer.Admin, facts: RoundFacts = RoundFacts()) =
    phases.toSeq.map(of(action, _, viewer, facts)).distinct

  private val acting   = Seq(Viewer.Admin, Viewer.Root)

  /** One who judges the round while it is open: sees only their own votes in it. */
  private val judging = RoundFacts(ownVotesOnly = true)

  /** Frozen with no job on its own key: left so, or by a job of another round. */
  private val frozen = Seq(LeftFrozen, FrozenForOther)

  /** A job has the round's key: held by it, or its files being matched or given out. */
  private val onKey = Seq(HeldOpen, HeldStopped, Matching, Distributing)
  private val watching = Seq(Viewer.Organizer, Viewer.Juror)

  "every answer" should {
    "be for every action, whatever the phase and the viewer" in {
      (for (p <- Phase.all; v <- Viewer.all) yield RoundActions.of(p, v).keySet).distinct must_== Seq(RoundActions.all.toSet)
    }
    "hide every action from an organizer and a juror" in {
      (for (p <- Phase.all; v <- watching; a <- RoundActions.all) yield of(a, p, v)).distinct must_== Seq(Hidden)
    }
    "know a model's other buttons of an action" in {
      RoundActions.buttons.contains("round-voting-save") must beFalse
      // Disqualified files' own Stop went with the page (design D, step 4, part 2)
      RoundActions.buttons.contains("coi-round-stop") must beFalse
      RoundActions.buttons("round-source-preview-again") must_== "round-source-preview-submit"
      RoundActions.all.forall(a => RoundActions.buttons(a) == a) must beTrue
    }
  }

  "saving the round's texts (the directions, the coordinator note and the deadline: saved in any state of a round given out)" should {
    val texts   = "round-texts-save"
    val saving  = Phase.givenOut ++ Phase.held
    val others  = Phase.all.filterNot(saving)
    val changed = RoundFacts(busy = true, ownVotesOnly = true, contestRetired = true)
    "be offered to those who administer the round in the six phases of a round given out" in {
      saving.size must_== 6
      (for (v <- acting; f <- Seq(RoundFacts(), changed)) yield in(texts, saving, v, f)).flatten.distinct must_== Seq(Offered)
    }
    "be hidden in every other phase: a round held in review saves them with its Distribute form" in {
      others.size must_== 8
      (for (v <- acting; f <- Seq(RoundFacts(), changed)) yield in(texts, others, v, f)).flatten.distinct must_== Seq(Hidden)
    }
    "be hidden from an organizer and a juror in every phase" in {
      (for (v <- watching; f <- Seq(RoundFacts(), changed)) yield in(texts, Phase.all, v, f)).flatten.distinct must_== Seq(Hidden)
    }
  }

  "adding a juror (RoundRebalanceService.preview and add: a job, a change half applied, then RoundRebalanceHandler.roundRefusal)" should {
    val add = "round-juror-add-form"
    "be offered for a round given out, open or stopped, to those who administer it, also to one who judges it" in {
      (for (v <- acting; f <- Seq(RoundFacts(), judging)) yield in(add, Phase.givenOut, v, f)).flatten.distinct must_== Seq(Offered)
    }
    "be refused while a job has the round's key: held by it, its files being matched or given out" in {
      in(add, onKey) must_== Seq(Refused("job.error.rebalance.busy"))
      of(add, Open, facts = RoundFacts(busy = true)) must_== Refused("job.error.rebalance.busy")
    }
    "be refused while the round is frozen with no job on its key" in {
      in(add, frozen) must_== Seq(Refused("job.error.rebalance.frozen"))
    }
    "be hidden for a round held in review: its jurors form chooses its jurors" in {
      in(add, Seq(NoFiles, Unfinished, Ready)) must_== Seq(Hidden)
    }
    "be refused for a round whose creation failed, was cancelled or did not finish" in {
      in(add, Seq(CreationFailed, CreationCancelled, CreationIncomplete)) must_== Seq(Refused("job.error.rebalance.setting.up"))
    }
    "be refused, in this order: a job on its key, a change half applied, frozen, a retired contest, no jurors' rows" in {
      val all = RoundFacts(busy = true, halfApplied = Some("round.half.applied.x"), contestRetired = true, legacy = true)
      of(add, Open, facts = all) must_== Refused("job.error.rebalance.busy")
      of(add, Open, facts = all.copy(busy = false)) must_== Refused("round.half.applied.x")
      of(add, LeftFrozen, facts = all.copy(busy = false)) must_== Refused("round.half.applied.x")
      of(add, LeftFrozen, facts = all.copy(busy = false, halfApplied = None)) must_== Refused("job.error.rebalance.frozen")
      of(add, Open, facts = all.copy(busy = false, halfApplied = None)) must_== Refused("job.error.rebalance.retired")
      of(add, Open, facts = RoundFacts(legacy = true)) must_== Refused("job.error.rebalance.legacy")
    }
  }

  "reassigning a juror's files (RoundRebalanceService.reassignPreview; RoundRebalanceHandler.reassignRefusal)" should {
    val reassign = "round-juror-reassign-form"
    "be offered for an open round only" in {
      (for (v <- acting) yield of(reassign, Open, v)).distinct must_== Seq(Offered)
      in(reassign, Seq(Stopped, NoFiles, Unfinished, Ready, CreationFailed, CreationCancelled, CreationIncomplete)) must_==
        Seq(Refused("job.error.rebalance.reassign.not.running"))
    }
    "be refused while a job has the round's key, and while it is frozen with none on it" in {
      in(reassign, onKey) must_== Seq(Refused("job.error.rebalance.busy"))
      in(reassign, frozen) must_== Seq(Refused("job.error.rebalance.frozen"))
    }
    "be refused, in this order: a job on its key, a change half applied, then its own" in {
      val both = RoundFacts(busy = true, halfApplied = Some("round.half.applied.x"), legacy = true)
      of(reassign, Open, facts = both) must_== Refused("job.error.rebalance.busy")
      of(reassign, Open, facts = both.copy(busy = false)) must_== Refused("round.half.applied.x")
      of(reassign, Stopped, facts = both.copy(busy = false)) must_== Refused("round.half.applied.x")
      of(reassign, Open, facts = RoundFacts(legacy = true)) must_== Refused("job.error.rebalance.reassign.legacy")
    }
    "be hidden with nothing to reassign" in {
      of(reassign, Open, facts = RoundFacts(reassignable = false)) must_== Hidden
    }
  }

  "changing the jurors per file (RoundQuorum.preview, offered; RoundQuorumController.mayPreview)" should {
    val quorum = "round-quorum-form"
    "be offered for a round given out to those who administer it" in {
      (for (v <- acting) yield in(quorum, Phase.givenOut, v)).flatten.distinct must_== Seq(Offered)
    }
    "tell one who judges the open round why not, where it would be offered, and be hidden from them elsewhere" in {
      (for (v <- acting) yield in(quorum, Phase.givenOut, v, judging)).flatten.distinct must_== Seq(Refused("round.own.votes.changes"))
      (for (v <- acting) yield in(quorum, Phase.all.filterNot(Phase.givenOut), v, judging)).flatten.distinct must_== Seq(Hidden)
      of(quorum, Open, facts = judging.copy(busy = true)) must_== Hidden
    }
    "be hidden while the round is set up or created" in {
      in(quorum, Phase.setup ++ Phase.creating) must_== Seq(Hidden)
    }
    "be refused with its own words while a job has the round's key, and while it is frozen with none on it" in {
      in(quorum, Seq(HeldOpen, HeldStopped)) must_== Seq(Refused("round.quorum.refused.busy"))
      of(quorum, Open, facts = RoundFacts(busy = true)) must_== Refused("round.quorum.refused.busy")
      in(quorum, frozen) must_== Seq(Refused("job.error.rebalance.frozen"))
    }
    "be refused, in this order: a job on its key, a change half applied, a retired contest, no jurors' rows" in {
      val all = RoundFacts(busy = true, halfApplied = Some("round.half.applied.x"), contestRetired = true, legacy = true)
      of(quorum, Stopped, facts = all) must_== Refused("round.quorum.refused.busy")
      of(quorum, Stopped, facts = all.copy(busy = false)) must_== Refused("round.half.applied.x")
      of(quorum, Stopped, facts = all.copy(busy = false, halfApplied = None)) must_== Refused("job.error.rebalance.retired")
      of(quorum, Stopped, facts = RoundFacts(legacy = true)) must_== Refused("job.error.rebalance.legacy")
    }
  }

  "changing the source and filters (RoundSourcePreviewController.sourceEditState)" should {
    val preview = "round-source-preview-submit"
    val apply   = "round-source-apply-submit"
    "be offered for a round given out to a real admin who sees the other jurors' votes" in {
      in(preview, Phase.givenOut) must_== Seq(Offered)
      in(apply, Phase.givenOut) must_== Seq(Offered)
    }
    "tell one who judges the open round why not (SourceEditState.Juror), whatever else would refuse it" in {
      (for (v <- acting; a <- Seq(preview, apply)) yield in(a, Phase.givenOut ++ Phase.held, v, judging)).flatten.distinct must_==
        Seq(Refused("round.own.votes.changes"))
      of(preview, Open, facts = judging.copy(busy = true, halfApplied = Some("round.half.applied.x"))) must_==
        Refused("round.own.votes.changes")
      (for (a <- Seq(preview, apply)) yield in(a, Phase.setup ++ Phase.creating, facts = judging)).flatten.distinct must_== Seq(Hidden)
    }
    "be hidden from an admin by a role without reach, who judges it or not" in {
      of(preview, Open, facts = RoundFacts(realAdmin = false)) must_== Hidden
      of(apply, Open, facts = RoundFacts(realAdmin = false)) must_== Hidden
      of(preview, Open, facts = judging.copy(realAdmin = false)) must_== Hidden
    }
    "be hidden in a retired contest and while the round is set up or created" in {
      of(preview, Open, facts = RoundFacts(contestRetired = true)) must_== Hidden
      in(preview, Phase.setup ++ Phase.creating) must_== Seq(Hidden)
    }
    "be refused while a change is half applied, and while a job has the round's key" in {
      of(preview, Open, facts = RoundFacts(halfApplied = Some("round.half.applied.x"))) must_== Refused("round.half.applied.x")
      of(preview, Open, facts = RoundFacts(busy = true)) must_== Refused("round.source.preview.busy")
      in(preview, Seq(HeldOpen, HeldStopped)) must_== Seq(Refused("round.source.preview.busy"))
      of(preview, Open, facts = RoundFacts(busy = true, halfApplied = Some("round.half.applied.x"))) must_==
        Refused("round.half.applied.x")
    }
    "be previewed for a frozen round with no job on its key" in {
      in(preview, frozen) must_== Seq(Offered)
    }
    "be refused at the apply with the apply's own words (RoundMembershipHandler.refusal): a job on its key, a job of a round it is linked to" in {
      of(apply, Open, facts = RoundFacts(busy = true)) must_== Refused("round.membership.refused.busy")
      in(apply, Seq(HeldOpen, HeldStopped)) must_== Seq(Refused("round.membership.refused.busy"))
      of(apply, FrozenForOther) must_== Refused("round.membership.refused.linked.running")
      of(apply, LeftFrozen) must_== Offered
      of(apply, Open, facts = RoundFacts(halfApplied = Some("round.half.applied.x"))) must_== Refused("round.half.applied.x")
    }
  }

  "pausing or resuming a juror (Secured.administersRound, RoundRebalanceService.setJurorActive)" should {
    val pause = "round-juror-pause"
    "be offered for a round given out, frozen with no job on its key too, also to one who judges it" in {
      (for (v <- acting; f <- Seq(RoundFacts(), judging)) yield in(pause, Phase.givenOut ++ frozen, v, f)).flatten.distinct must_==
        Seq(Offered)
    }
    "be refused while a job has the round's key" in {
      in(pause, Seq(HeldOpen, HeldStopped)) must_== Seq(Refused("round.juror.busy"))
      of(pause, Open, facts = RoundFacts(busy = true)) must_== Refused("round.juror.busy")
    }
    "be hidden while the round has no jurors' table: set up or being created" in {
      in(pause, Phase.setup ++ Phase.creating) must_== Seq(Hidden)
    }
  }

  "starting and stopping (RoundStartBlock.of, refusedKey; RoundService.startOrStop)" should {
    val start = "round-start-stop"
    "be offered for a round given out, held or frozen too (saved for the freeze's end)" in {
      (for (v <- acting) yield in(start, Phase.givenOut ++ Phase.held, v)).flatten.distinct must_== Seq(Offered)
    }
    "be refused with its block's reason while the round is set up or created" in {
      of(start, Matching) must_== Refused("round.start.refused.selecting")
      of(start, Distributing) must_== Refused("round.still.distributing")
      in(start, Seq(NoFiles, Ready)) must_== Seq(Refused("round.start.refused.not.distributed"))
      of(start, Unfinished) must_== Refused("round.start.refused.reapply.failed")
      of(start, Unfinished, facts = RoundFacts(reapplyCancelled = true)) must_== Refused("round.start.refused.reapply.cancelled")
      of(start, CreationFailed) must_== Refused("round.start.refused.failed")
    }
    "say what a cancelled or unfinished creation needs: with jurors, without and held for review, without and not" in {
      of(start, CreationCancelled) must_== Refused("round.start.refused.cancelled")
      of(start, CreationIncomplete, facts = RoundFacts(hasJurors = false)) must_== Refused("round.start.refused.incomplete.no.jurors")
      of(start, CreationCancelled, facts = RoundFacts(hasJurors = false, reviewFirst = false)) must_==
        Refused("round.start.refused.cancelled.no.jurors.new")
    }
    "in a retired contest, be refused as a Start and offered as a Stop (Round.setActiveOutcome refuses only a start)" in {
      val retired = RoundFacts(contestRetired = true)
      // a Stop: of an open round, or of one held that opens again when its job ends (saved for the job's end)
      (for (v <- acting) yield in(start, Seq(Open, HeldOpen), v, retired)).flatten.distinct must_== Seq(Offered)
      // a Start: of a round stopped, held that stays stopped, or frozen (inactive while frozen: Round.freeze)
      (for (v <- acting) yield in(start, Seq(Stopped, HeldStopped, FrozenForOther, LeftFrozen), v, retired)).flatten.distinct must_==
        Seq(Refused("round.start.refused.retired"))
    }
  }

  "distributing a round held in review (RoundNextStep)" should {
    val distribute = "round-jurors-form"
    "be offered once its files are found" in {
      (for (v <- acting) yield of(distribute, Ready, v)).distinct must_== Seq(Offered)
    }
    "be refused with the step's reason before that" in {
      of(distribute, Matching) must_== Refused("round.next.matching")
      of(distribute, NoFiles) must_== Refused("round.next.no.files")
      of(distribute, Unfinished) must_== Refused("round.review.reapply.unfinished")
    }
    "be hidden outside the setup's steps" in {
      in(distribute, Phase.creating ++ Phase.givenOut ++ Phase.held) must_== Seq(Hidden)
    }
  }

  "the round form's two saves (RoundService.reapplyable; RoundController.saveRound)" should {
    "be Re-apply filters for a round in review with no vote and no job, Save else" in {
      in("round-form-reapply", Seq(NoFiles, Unfinished, Ready)) must_== Seq(Offered)
      in("round-form-save", Seq(NoFiles, Unfinished, Ready)) must_== Seq(Hidden)
      of("round-form-reapply", Matching) must_== Hidden
      of("round-form-save", Matching) must_== Offered
      of("round-form-reapply", Ready, facts = RoundFacts(hasVotes = true)) must_== Hidden
      of("round-form-save", Ready, facts = RoundFacts(hasVotes = true)) must_== Offered
      of("round-form-reapply", Ready, facts = RoundFacts(busy = true)) must_== Hidden
    }
    "be Re-apply filters for a list round whose creation's fill failed (RoundService.failedListCreation)" in {
      val failedList = RoundFacts(failedListCreation = true)
      of("round-form-reapply", CreationFailed, facts = failedList) must_== Offered
      of("round-form-save", CreationFailed, facts = failedList) must_== Hidden
      of("round-form-reapply", CreationFailed, facts = failedList.copy(hasVotes = true)) must_== Hidden
      in("round-form-reapply", Phase.all.filterNot(_ == CreationFailed).filterNot(Set[Phase](NoFiles, Unfinished, Ready)),
        facts = failedList) must_== Seq(Hidden)
    }
    "be Save for a round given out, held or being created" in {
      in("round-form-save", Phase.givenOut ++ Phase.held ++ Phase.creating) must_== Seq(Offered)
      in("round-form-reapply", Phase.givenOut ++ Phase.held ++ Phase.creating) must_== Seq(Hidden)
    }
  }

  "the conflicts' own Save on File rules of a round given out (RoundEditState.excludeCoi; the save's refusals of the tick)" should {
    val coi     = "round-coi-save"
    val free    = Seq(Open, Stopped, FrozenForOther, LeftFrozen)
    val leftOut = RoundFacts(coiLeftOut = true)
    val half    = RoundFacts(halfApplied = Some("round.half.applied.x"))
    "be offered to those who administer the round, given out with no job on its key, whatever the box" in {
      (for (v <- acting; f <- Seq(RoundFacts(), leftOut)) yield in(coi, free, v, f)).flatten.distinct must_== Seq(Offered)
    }
    "be hidden while the round is set up or created: its one form's button saves the box" in {
      (for (f <- Seq(RoundFacts(), leftOut, half)) yield in(coi, Phase.setup ++ Phase.creating, facts = f)).flatten.distinct must_==
        Seq(Hidden)
    }
    "be refused, whatever the box, while a change of the round is half applied (RoundEditState.CoiLockedKey)" in {
      (for (f <- Seq(half, half.copy(coiLeftOut = true), half.copy(busy = true))) yield in(coi, Phase.givenOut ++ Phase.held, facts = f))
        .flatten.distinct must_== Seq(Refused("round.half.applied.coi.locked"))
    }
    "be refused to tick while a job has the round's key, in the save's words (coi.remove.distributing); unticking stays" in {
      in(coi, Seq(HeldOpen, HeldStopped)) must_== Seq(Refused("coi.remove.distributing"))
      in(coi, free, facts = RoundFacts(busy = true)) must_== Seq(Refused("coi.remove.distributing"))
      in(coi, Seq(HeldOpen, HeldStopped), facts = leftOut) must_== Seq(Offered)
      in(coi, free, facts = leftOut.copy(busy = true)) must_== Seq(Offered)
    }
    "be refused to tick to one who judges the open round (round.own.votes.changes); unticking stays theirs; frozen, as for any admin" in {
      (for (v <- acting) yield of(coi, Open, v, judging)).distinct must_== Seq(Refused("round.own.votes.changes"))
      of(coi, Open, facts = judging.copy(coiLeftOut = true)) must_== Offered
      in(coi, Seq(Stopped, FrozenForOther, LeftFrozen), facts = judging) must_== Seq(Offered)
      of(coi, Open, facts = judging.copy(busy = true)) must_== Refused("coi.remove.distributing")
    }
    "be hidden from an organizer and a juror" in {
      (for (v <- watching; f <- Seq(RoundFacts(), leftOut)) yield in(coi, Phase.all, v, f)).flatten.distinct must_== Seq(Hidden)
    }
  }

  "giving out new and extra files from File rules of a round given out (RoundService.distributeNewFiles; the form's lock)" should {
    val give = "round-new-files"
    val free = Seq(Open, Stopped, FrozenForOther, LeftFrozen)
    "be offered to those who administer the round, given out with no job on its key, also to one who judges it" in {
      (for (v <- acting; f <- Seq(RoundFacts(), judging)) yield in(give, free, v, f)).flatten.distinct must_== Seq(Offered)
    }
    "be hidden while the round is set up or created: its one form has the extra files" in {
      in(give, Phase.setup ++ Phase.creating) must_== Seq(Hidden)
    }
    "be refused, in the save's order: a change half applied, a job on its key (round.distribute.running), no jurors" in {
      val all = RoundFacts(halfApplied = Some("round.half.applied.x"), busy = true, hasJurors = false)
      of(give, Open, facts = all) must_== Refused("round.half.applied.x")
      of(give, Open, facts = all.copy(halfApplied = None)) must_== Refused("round.distribute.running")
      in(give, Seq(HeldOpen, HeldStopped)) must_== Seq(Refused("round.distribute.running"))
      in(give, Seq(HeldOpen, HeldStopped), facts = RoundFacts(halfApplied = Some("round.half.applied.x"))) must_==
        Seq(Refused("round.half.applied.x"))
      in(give, free, facts = RoundFacts(hasJurors = false)) must_== Seq(Refused("round.new.files.locked"))
    }
    "be hidden from an organizer and a juror" in {
      in(give, Phase.all, Viewer.Organizer) must_== Seq(Hidden)
      in(give, Phase.all, Viewer.Juror) must_== Seq(Hidden)
    }
  }

  "changing the vote type and the highest rate (RoundService.ratingChangeRefusal: until the first cast vote)" should {
    val rating = "round-rating-save"
    val setUp  = Seq(NoFiles, Unfinished, Ready)
    val voted  = RoundFacts(votesCast = true)
    val taken  = RoundFacts(takenByLaterRound = true)
    val half   = RoundFacts(halfApplied = Some("round.half.applied.x"))
    "be offered to those who administer the round while it is held in review, and given out with no vote cast" in {
      (for (v <- acting) yield in(rating, setUp ++ Phase.givenOut, v)).flatten.distinct must_== Seq(Offered)
    }
    "be offered with vote rows of rate 0 only (a distribution's tasks, no votes)" in {
      in(rating, setUp ++ Phase.givenOut, facts = RoundFacts(hasVotes = true)) must_== Seq(Offered)
    }
    "be refused once a vote is cast, in every phase that shows it" in {
      in(rating, setUp ++ Phase.givenOut ++ Phase.held :+ Distributing, facts = voted) must_== Seq(Refused("round.rates.locked.voted"))
    }
    "be refused while a later round takes its files" in {
      in(rating, setUp ++ Phase.givenOut ++ Phase.held :+ Distributing, facts = taken) must_== Seq(Refused("round.rates.locked.taken"))
    }
    "be refused while a job has the round: held by it, giving its files out, or on its key" in {
      (in(rating, Seq(HeldOpen, HeldStopped, Distributing)) must_== Seq(Refused("round.rates.locked.job"))) and
        (in(rating, setUp ++ Phase.givenOut ++ frozen, facts = RoundFacts(busy = true)) must_== Seq(Refused("round.rates.locked.job")))
    }
    "be refused while a change of its files or of its jurors per file is half applied, in its own words" in {
      in(rating, Phase.givenOut ++ frozen, facts = half) must_== Seq(Refused("round.rates.locked.half.applied"))
    }
    "be refused while the round is frozen with no job on its key" in {
      in(rating, frozen) must_== Seq(Refused("round.rates.locked.frozen"))
    }
    "be refused, in this order: a vote cast, a later round, a job on its key, a change half applied, frozen" in {
      val all = RoundFacts(votesCast = true, takenByLaterRound = true, busy = true, halfApplied = Some("round.half.applied.x"))
      (of(rating, Open, facts = all) must_== Refused("round.rates.locked.voted")) and
        (of(rating, Open, facts = all.copy(votesCast = false)) must_== Refused("round.rates.locked.taken")) and
        (of(rating, Ready, facts = all.copy(votesCast = false)) must_== Refused("round.rates.locked.taken")) and
        (of(rating, LeftFrozen, facts = all.copy(votesCast = false, takenByLaterRound = false)) must_== Refused("round.rates.locked.job")) and
        (of(rating, LeftFrozen, facts = half) must_== Refused("round.rates.locked.half.applied")) and
        (of(rating, HeldOpen, facts = half) must_== Refused("round.rates.locked.job"))
    }
    "tell one who judges the open round why not, before every other reason: whether others voted is not theirs to see" in {
      val judgingAll = judging.copy(votesCast = true, takenByLaterRound = true, busy = true)
      (for (v <- acting; f <- Seq(judging, judgingAll)) yield in(rating, Seq(Open, HeldOpen, FrozenForOther, LeftFrozen), v, f))
        .flatten.distinct must_== Seq(Refused("round.rates.locked.own.votes"))
    }
    "be hidden before the round's files are found: while they are matched, and for a creation that failed, was cancelled or did not finish" in {
      (for (f <- Seq(RoundFacts(), voted, taken, RoundFacts(failedListCreation = true), RoundFacts(busy = true), judging))
        yield in(rating, Seq(Matching, CreationFailed, CreationCancelled, CreationIncomplete), facts = f)).flatten.distinct must_==
        Seq(Hidden)
    }
    "be hidden from an organizer and a juror, whatever the facts" in {
      (for (v <- watching; f <- Seq(RoundFacts(), voted, judging)) yield in(rating, Phase.all, v, f)).flatten.distinct must_== Seq(Hidden)
    }
  }

  "finding the matching files again (RoundStartBlock.mayFindFilesAgain)" should {
    val again = "round-find-again"
    "be offered for a cancelled or unfinished creation held for review, with no jurors" in {
      in(again, Seq(CreationCancelled, CreationIncomplete), facts = RoundActions.showing(again)) must_== Seq(Offered)
    }
    "be hidden with jurors, when the creation was not held for review, and in every other phase" in {
      of(again, CreationCancelled) must_== Hidden
      of(again, CreationCancelled, facts = RoundFacts(hasJurors = false, reviewFirst = false)) must_== Hidden
      in(again, Phase.all.filterNot(Set[Phase](CreationCancelled, CreationIncomplete)), facts = RoundActions.showing(again)) must_==
        Seq(Hidden)
    }
  }

  "disqualifying and requalifying files (RoundConflictsHandler.refusal, RoundConflictsService.TabKeys)" should {
    val both = Seq("coi-disqualify", "coi-requalify")
    "be offered for an open round and a stopped one (docs/plans/2026-12-06-disqualify-open-round.md, part 3: the job pauses an open round)" in {
      (for (a <- both; v <- acting; p <- Seq(Open, Stopped)) yield of(a, p, v)).distinct must_== Seq(Offered)
    }
    "be refused, in the gate's order: being set up, a job on its key, a change half applied, frozen, one who judges the open round" in {
      (for (a <- both) yield in(a, Phase.setup ++ Phase.creating)).flatten.distinct must_== Seq(Refused("coi.action.setup"))
      (for (a <- both) yield in(a, Seq(HeldOpen, HeldStopped))).flatten.distinct must_== Seq(Refused("coi.action.busy"))
      (for (a <- both) yield of(a, Stopped, facts = RoundFacts(busy = true, halfApplied = Some("round.half.applied.x")))).distinct must_==
        Seq(Refused("coi.action.busy"))
      (for (a <- both) yield of(a, Open, facts = RoundFacts(halfApplied = Some("round.half.applied.x")))).distinct must_==
        Seq(Refused("round.half.applied.x"))
      (for (a <- both) yield in(a, frozen)).flatten.distinct must_== Seq(Refused("coi.disqualify.frozen"))
      // one who judges the open round (as a source change): after a job and a change half applied
      (for (a <- both; v <- acting) yield of(a, Open, v, judging)).distinct must_== Seq(Refused("round.own.votes.changes"))
      (for (a <- both) yield of(a, Open, facts = judging.copy(busy = true))).distinct must_== Seq(Refused("coi.action.busy"))
      (for (a <- both) yield of(a, Open, facts = judging.copy(halfApplied = Some("round.half.applied.x")))).distinct must_==
        Seq(Refused("round.half.applied.x"))
      // held and frozen as before, whoever judges it
      (for (a <- both) yield in(a, Seq(HeldOpen, HeldStopped), facts = judging)).flatten.distinct must_== Seq(Refused("coi.action.busy"))
      (for (a <- both) yield in(a, frozen, facts = judging)).flatten.distinct must_== Seq(Refused("coi.disqualify.frozen"))
    }
    "be hidden from an organizer and a juror, whatever the phase" in {
      (for (a <- both; v <- watching) yield in(a, Phase.all, v)).flatten.distinct must_== Seq(Hidden)
    }
  }

  "the local image cache (ImageController.startRoundImageCache; the round form)" should {
    "be offered where the round form shows it: not while the round is in review" in {
      in("round-cache-start", Phase.givenOut ++ Phase.held ++ Seq(CreationFailed, CreationCancelled, CreationIncomplete)) must_==
        Seq(Offered)
      in("round-cache-start", Phase.setup + Distributing) must_== Seq(Hidden)
    }
    "be offered while a creation that is not held in review has its files matched or given out by a job" in {
      in("round-cache-start", Seq(Matching, Distributing), facts = RoundFacts(inReview = false)) must_== Seq(Offered)
      in("round-cache-start", Seq(NoFiles, Unfinished, Ready), facts = RoundFacts(inReview = false)) must_== Seq(Hidden)
    }
    "be hidden where the form is the re-apply's (RoundEditState.settingUp): a list round whose creation's fill failed" in {
      of("round-cache-start", CreationFailed, facts = RoundFacts(failedListCreation = true)) must_== Hidden
      of("round-cache-start", CreationFailed, facts = RoundFacts(failedListCreation = true, hasVotes = true)) must_== Offered
    }
  }

  "root's three (RoundFreezes.leftFrozen; RoundJobGate.abandonOffered; the repair of the round's file list)" should {
    "be root's only" in {
      (for (v <- Viewer.all if v != Viewer.Root; p <- Phase.all; a <- Seq("round-release-freeze", "round-job-abandon", "round-files-repair"))
        yield of(a, p, v, RoundFacts(abandonable = true))).distinct must_== Seq(Hidden)
    }
    "repair the round's file list in every phase, whatever the facts (RoundImageCheckController.checkRound: root, no phase check; design D, step 4, task 7)" in {
      in("round-files-repair", Phase.all, Viewer.Root) must_== Seq(Offered)
      in("round-files-repair", Phase.all, Viewer.Root, RoundFacts(busy = true, contestRetired = true, ownVotesOnly = true)) must_== Seq(Offered)
    }
    "release a round left frozen" in {
      of("round-release-freeze", LeftFrozen, Viewer.Root) must_== Offered
      of("round-release-freeze", LeftFrozen, Viewer.Root, judging) must_== Offered
      in("round-release-freeze", Phase.all.filterNot(_ == LeftFrozen), Viewer.Root) must_== Seq(Hidden)
    }
    "abandon a change that failed after saving, of a round given out" in {
      in("round-job-abandon", Phase.givenOut ++ Phase.held, Viewer.Root, RoundActions.showing("round-job-abandon")) must_== Seq(Offered)
      in("round-job-abandon", Phase.givenOut ++ Phase.held, Viewer.Root) must_== Seq(Hidden)
      in("round-job-abandon", Phase.setup ++ Phase.creating, Viewer.Root, RoundActions.showing("round-job-abandon")) must_== Seq(Hidden)
    }
  }
}
