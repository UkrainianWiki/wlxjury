package controllers
package round.edit

import controllers.SettingLock.{Editable, Locked}
import db.scalikejdbc.{CriterionJdbc, RoundCriterion, RoundUser}
import db.scalikejdbc.{Round, User}
import play.api.libs.json.Json
import scalikejdbc._
import services.distribution.{RoundDistributionHandler, RoundMembershipHandler, RoundRebalanceHandler}
import services.jobs.{JobJdbc, NewJob}
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.Image

/** [[RoundEditState.load]] on the database, without the Play app: the facts it reads and the locks they give, and the
  * rating type's lock per state. The examples that render a page or send a request stay in [[RoundEditStateLoadSpec]].
  */
class RoundEditStateLoadDbSpec extends ScopedDbSpec {

  /** The round form's state of `stored` for `viewer`, as its page loads it (the source's note as the viewer edits it). */
  private def loaded(viewer: User, stored: Round, contestId: Long): RoundEditState =
    RoundEditState.load(stored, Round.findByContest(contestId), criteriaEnabled = true,
      sourceNote = RoundSourcePreviewController.editsSource(viewer, stored))

  /** A source edit of the round that failed after saving its change: half applied. */
  private def halfAppliedJob(contestId: Long, roundId: Long): Long = DB.localTx { implicit s =>
    val state = """{"phase": "remove", "committed": true, "sourceVersion": 999999}"""
    val params =
      s"""{"roundId": $roundId, "previewJobId": 0, "action": "source_edit", "voted": "keep", "reason": "Why"}"""
    sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
          VALUES (${RoundMembershipHandler.Kind}, $contestId, 'round', $roundId, 'failed', $params, $state)"""
      .updateAndReturnGeneratedKey()
  }

  "load" should {

    "read a half-applied change, the job holding the round and a later round's half-applied change" in {
      val contest = TestData.insertContest("Wiki Loves Earth", 2026, "Nepal")
      val c = contest.getId
      val root = TestData.createAccount(User("Root", Unique.email("root"), None, Set(User.ROOT_ROLE), isRoot = true))
      val first = TestData.insertRound(Round(None, 1, Some("First"), c, active = true, status = Some(Round.Status.Active),
        excludeCoi = true))
      val later = TestData.insertRound(Round(None, 2, Some("Later"), c, active = true, status = Some(Round.Status.Active),
        previous = Some(first.getId.toString)))
      val ownChange = halfAppliedJob(c, first.getId)
      halfAppliedJob(c, later.getId)
      // a juror's add holding the first round's key, the round frozen by it
      val holding = JobJdbc.insert(
        NewJob(RoundRebalanceHandler.Kind, contestId = Some(c),
          subjectType = Some(RoundDistributionHandler.SubjectType), subjectId = first.id,
          dedupeKey = Some(RoundDistributionHandler.dedupeKey(first.getId)), params = Json.obj("add" -> 0),
          createdBy = root.id),
        owner = None)(AutoSession)
      DB.localTx { implicit s => Round.lock(Seq(first.getId)); Round.freeze(Seq(first.getId)) }
      val stored = Round.findById(first.getId).get
      val state = RoundEditState.load(stored, Round.findByContest(c), criteriaEnabled = true,
        sourceNote = RoundSourcePreviewController.editsSource(root, stored), jurorsFacts = true)
      (state.isNew must beFalse) and (state.reapply must beFalse) and (state.takenFrom must beTrue) and
        (state.halfApplied.map(_.id) must beSome(ownChange)) and (state.coiHeld must beSome(true)) and
        (state.excludeCoi must_== Locked(RoundEditState.CoiLockedKey)) and
        (state.sourceEdit.collect { case h: SourceEditState.HalfApplied => h.job.id } must beSome(ownChange)) and
        (state.filters must_== Locked(RoundEditState.FiltersLockedKey)) and
        // given out, taken by a later round, held by a job, half applied: the first reason, the later round (2026-12-04)
        (state.rates must_== Locked(RoundEditState.RatesLockedTakenKey, Seq("2"))) and
        (state.jurorsPerFile must_== Locked(RoundEditState.QuorumLockedKey)) and
        (state.hold.map(h => (h.job.id, h.open)) must beSome((holding, true))) and
        (state.scoreRule must_== Locked(RoundEditState.ScoreRuleLockedKey, Seq("1", "2"))) and
        // the later round: its own change half applied, no round taking its files
        (RoundEditState.load(Round.findById(later.getId).get, Round.findByContest(c), criteriaEnabled = true,
          sourceNote = false, jurorsFacts = true).scoreRule must_== Editable)
    }
  }

  "the rating's lock (RoundService.ratingChangeRefusal: until the first cast vote, the maintainer's decisions of 2026-12-01 and 2026-12-04)" should {

    "be the rule's reason per state, rows of rate 0 no votes, and on Jurors and voting for a round given out with none cast" in {
      val contest = TestData.insertContest("Wiki Loves Earth", 2026, "Nepal")
      val c = contest.getId
      val root = TestData.createAccount(User("Root", Unique.email("root"), None, Set(User.ROOT_ROLE), isRoot = true))
      val juror = TestData.createAccount(User("Juror", Unique.email("juror"), None, Set("jury"), contestId = Some(c)))
      val Seq(givenFile) = Unique.pageIds(1)
      TestData.insertImages(Seq(Image(givenFile, "File:Given.jpg", None, None, 1000, 800)))
      var number = 0L
      def round(distributing: Boolean, status: String): Round = {
        number += 1
        TestData.insertRound(Round(None, number, Some(s"R$number"), c, distributing = distributing, status = Some(status),
          active = status == Round.Status.Active))
      }
      def inReview() = round(distributing = true, Round.Status.Paused)
      def open() = round(distributing = false, Round.Status.Active)
      def stopped() = round(distributing = false, Round.Status.Paused)
      def withJob(r: Round): Round = {
        JobJdbc.insert(
          NewJob(RoundDistributionHandler.Kind, contestId = Some(c),
            subjectType = Some(RoundDistributionHandler.SubjectType), subjectId = r.id,
            dedupeKey = Some(RoundDistributionHandler.dedupeKey(r.getId)), params = Json.obj(), createdBy = root.id),
          owner = None)(AutoSession)
        r
      }
      // a vote row of `rate`: 0 is a task a distribution adds, no vote
      def withVote(r: Round, rate: Int = 0): Round = {
        TestData.insertVote(givenFile, rate, juror.getId, r.getId); r
      }
      def takenBy(r: Round): Long = {
        number += 1
        TestData.insertRound(Round(None, number, Some(s"R$number"), c, previous = Some(r.getId.toString)))
        number
      }
      // set aside, as a file deleted on Commons moves its votes
      def aside(r: Round): Round = {
        DB.localTx { implicit s =>
          val id = sql"SELECT id FROM vote WHERE round_id = ${r.getId}".map(_.long(1)).single().get
          sql"INSERT INTO vote_aside SELECT * FROM vote WHERE id = $id".update()
          sql"DELETE FROM vote WHERE id = $id".update(): Unit
        }
        r
      }
      // a rated round with two criteria, one marked on a vote whose own rate is still 0 (partly rated)
      def marked(r: Round): Round = {
        val Seq(a, b) = CriterionJdbc.all().take(2).map(_.id)
        withVote(r)
        DB.localTx { implicit s =>
          Round.updateRates(r.getId, Round.ratesById(5))
          RoundCriterion.insert(r.getId, Seq(a, b))
          val id = sql"SELECT id FROM vote WHERE round_id = ${r.getId}".map(_.long(1)).single().get
          sql"INSERT INTO criteria_rate (vote_id, criterion_id, rate) VALUES ($id, $a, 3)".update(): Unit
        }
        r
      }
      def frozen(r: Round): Round = {
        DB.localTx { implicit s => Round.lock(Seq(r.getId)); Round.freeze(Seq(r.getId)) }; r
      }
      def half(r: Round): Round = { halfAppliedJob(c, r.getId); r }
      def reason(r: Round, viewer: User = root) =
        loaded(viewer, Round.findById(r.getId).get, c).rates
      val elsewhere = SettingLock.Elsewhere(RoundEditState.RatesElsewhereKey)
      val voted = Locked(RoundEditState.RatesLockedVotedKey)
      val takenOpen = open()
      val takenNumber = takenBy(takenOpen)
      takenBy(takenOpen)
      val all = withVote(withJob(open()), rate = 1)
      takenBy(all)
      // in review, also with rows of rate 0 (a distribution that didn't finish: no votes); with a cast vote; a job
      (reason(inReview()) must_== Editable) and
        (reason(withVote(inReview())) must_== Editable) and
        (reason(withVote(inReview(), rate = 1)) must_== voted) and
        (reason(withJob(inReview())) must_== Locked(RoundEditState.RatesLockedJobKey)) and
        // given out, open with rows of rate 0 only, stopped with none cast: on Jurors and voting, not on this form
        (reason(withVote(open())) must_== elsewhere) and
        (reason(stopped()) must_== elsewhere) and
        // one cast vote; a criterion's mark only; a vote aside; a no (-1) is a cast vote too
        (reason(withVote(stopped(), rate = 1)) must_== voted) and
        (reason(marked(stopped())) must_== voted) and
        (reason(aside(withVote(stopped(), rate = 1))) must_== voted) and
        (reason(withVote(open(), rate = -1)) must_== voted) and
        // a job; a later round (the lowest number of two); half applied; frozen with no job of its own
        (reason(withJob(open())) must_== Locked(RoundEditState.RatesLockedJobKey)) and
        (reason(takenOpen) must_== Locked(RoundEditState.RatesLockedTakenKey, Seq(takenNumber.toString))) and
        (reason(half(stopped())) must_== Locked(RoundEditState.RatesLockedHalfAppliedKey)) and
        (reason(frozen(stopped())) must_== Locked(RoundEditState.RatesLockedFrozenKey)) and
        // the first that holds: a vote cast before a later round and a job
        (reason(all) must_== voted) and
        // being created (draft), no job: its files not found
        (reason(round(distributing = true, Round.Status.Draft)) must_== Locked(RoundEditState.RatesLockedSetupKey))
    }

    "tell an admin who judges the open round the rule's reason, as once it is stopped (the maintainer, 2026-12-10; was the own-votes reason)" in {
      val contest = TestData.insertContest("Wiki Loves Earth", 2026, "Nepal")
      val c = contest.getId
      val admin = TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = Some(c)))
      val Seq(givenFile) = Unique.pageIds(1)
      TestData.insertImages(Seq(Image(givenFile, "File:Given.jpg", None, None, 1000, 800)))
      val r = TestData.insertRound(
        Round(None, 1, Some("R1"), c, distributing = false, status = Some(Round.Status.Active), active = true))
      TestData.addRoundUsers(r, Seq(RoundUser(r.getId, admin.getId, "jury", active = true)))
      TestData.insertVote(givenFile, 1, admin.getId, r.getId)
      def reason() =
        loaded(admin, Round.findById(r.getId).get, c).rates
      val judging = reason()
      Round.setActiveOutcome(r.getId, active = false, admin.id)
      (judging must_== Locked(RoundEditState.RatesLockedVotedKey)) and
        (reason() must_== Locked(RoundEditState.RatesLockedVotedKey))
    }
  }
}
