package controllers

import controllers.RoundEditState.OnDemand
import controllers.SettingLock.{Editable, Elsewhere, Locked}
import db.scalikejdbc.Round
import org.specs2.mutable.Specification
import play.api.libs.json.Json
import services.distribution.{RoundJobGate, RoundJobHold}
import services.jobs.{Job, JobError, JobStatus}

import java.time.Instant

/** [[RoundEditState]]: which of a round's settings can change now, and why not, from its facts (pure: no database).
  * The form's rendering of each lock is covered by the round form's specs (RoundEditPageSpec, RoundCriteriaSpec,
  * RoundMembershipAbandonSpec, …); the reasons' keys by MessagesCompletenessSpec.
  */
class RoundEditStateSpec extends Specification {

  private def job(kind: String = "round_membership", status: String = JobStatus.Failed): Job =
    Job(id = 7L, kind = kind, contestId = Some(1L), subjectType = Some("round"), subjectId = Some(10L),
      dedupeKey = None, status = status, params = Json.obj(), state = Json.obj(), progressDone = None,
      progressTotal = None, progressUnit = None, error = None, attempts = 1, createdBy = None, owner = None,
      createdAt = Instant.EPOCH, startedAt = None, updatedAt = None, finishedAt = None, heartbeatAt = None)

  /** A saved yes/no round, stopped after its distribution (no status: from its flags). */
  private val binary = new Round(id = Some(10L), contestId = 1L, number = 2L)
  private val rated = binary.copy(rates = Round.ratesById(5))
  /** Being set up: filled, held in review. */
  private val inReview = binary.copy(distributing = true, status = Some(Round.Status.Paused))
  private val open = binary.copy(active = true)

  private def saved(round: Round): RoundEditState = RoundEditState(stored = Some(round), isNew = false)

  "a new round's form" should {
    "have every setting on the form but the jurors per file, chosen on the jurors form" in {
      val s = RoundEditState.NewRound
      (s.isNew must beTrue) and (s.filters must_== Editable) and (s.uploadDates must_== Editable) and
        (s.rates must_== Editable) and (s.criteria must_== Editable) and (s.scoreRule must_== Editable) and
        (s.worstMark must_== Editable) and (s.excludeCoi must_== Editable) and (s.details must_== Editable) and
        (s.jurorsPerFile must_== Locked(RoundEditState.QuorumSetupKey)) and (s.unratedRound must beFalse) and
        (s.coiHeld must beNone) and (s.distributed must beFalse)
    }
  }

  "a round being set up (re-apply)" should {
    "have its source, filters, upload dates and rating type on the form" in {
      val s = saved(inReview).copy(reapply = true)
      (s.filters must_== Editable) and (s.uploadDates must_== Editable) and (s.rates must_== Editable) and
        (s.ratesEditable must beTrue) and (s.unratedRound must beFalse)
    }

    "lock its rating type when a later round takes its files" in {
      val s = saved(inReview).copy(reapply = true, takenFrom = true,
        ratingRefusal = OnDemand.now(Some(JobError(RoundEditState.RatesLockedTakenKey, Seq("3")))))
      (s.filters must_== Editable) and (s.ratesEditable must beFalse) and
        (s.rates must_== Locked(RoundEditState.RatesLockedTakenKey, Seq("3"))) and
        (s.unratedRound must beTrue) // a yes/no round whose rating can't change: no criteria, no worst mark
    }

    "keep its jurors per file for the jurors form" in {
      saved(inReview).copy(reapply = true).jurorsPerFile must_== Locked(RoundEditState.QuorumSetupKey)
    }
  }

  "a round not being set up" should {
    "lock its filters and upload dates, its rating by the rule's reason, when not distributed" in {
      // e.g. in review with a job running (RoundService.reapplyable false), or a draft
      val s = saved(inReview).copy(ratingRefusal = OnDemand.now(Some(JobError(RoundEditState.RatesLockedSetupKey))))
      (s.filters must_== Locked(RoundEditState.FiltersLockedKey)) and
        (s.uploadDates must_== Locked(RoundEditState.UploadLockedKey)) and
        (s.rates must_== Locked(RoundEditState.RatesLockedSetupKey)) and (s.distributed must beFalse)
    }

    "change its rating on the form while held in review and the rule lets it, also when its filters are not re-applied" in {
      // in review with rows of rate 0 of a distribution that didn't finish: no re-apply (a vote row), the rating free
      val s = saved(inReview)
      (s.reapply must beFalse) and (s.ratesEditable must beTrue) and (s.rates must_== Editable)
    }

    "say that a round given out, which the rule lets change, changes its rating on Jurors and voting, not on this form" in {
      (saved(open).rates must_== Elsewhere(RoundEditState.RatesElsewhereKey)) and (saved(open).ratesEditable must beFalse) and
        (saved(binary).rates must_== Elsewhere(RoundEditState.RatesElsewhereKey)) and
        (saved(open).voteType must_== Elsewhere(RoundEditState.RatesElsewhereKey))
    }

    "lock a given-out round's rating with the rule's reason, and with the own votes' one for an admin who judges it open" in {
      val voted = OnDemand.now(Some(JobError(RoundEditState.RatesLockedVotedKey)))
      (saved(open).copy(ratingRefusal = voted).rates must_== Locked(RoundEditState.RatesLockedVotedKey)) and
        (saved(open).copy(ratingRefusal = voted, ownVotesOnly = true).rates must_== Locked(RoundEditState.RatesLockedOwnVotesKey)) and
        (saved(open).copy(ownVotesOnly = true).rates must_== Locked(RoundEditState.RatesLockedOwnVotesKey))
    }

    "read the rule once, and not for a new round" in {
      var reads = 0
      val counted = OnDemand { reads += 1; Option(JobError(RoundEditState.RatesLockedJobKey)) }
      val created = RoundEditState.NewRound.copy(ratingRefusal = counted).rates
      val readsForNew = reads
      val state = saved(inReview).copy(ratingRefusal = counted)
      val locked = state.rates
      (created must_== Editable) and (readsForNew === 0) and
        (locked must_== Locked(RoundEditState.RatesLockedJobKey)) and (state.voteType must_== locked) and (reads === 1)
    }

    "keep the details, the worst mark and the file score on the form" in {
      val s = saved(open.copy(rates = Round.ratesById(5)))
      (s.details must_== Editable) and (s.worstMark must_== Editable) and (s.scoreRule must_== Editable)
    }
  }

  "a distributed round's source and filters" should {
    "be changed by Edit source and filters… for those offered it" in {
      val s = saved(open).copy(sourceEdit = Some(SourceEditState.Offered))
      (s.distributed must beTrue) and (s.filters must_== Elsewhere(RoundEditState.FiltersSourceEditKey)) and
        (s.filters.editable must beFalse) and (s.uploadDates must_== Locked(RoundEditState.UploadLockedKey))
    }

    "be locked, the note beside the source saying why, while a change is half applied" in {
      val s = saved(open).copy(sourceEdit = Some(SourceEditState.HalfApplied(job())))
      s.filters must_== Locked(RoundEditState.FiltersSourceNoteKey)
    }

    "be locked, the note beside the source saying why, for an admin who is a juror of the open round" in {
      saved(open).copy(sourceEdit = Some(SourceEditState.Juror)).filters must_== Locked(RoundEditState.FiltersSourceNoteKey)
    }

    "be locked with the general reason for a viewer offered nothing (an organizer, a retired contest)" in {
      saved(open).filters must_== Locked(RoundEditState.FiltersLockedKey)
    }
  }

  "the criteria" should {
    "be locked once the round is started, its stored ones listed" in {
      val s = saved(rated.copy(active = true)).copy(startedCriteria = Some(Seq(3L, 4L)))
      (s.criteria must_== Locked(RoundEditState.CriteriaLockedKey)) and (s.lockedCriteria must beSome(Seq(3L, 4L)))
    }

    "be on the form before the round is started" in {
      val s = saved(rated)
      (s.criteria must_== Editable) and (s.lockedCriteria must beNone) and (s.unratedRound must beFalse)
    }

    "be left out of a yes/no round's form" in {
      saved(binary).unratedRound must beTrue
    }

    "with criteria turned off: locked with why, a round's own listed, none offered to a round without them" in {
      val own = saved(rated).copy(criteriaOff = true, criterionIds = RoundEditState.OnDemand.now(Seq(3L, 4L)))
      val started = saved(rated.copy(active = true)).copy(criteriaOff = true, startedCriteria = Some(Seq(3L)),
        criterionIds = RoundEditState.OnDemand.now(Seq(3L)))
      val without = saved(rated).copy(criteriaOff = true)
      val fresh = RoundEditState(criteriaOff = true)
      (own.criteria must_== Locked(RoundEditState.CriteriaOffKey)) and (own.lockedCriteria must beSome(Seq(3L, 4L))) and
        (own.criteriaHidden must beFalse) and
        (started.criteria must_== Locked(RoundEditState.CriteriaOffKey)) and (started.lockedCriteria must beSome(Seq(3L))) and
        (without.criteriaHidden must beTrue) and (fresh.criteriaHidden must beTrue) and (fresh.lockedCriteria must beNone)
    }

    "with criteria turned off: hold a rated round with criteria at Rating, the rating's own lock first" in {
      val setUp = rated.copy(distributing = true)
      def state(r: Round, ids: Seq[Long], off: Boolean, reapply: Boolean = true) =
        saved(r).copy(reapply = reapply, criteriaOff = off, criterionIds = RoundEditState.OnDemand.now(ids))
      (state(setUp, Seq(3L), off = true).voteType must_== Locked(RoundEditState.VoteTypeCriteriaKey)) and
        (state(setUp, Seq(3L), off = true).rates must_== Editable) and
        (state(setUp, Nil, off = true).voteType must_== Editable) and
        (state(setUp, Seq(3L), off = false).voteType must_== Editable) and
        (state(rated, Seq(3L), off = true, reapply = false).voteType must_== state(rated, Seq(3L), off = true, reapply = false).rates) and
        (RoundEditState.voteTypeHeld(setUp.copy(hasCriteria = true), criteriaEnabled = false) must beTrue) and
        (RoundEditState.voteTypeHeld(setUp.copy(hasCriteria = true), criteriaEnabled = true) must beFalse) and
        (RoundEditState.voteTypeHeld(binary.copy(hasCriteria = true), criteriaEnabled = false) must beFalse)
    }
  }

  "the jurors per file of a distributed round" should {
    "be changed by Change… on their own page for those who see the other jurors' votes" in {
      val s = saved(open).copy(quorumChange = Some(true))
      (s.jurorsPerFile must_== Elsewhere(RoundEditState.QuorumChangeKey)) and
        (s.jurorsPerFileSaidBesideSource must beFalse)
    }

    "be locked for an admin who is a juror of the round, said once beside the source" in {
      val juror = saved(open).copy(quorumChange = Some(false), sourceEdit = Some(SourceEditState.Juror))
      val other = saved(open).copy(quorumChange = Some(false))
      (juror.jurorsPerFile must_== Locked(RoundEditState.OwnVotesKey)) and
        (juror.jurorsPerFileSaidBesideSource must beTrue) and
        (other.jurorsPerFile must_== Locked(RoundEditState.OwnVotesKey)) and
        (other.jurorsPerFileSaidBesideSource must beFalse)
    }

    "be locked with the jurors page's reason when no change is offered (held by a job, being set up)" in {
      saved(open).jurorsPerFile must_== Locked(RoundEditState.QuorumLockedKey)
    }
  }

  "Leave out conflicts of interest" should {
    "be held at its stored value while a change to the round is half applied" in {
      val held = saved(open.copy(excludeCoi = true)).copy(halfApplied = Some(job()))
      val heldOff = saved(open).copy(halfApplied = Some(job(kind = "round_rebalance")))
      (held.excludeCoi must_== Locked(RoundEditState.CoiLockedKey)) and (held.coiHeld must beSome(true)) and
        (heldOff.coiHeld must beSome(false)) and (heldOff.excludeCoi.editable must beFalse)
    }

    "be on the form otherwise" in {
      val s = saved(open)
      (s.excludeCoi must_== Editable) and (s.coiHeld must beNone)
    }

    "be on a new round's form whatever job is given" in {
      RoundEditState.NewRound.copy(halfApplied = Some(job())).excludeCoi must_== Editable
    }

    "be locked with its reason for one who judges the open round, where the save would refuse the tick: not ticked yet, the round open to its jurors [part 3 of docs/plans/2026-12-06-disqualify-open-round.md]" in {
      val judging = saved(open).copy(ownVotesOnly = true)
      (judging.excludeCoi must_== Locked(RoundEditState.OwnVotesKey)) and (judging.coiHeld must beSome(false))
    }

    "stay on the form for one who judges the round where the save takes it: ticked already (unticking is theirs), the round stopped, held by a job or frozen for another's" in {
      val ticked = saved(open.copy(excludeCoi = true)).copy(ownVotesOnly = true)
      // ownVotesOnly is false on a stopped round (load reads it so); given here to show the round's flags decide too
      val stopped = saved(binary).copy(ownVotesOnly = true)
      val held = saved(binary.copy(freezeCount = 1)).copy(ownVotesOnly = true)
      Seq(ticked, stopped, held).map(s => (s.excludeCoi, s.coiHeld)) must_== Seq.fill(3)((Editable, None))
    }

    "give a change half applied its own reason before the judging one (question 4's order)" in {
      saved(open).copy(ownVotesOnly = true, halfApplied = Some(job())).excludeCoi must_== Locked(RoundEditState.CoiLockedKey)
    }
  }

  "the file score" should {
    "be locked by the save's refusal while a change to a round taking its files is half applied" in {
      val refusal = JobError(RoundJobGate.ScoreRuleKey, Seq("2", "3"))
      saved(rated).copy(scoreRuleRefusal = OnDemand.now(Some(refusal))).scoreRule must_==
        Locked(RoundEditState.ScoreRuleLockedKey, Seq("2", "3"))
    }
  }

  "the worst mark" should {
    "be on the form for a rated round without criteria, and for a new round" in {
      (saved(rated).worstMark must_== Editable) and (saved(rated.copy(active = true)).worstMark must_== Editable) and
        (RoundEditState.NewRound.worstMark must_== Editable)
    }

    "be locked, as the save refuses it, for a round with criteria, started or not" in {
      val notStarted = saved(rated).copy(criterionIds = OnDemand.now(Seq(3L)))
      val started = saved(rated.copy(active = true)).copy(criterionIds = OnDemand.now(Seq(3L)), startedCriteria = Some(Seq(3L)))
      (notStarted.worstMark must_== Locked(RoundEditState.WorstMarkKey)) and
        (started.worstMark must_== Locked(RoundEditState.WorstMarkKey)) and
        (RoundEditState.WorstMarkKey === EditRound.WorstMarkRatedOnly)
    }

    "be locked for a yes/no or comments-only round, also one being set up (by its stored rating)" in {
      (saved(binary).worstMark must_== Locked(RoundEditState.WorstMarkKey)) and
        (saved(inReview).copy(reapply = true).worstMark must_== Locked(RoundEditState.WorstMarkKey)) and
        (saved(binary.copy(rates = Round.commentsOnlyRound)).worstMark must_== Locked(RoundEditState.WorstMarkKey))
    }
  }

  "the facts read on demand (the criteria, the score rule's refusal, the job holding the round)" should {
    "not be read for the round form's locks, and be read once when asked for" in {
      var reads = 0
      def counted[A](a: A): OnDemand[A] = OnDemand { reads += 1; a }
      val hold = RoundJobHold(job(kind = "round_rebalance", status = JobStatus.Running), open = true)
      val s = saved(rated.copy(active = true)).copy(criterionIds = counted(Seq.empty[Long]),
        scoreRuleRefusal = counted(Option.empty[JobError]), hold = counted(Option(hold)))
      // what the round form reads
      val formLocks = Seq(s.filters, s.uploadDates, s.rates, s.criteria, s.excludeCoi, s.jurorsPerFile, s.details)
      val formFacts = (s.unratedRound, s.lockedCriteria, s.coiHeld, s.distributed, s.jurorsPerFileSaidBesideSource)
      val byForm = reads
      val asked = (s.hold.value, s.hold.value, s.scoreRule, s.worstMark)
      (formLocks.size === 7) and (formFacts._1 must beFalse) and (byForm === 0) and (asked._1 must beSome(hold)) and (asked._3 must_== Editable) and (asked._4 must_== Editable) and
        (reads === 3)
    }
  }

  "a lock's reason" should {
    "be none for an editable setting, and the key and arguments otherwise" in {
      (Editable.reason must beNone) and (Editable.editable must beTrue) and
        (Elsewhere("k").reason must beSome(("k", Seq.empty[String]))) and
        (Locked("k", Seq("1")).reason must beSome(("k", Seq("1")))) and (Locked("k").editable must beFalse)
    }

    "name every key once" in {
      RoundEditState.Keys.distinct.size must_== RoundEditState.Keys.size
    }
  }
}
