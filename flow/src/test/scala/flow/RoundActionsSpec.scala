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

  private val acting   = Seq(Viewer.Admin, Viewer.Root, Viewer.AdminJuror)
  private val watching = Seq(Viewer.Organizer, Viewer.Juror)

  "every answer" should {
    "be for every action, whatever the phase and the viewer" in {
      (for (p <- Phase.all; v <- Viewer.all) yield RoundActions.of(p, v).keySet).distinct must_== Seq(RoundActions.all.toSet)
    }
    "hide every action from an organizer and a juror" in {
      (for (p <- Phase.all; v <- watching; a <- RoundActions.all) yield of(a, p, v)).distinct must_== Seq(Hidden)
    }
    "know a model's other buttons of an action" in {
      RoundActions.buttons("round-voting-save") must_== "round-form-save"
      RoundActions.buttons("coi-round-stop") must_== "round-start-stop"
      RoundActions.buttons("round-source-preview-again") must_== "round-source-preview-submit"
      RoundActions.all.forall(a => RoundActions.buttons(a) == a) must beTrue
    }
  }

  "adding a juror (RoundRebalanceHandler.roundRefusal, addOffered)" should {
    val add = "round-juror-add-form"
    "be offered for a round given out, open or stopped, to those who administer it" in {
      (for (v <- acting) yield in(add, Phase.givenOut, v)).flatten.distinct must_== Seq(Offered)
    }
    "be refused while the round is frozen" in {
      in(add, Phase.held) must_== Seq(Refused("job.error.rebalance.frozen"))
    }
    "be refused while the round is being set up or created" in {
      in(add, Phase.setup ++ Phase.creating) must_== Seq(Refused("job.error.rebalance.setting.up"))
    }
    "be refused in a retired contest, for a round from before its jurors' rows, and while a job has its key, in that order" in {
      of(add, Open, facts = RoundFacts(contestRetired = true, legacy = true, busy = true)) must_== Refused("job.error.rebalance.retired")
      of(add, Open, facts = RoundFacts(legacy = true, busy = true)) must_== Refused("job.error.rebalance.legacy")
      of(add, Open, facts = RoundFacts(busy = true)) must_== Refused("job.error.rebalance.busy")
    }
  }

  "reassigning a juror's files (RoundRebalanceHandler.reassignRefusal, RoundReassign.reassignableJurors)" should {
    val reassign = "round-juror-reassign-form"
    "be offered for an open round only" in {
      of(reassign, Open) must_== Offered
      of(reassign, Stopped) must_== Refused("job.error.rebalance.reassign.not.running")
      in(reassign, Phase.setup ++ Phase.creating) must_== Seq(Refused("job.error.rebalance.reassign.not.running"))
      in(reassign, Phase.held) must_== Seq(Refused("job.error.rebalance.frozen"))
    }
    "be refused for a round from before its jurors' rows, and hidden with nothing to reassign" in {
      of(reassign, Open, facts = RoundFacts(legacy = true)) must_== Refused("job.error.rebalance.reassign.legacy")
      of(reassign, Open, facts = RoundFacts(reassignable = false)) must_== Hidden
    }
  }

  "changing the jurors per file (RoundQuorum.offered, RoundQuorumController.mayPreview)" should {
    val quorum = "round-quorum-form"
    "be offered for a round given out to those who see the other jurors' votes" in {
      in(quorum, Phase.givenOut) must_== Seq(Offered)
      in(quorum, Phase.givenOut, Viewer.Root) must_== Seq(Offered)
    }
    "be hidden from an admin who is a juror of the open round, in every phase" in {
      in(quorum, Phase.all, Viewer.AdminJuror) must_== Seq(Hidden)
    }
    "be hidden while the round is set up or created, and refused while it is frozen or a change is half applied" in {
      in(quorum, Phase.setup ++ Phase.creating) must_== Seq(Hidden)
      in(quorum, Phase.held) must_== Seq(Refused("job.error.rebalance.frozen"))
      of(quorum, Open, facts = RoundFacts(halfApplied = Some("round.half.applied.x"))) must_== Refused("round.half.applied.x")
    }
  }

  "changing the source and filters (RoundSourcePreviewController.sourceEditState)" should {
    val preview = "round-source-preview-submit"
    val apply   = "round-source-apply-submit"
    "be offered for a round given out to a real admin who sees the other jurors' votes" in {
      in(preview, Phase.givenOut) must_== Seq(Offered)
      in(apply, Phase.givenOut) must_== Seq(Offered)
    }
    "be hidden from an admin who is a juror of the open round, and from an admin by a role without reach" in {
      in(preview, Phase.all, Viewer.AdminJuror) must_== Seq(Hidden)
      in(apply, Phase.all, Viewer.AdminJuror) must_== Seq(Hidden)
      of(preview, Open, facts = RoundFacts(realAdmin = false)) must_== Hidden
    }
    "be hidden in a retired contest and while the round is set up or created" in {
      of(preview, Open, facts = RoundFacts(contestRetired = true)) must_== Hidden
      in(preview, Phase.setup ++ Phase.creating) must_== Seq(Hidden)
    }
    "be refused while a change is half applied, and while a job has the round's key" in {
      of(preview, Open, facts = RoundFacts(halfApplied = Some("round.half.applied.x"))) must_== Refused("round.half.applied.x")
      of(preview, Open, facts = RoundFacts(busy = true)) must_== Refused("round.source.preview.busy")
      in(preview, Seq(HeldOpen, HeldStopped)) must_== Seq(Refused("round.source.preview.busy"))
    }
  }

  "pausing or resuming a juror (Secured.administersRound, RoundRebalanceService.setJurorActive)" should {
    val pause = "round-juror-pause"
    "be offered for a round given out, to an admin who is its juror too" in {
      (for (v <- acting) yield in(pause, Phase.givenOut + LeftFrozen, v)).flatten.distinct must_== Seq(Offered)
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
    "be offered for a round given out, held or left frozen too (saved for the job's end)" in {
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
    "be refused in a retired contest" in {
      of(start, Stopped, facts = RoundFacts(contestRetired = true)) must_== Refused("round.start.refused.retired")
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
    }
    "be Save for a round given out, held or being created" in {
      in("round-form-save", Phase.givenOut ++ Phase.held ++ Phase.creating) must_== Seq(Offered)
      in("round-form-reapply", Phase.givenOut ++ Phase.held ++ Phase.creating) must_== Seq(Hidden)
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

  "disqualifying and requalifying files (RoundConflicts.gate, RoundConflictsController.refusal)" should {
    val both = Seq("coi-disqualify", "coi-requalify")
    "be offered for a stopped round" in {
      (for (a <- both; v <- acting) yield of(a, Stopped, v)).distinct must_== Seq(Offered)
    }
    "be refused, in the gate's order: being set up, a job on its key, a change half applied, frozen, open" in {
      (for (a <- both) yield in(a, Phase.setup ++ Phase.creating)).flatten.distinct must_== Seq(Refused("coi.action.setup"))
      (for (a <- both) yield in(a, Seq(HeldOpen, HeldStopped))).flatten.distinct must_== Seq(Refused("coi.remove.distributing"))
      (for (a <- both) yield of(a, Stopped, facts = RoundFacts(busy = true, halfApplied = Some("round.half.applied.x")))).distinct must_==
        Seq(Refused("coi.remove.distributing"))
      (for (a <- both) yield of(a, Open, facts = RoundFacts(halfApplied = Some("round.half.applied.x")))).distinct must_==
        Seq(Refused("round.half.applied.x"))
      (for (a <- both) yield of(a, LeftFrozen)).distinct must_== Seq(Refused("coi.disqualify.frozen"))
      (for (a <- both) yield of(a, Open)).distinct must_== Seq(Refused("coi.action.open"))
    }
  }

  "the local image cache (ImageController.startRoundImageCache; the round form)" should {
    "be offered where the round form shows it: not while the round is in review" in {
      in("round-cache-start", Phase.givenOut ++ Phase.held ++ Phase.creating) must_== Seq(Offered)
      in("round-cache-start", Phase.setup) must_== Seq(Hidden)
    }
  }

  "root's two (RoundFreezes.leftFrozen; RoundJobGate.abandonOffered)" should {
    "be root's only" in {
      (for (v <- Viewer.all if v != Viewer.Root; p <- Phase.all; a <- Seq("round-release-freeze", "round-job-abandon"))
        yield of(a, p, v, RoundFacts(abandonable = true))).distinct must_== Seq(Hidden)
    }
    "release a round left frozen" in {
      of("round-release-freeze", LeftFrozen, Viewer.Root) must_== Offered
      in("round-release-freeze", Phase.all.filterNot(_ == LeftFrozen), Viewer.Root) must_== Seq(Hidden)
    }
    "abandon a change that failed after saving, of a round given out" in {
      in("round-job-abandon", Phase.givenOut ++ Phase.held, Viewer.Root, RoundActions.showing("round-job-abandon")) must_== Seq(Offered)
      in("round-job-abandon", Phase.givenOut ++ Phase.held, Viewer.Root) must_== Seq(Hidden)
      in("round-job-abandon", Phase.setup ++ Phase.creating, Viewer.Root, RoundActions.showing("round-job-abandon")) must_== Seq(Hidden)
    }
  }
}
