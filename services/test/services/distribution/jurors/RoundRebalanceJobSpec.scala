package services
package distribution
package jurors

import db.scalikejdbc._
import play.api.libs.json.Json
import scalikejdbc._
import services.TestRoundServices
import services.jobs._
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.TestData.{addToContestCategory, newFiles}
import ua.org.wikimedia.wlx.jury.{ContestJury, CriteriaRate}

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable
import scala.util.Try

/** Adding a juror to a running or a stopped round (`round_rebalance`, docs/plans/2026-11-16-round-editing.md
  * §5, PR 1a): a round where every file goes to every juror. The job's steps, the pause and its
  * release in every path, the refusals in both directions, Retry after a failed step and Cancel. The examples with
  * another transaction at once (votes cast while it runs, another request's write or read inside a step, a schema
  * before V108) are [[RoundRebalanceJobLockSpec]]'s; each example here builds its own contest, round, jurors and files
  * and reads them by their ids, so its examples run at once. The hold's rules (a Start or Stop saved for the job's
  * end, a takeover, the round's key refusing a juror's Start or Stop and a round reading it) are
  * [[services.distribution.RoundHoldSpec]]'s.
  */
class RoundRebalanceJobSpec extends ScopedDbSpec with RoundRebalanceJobFixture {

  // ── the add ────────────────────────────────────────────────────────────────

  "adding a juror to a round of every file to every juror" should {

    "give them every file of the round, unrated, keep every vote and origin, and reopen the round" in {
      val (_, round, js, y, admin, file) = setUp(7)
      val r = round.getId
      TestData.rateVote(file(1), js.head.getId, r, 1)
      TestData.rateVote(file(2), js(1).getId, r, -1)
      val before = allVotes(r)
      val originsBefore = origins(r)
      implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 3))
      val job = queued(service.add(round, y.getId, admin, signature(round)))
      val done = JobJdbc.findById(job.id).get
      (done.status === JobStatus.Done) and
        (rows(r, y.getId) === (1 to 7).map(file(_) -> 0)) and
        (allVotes(r).filterNot(_._2 == y.getId) === before) and
        (origins(r) === originsBefore) and
        (RoundRebalanceHandler.filesGiven(done) === 7L) and
        (flags(r) === (true -> 0)) and
        (roundUser(r, y.getId) must beSome(true)) and
        (RoundImageInvariants.violations(r) must beEmpty) and
        (Round.isPaused(r) must beFalse)
    }

    "keep a rated round's stars and ✗ and a criteria round's partial votes, giving only unrated rows" in {
      val rated = {
        val (_, round, js, y, admin, file) = setUp(4, rates = Round.ratesById(5))
        val r = round.getId
        sql"UPDATE round SET worst_mark = TRUE WHERE id = $r".update()
        TestData.rateVote(file(1), js.head.getId, r, 4)
        TestData.rateVote(file(2), js.head.getId, r, -1)
        val before = allVotes(r)
        implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 2))
        queued(service.add(Round.findById(r).get, y.getId, admin, signature(round)))
        (rows(r, y.getId) === (1 to 4).map(file(_) -> 0)) and (allVotes(r).filterNot(_._2 == y.getId) === before) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }
      val criteria = {
        val (_, round, js, y, admin, file) = setUp(3, rates = Round.ratesById(10), criteria = Seq(1L, 2L))
        val r = round.getId
        val vote = VoteJdbc.findBy(file(1), js.head.getId, r).get
        CriteriaRate.updateRate(vote.getId, 1L, 7) must beTrue
        // the rates of the round's votes: the examples beside it rate votes of their own rounds
        def rates() = sql"""SELECT cr.vote_id, cr.criterion_id, cr.rate FROM criteria_rate cr
                              JOIN vote v ON v.id = cr.vote_id WHERE v.round_id = $r
                              ORDER BY cr.vote_id, cr.criterion_id"""
          .map(rs => (rs.long(1), rs.long(2), rs.int(3))).list()
        val ratesBefore = rates()
        implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 2))
        queued(service.add(round, y.getId, admin, signature(round)))
        (rows(r, y.getId) === (1 to 3).map(file(_) -> 0)) and (rates() === ratesBefore) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }
      rated and criteria
    }

    "leave out files deleted on Commons, and files whose votes are aside" in {
      val (_, round, _, y, admin, file) = setUp(5)
      val r = round.getId
      sql"UPDATE images SET deleted_at = NOW() WHERE page_id = ${file(2)}".update()
      implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 10))
      queued(service.add(round, y.getId, admin, signature(round)))
      rows(r, y.getId).map(_._1) === Seq(1, 3, 4, 5).map(file)
    }

  }

  "the job's failure, Retry and Cancel" should {

    "release the round on a failed step, and Retry gives the same result as an uninterrupted run" in {
      val (_, round, _, y, admin, file) = setUp(9)
      val r = round.getId
      val h = new TestRebalance(chunkRows = 2)
      h.failAtGive = Some(3)
      implicit val (service, scheduler) = `inline`(h)
      val job = queued(service.add(round, y.getId, admin, signature(round)))
      val failed = JobJdbc.findById(job.id).get
      val atFailure = (failed.status === JobStatus.Failed) and (flags(r) === (true -> 0)) and
        (rows(r, y.getId).size === 4) and (roundUser(r, y.getId) must beSome(true))
      val retried = scheduler.retry(job.id).toOption.get
      atFailure and (retried.status === JobStatus.Done) and (rows(r, y.getId) === (1 to 9).map(file(_) -> 0)) and
        (flags(r) === (true -> 0)) and (RoundRebalanceHandler.filesGiven(retried) === 9L) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "release the round when a freeze by another job comes between steps, failing the next step" in {
      val (_, round, _, y, admin, _) = setUp(6)
      val r = round.getId
      val h = new TestRebalance(chunkRows = 2)
      h.afterGive = Some(1 -> (() => DB.localTx { s => Round.freeze(Seq(r))(s) }))
      implicit val (service, _) = `inline`(h)
      val job = queued(service.add(round, y.getId, admin, signature(round)))
      val failed = JobJdbc.findById(job.id).get
      val result = (failed.status === JobStatus.Failed) and
        (failed.failure.map(_.key) must beSome(RoundRebalanceHandler.FrozenKey)) and
        (flags(r)._2 === 1) // the other freeze only
      DB.localTx { s => Round.release(Seq(r), close = false)(s) }
      result and (flags(r) === (true -> 0))
    }

    "release the round on Cancel; the juror stays started with the files given, isn't added again, and Stop then a fair share gives the rest" in {
      val (_, round, _, y, admin, file) = setUp(6)
      val r = round.getId
      val h = new TestRebalance(chunkRows = 2)
      h.failAtGive = Some(2)
      implicit val (service, scheduler) = `inline`(h)
      val job = queued(service.add(round, y.getId, admin, signature(round)))
      scheduler.cancel(job.id)
      val cancelled = JobJdbc.findById(job.id).get
      (cancelled.status === JobStatus.Cancelled) and (flags(r) === (true -> 0)) and
        (roundUser(r, y.getId) must beSome(true)) and (rows(r, y.getId).size === 2) and {
          // added again, already active: refused, no job
          val refused = refusedKey(service.add(Round.findById(r).get, y.getId, admin, signature(Round.findById(r).get)))
          (refused must beSome(RoundRebalanceHandler.AlreadyJurorKey)) and (rebalanceJobs(
            round.contestId).size === 1) and
            (rows(r, y.getId).size === 2)
        } and (RoundRebalanceService.setJurorActive(r, y.getId, active = false) must beTrue) and {
          // paused, then "Resume and give a fair share…": the rest only
          val again =
            queued(service.add(Round.findById(r).get, y.getId, admin, signature(Round.findById(r).get), restart = true))
          (JobJdbc.findById(again.id).map(_.status) must beSome(JobStatus.Done)) and
            (rows(r, y.getId) === (1 to 6).map(file(_) -> 0)) and (roundUser(r, y.getId) must beSome(true)) and
            (RoundImageInvariants.violations(r) must beEmpty)
        }
    }

    "stop again on Cancel a juror the job gave nothing, as they were before" in {
      val (_, round, _, y, admin, _) = setUp(6)
      val r = round.getId
      val h = new TestRebalance(chunkRows = 2)
      h.failAtGive = Some(1)
      implicit val (service, scheduler) = `inline`(h)
      val job = queued(service.add(round, y.getId, admin, signature(round)))
      val failed = (roundUser(r, y.getId) must beSome(true)) and (rows(r, y.getId) must beEmpty)
      scheduler.cancel(job.id)
      failed and (roundUser(r, y.getId) must beSome(false)) and (flags(r) === (true -> 0))
    }

    "start again on Retry a juror stopped by hand while the job was failed" in {
      val (_, round, _, y, admin, _) = setUp(6)
      val r = round.getId
      val h = new TestRebalance(chunkRows = 2)
      h.failAtGive = Some(2)
      implicit val (service, scheduler) = `inline`(h)
      val job = queued(service.add(round, y.getId, admin, signature(round)))
      RoundRebalanceService.setJurorActive(r, y.getId, active = false) must beTrue
      val retried = scheduler.retry(job.id).toOption.get
      (retried.status === JobStatus.Done) and (roundUser(r, y.getId) must beSome(true)) and
        (rows(r, y.getId).size === 6) and
        // the state before is the first stop's: no row
        ((retried.state \ "jurorWasActive").toOption must beNone)
    }

    "rebaseline its count check on Retry by what changed while it was failed" in {
      val (_, round, _, y, admin, file) = setUp(6)
      val r = round.getId
      val h = new TestRebalance(chunkRows = 2)
      h.failAtGive = Some(2)
      implicit val (service, scheduler) = `inline`(h)
      val job = queued(service.add(round, y.getId, admin, signature(round)))
      // one of the juror's given rows gone meanwhile (by hand: a move aside keeps the count)
      sql"DELETE FROM vote WHERE round_id = $r AND jury_id = ${y.getId} AND page_id = ${file(1)}".update()
      val retried = scheduler.retry(job.id).toOption.get
      (retried.status === JobStatus.Done) and (rows(r, y.getId).map(_._1) === (2 to 6).map(file))
    }

    "keep started on Cancel a juror given files before a failed count check and its Retry" in {
      val (_, round, _, y, admin, file) = setUp(4)
      val r = round.getId
      val h = new TestRebalance(chunkRows = 10)
      h.afterGive = Some(1 -> (() =>
        sql"DELETE FROM vote WHERE round_id = $r AND jury_id = ${y.getId} AND page_id = ${file(4)}"
          .update(): Unit))
      implicit val (service, _) = `inline`(h)
      val job = queued(service.add(round, y.getId, admin, signature(round)))
      // Retry queued (a scheduler that doesn't run it: no step commits), then Cancel
      val idle = new JobScheduler(Seq(h), JobScheduler.Settings())
      val requeued = idle.retry(job.id)
      val cancelled = idle.cancel(job.id)
      (JobJdbc.findById(job.id).flatMap(_.failure).isEmpty must beTrue) and (requeued must beRight) and
        (cancelled.map(_.status) must beSome(JobStatus.Cancelled)) and
        (RoundRebalanceHandler.filesGiven(cancelled.get) === 0L) and
        (roundUser(r, y.getId) must beSome(true)) and (rows(r, y.getId).size === 3) and (flags(r) === (true -> 0))
    }

    "fail its count check if the juror's rows don't add up, releasing the round; Retry gives again" in {
      val (_, round, _, y, admin, file) = setUp(4)
      val r = round.getId
      val h = new TestRebalance(chunkRows = 10)
      // a row of the new juror's deleted behind the job's back, after its give
      h.afterGive = Some(1 -> (() =>
        sql"DELETE FROM vote WHERE round_id = $r AND jury_id = ${y.getId} AND page_id = ${file(4)}"
          .update(): Unit))
      implicit val (service, scheduler) = `inline`(h)
      val job = queued(service.add(round, y.getId, admin, signature(round)))
      val failed = JobJdbc.findById(job.id).get
      val atFailure =
        (failed.failure.map(_.key) must beSome(RoundRebalanceHandler.VerifyKey)) and (flags(r) === (true -> 0))
      val retried = scheduler.retry(job.id).toOption.get
      atFailure and (retried.status === JobStatus.Done) and (rows(r, y.getId).map(_._1) === (1 to 4).map(file))
    }
  }

  "the refusals" should {

    "refuse a round being set up, a retired contest's, a legacy round, one frozen by another job, one with a job, nothing queued" in {
      val (contest, round, js, y, admin, file) = setUp(3)
      val r = round.getId
      implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 10))
      // being created (or its creation failed or was cancelled): its jurors are chosen in its setup
      sql"UPDATE round SET distributing = 1, active = 0, status = 'draft' WHERE id = $r".update()
      val settingUp = Round.findById(r).get
      val settingUpKey = refusedKey(service.add(settingUp, y.getId, admin, signature(round)))
      val settingUpPage = service.preview(settingUp, y.getId).refusal.map(_.key)
      sql"UPDATE round SET distributing = 0, active = 1, status = 'active' WHERE id = $r".update()
      // a retired contest's stopped round (root reaches it; its admins don't)
      TestData.setRoundActive(r, active = false)
      sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = ${contest.getId}".update()
      val retiredKey = refusedKey(service.add(Round.findById(r).get, y.getId, admin, signature(round)))
      val retiredPage = service.preview(Round.findById(r).get, y.getId).refusal.map(_.key)
      sql"UPDATE contest_jury SET retired_at = NULL WHERE id = ${contest.getId}".update()
      TestData.setRoundActive(r, active = true)
      DB.localTx { s => Round.freeze(Seq(r))(s) }
      val frozenKey = refusedKey(service.add(Round.findById(r).get, y.getId, admin, signature(round)))
      DB.localTx { s => Round.release(Seq(r), close = false)(s) }
      // a legacy round: votes, no round_user rows
      val legacy = TestData.insertRound(Round(None, 2, Some("Legacy"), contest.getId, active = true))
      TestData.insertVote(file(1), 0, js.head.getId, legacy.getId)
      val legacyKey = refusedKey(service.add(legacy, y.getId, admin, "|"))
      // another job holds the round's key: a queued distribution
      JobJdbc.insert(
        NewJob(RoundDistributionHandler.Kind, Some(contest.getId), Some("round"), Some(r),
          Some(RoundDistributionHandler.dedupeKey(r))),
        owner = None)(AutoSession)
      val busy = service.add(Round.findById(r).get, y.getId, admin, signature(round))
      (settingUpKey must beSome(RoundRebalanceHandler.SettingUpKey)) and
        (settingUpPage must beSome(RoundRebalanceHandler.SettingUpKey)) and
        (retiredKey must beSome(RoundRebalanceHandler.RetiredKey)) and
        (retiredPage must beSome(RoundRebalanceHandler.RetiredKey)) and
        (frozenKey must beSome(RoundRebalanceHandler.FrozenKey)) and
        (legacyKey must beSome(RoundRebalanceHandler.LegacyKey)) and
        (busy must beAnInstanceOf[RoundRebalanceService.Busy]) and
        (rebalanceJobs(round.contestId) must beEmpty) and (roundUser(r, y.getId) must beNone) and (flags(
          r) === (true -> 0))
    }

    "refuse a juror of another contest, not a juror, an inactive member or unknown" in {
      val (_, round, js, y, admin, _) = setUp(3)
      val r = round.getId
      implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 10))
      val other = {
        implicit val c: ContestJury = newContest()
        createUsers("jury", 300).head
      }
      val organizer = {
        implicit val c: ContestJury = ContestJuryJdbc.findById(round.contestId).get; createUsers("organizer", 301).head
      }
      sql"UPDATE user_contest SET role = 'no' WHERE user_id = ${y.getId}".update()
      val keys = Seq(other.getId, organizer.getId, y.getId, 99999L)
        .map(id => refusedKey(service.add(round, id, admin, signature(round))))
      (keys === Seq.fill(4)(Some(RoundRebalanceHandler.NotJurorKey))) and (rebalanceJobs(round.contestId) must beEmpty)
    }

    "refuse an active juror of the round on the page and the POST, writing nothing; a stopped one is offered" in {
      val (_, round, js, _, admin, _) = setUp(3)
      val r = round.getId
      val juror = js.head
      implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 10))
      val rowsBefore = rows(r, juror.getId)
      val preview = service.preview(round, juror.getId)
      val outcome = service.add(round, juror.getId, admin, signature(round))
      val jury = service.jury(round)
      TestData.setRoundUserActive(r, js(1).getId, active = false)
      val stopped = service.preview(Round.findById(r).get, js(1).getId)
      // a stopped juror sent without the restart page (the select tampered with): refused, nothing written
      val noRestart = service.add(Round.findById(r).get, js(1).getId, admin, signature(round))
      val juryAfter = service.jury(Round.findById(r).get)
      (preview.refusal.map(_.key) must beSome(RoundRebalanceHandler.AlreadyJurorKey)) and (preview.files === 0L) and
        (refusedKey(outcome) must beSome(RoundRebalanceHandler.AlreadyJurorKey)) and
        (outcome must beLike { case RoundRebalanceService.Refused(e) =>
          e.args === Seq(juror.fullname, round.number.toString)
        }) and
        (rebalanceJobs(round.contestId) must beEmpty) and (roundUser(r, juror.getId) must beSome(true)) and
        (rows(r, juror.getId) === rowsBefore) and (flags(r) === (true -> 0)) and
        (jury.candidates.map(_.getId) must not(contain(juror.getId))) and
        (stopped.refusal must beNone) and (stopped.restart must beTrue) and
        (noRestart must beLike { case RoundRebalanceService.Refused(e) =>
          e.args === Seq(js(1).fullname, round.number.toString) and (e.key === RoundRebalanceHandler.StoppedJurorKey)
        }) and
        (rebalanceJobs(round.contestId) must beEmpty) and (roundUser(r, js(1).getId) must beSome(false)) and
        (juryAfter.candidates.map(_.getId) must not(contain(js(1).getId)))
    }

    "show the page again if the jury changed since it was shown" in {
      val (_, round, js, y, admin, _) = setUp(3)
      implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 10))
      val shown = signature(round)
      TestData.setRoundUserActive(round.getId, js.head.getId, active = false)
      (service.add(round, y.getId, admin,
        shown) === RoundRebalanceService.JuryChanged) and (rebalanceJobs(round.contestId) must beEmpty)
    }

    "refuse an active juror who lacks files (stopped while new files were distributed); stopped, a fair share gives only those" in {
      val (contest, round, js, _, admin, file) = setUp(4)
      val r = round.getId
      val late = js.head
      RoundRebalanceService.setJurorActive(r, late.getId, active = false) must beTrue
      val more = newFiles(2)(i => s"12-345-${4 + i}")
      addToContestCategory(contest.getId, more)
      roundService.distributeNewImages(r)
      RoundRebalanceService.setJurorActive(r, late.getId, active = true) must beTrue
      TestData.rateVote(file(1), late.getId, r, 1)
      implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 10))
      val fresh = Round.findById(r).get
      val activePreview = service.preview(fresh, late.getId)
      val activeAdd = refusedKey(service.add(fresh, late.getId, admin, signature(fresh)))
      val rowsActive = rows(r, late.getId)
      RoundRebalanceService.setJurorActive(r, late.getId, active = false) must beTrue
      val preview = service.preview(fresh, late.getId)
      val job = queued(service.add(fresh, late.getId, admin, signature(fresh), restart = true))
      (activePreview.refusal.map(_.key) must beSome(RoundRebalanceHandler.AlreadyJurorKey)) and
        (activePreview.files === 0L) and (activeAdd must beSome(RoundRebalanceHandler.AlreadyJurorKey)) and
        (rowsActive === (1 to 4).map(file).zip(Seq(1, 0, 0, 0))) and (rebalanceJobs(round.contestId).size === 1) and
        (preview.restart must beTrue) and (preview.files === 2L) and
        (RoundRebalanceHandler.filesGiven(JobJdbc.findById(job.id).get) === 2L) and
        (rows(r, late.getId) === ((1 to 4).map(file) ++ more.map(_.pageId)).zip(Seq(1, 0, 0, 0, 0, 0))) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "refuse a next round's distribution Retry, and its resume by Distribute new files, while a previous round is rebalanced" in {
      val (contest, round, js, y, admin, _) = setUp(3)
      val r = round.getId
      // the next round, its distribution failed (its freeze of round r released)
      val next = TestData.insertRound(Round(None, 2, Some("Next"), contest.getId, distribution = 0, active = false,
        previous = Some(r.toString), distributing = true))
      TestData.addRoundUsers(next, js.map(j => RoundUser(next.getId, j.getId, "jury", active = true)))
      val failedId = JobJdbc.insert(
        NewJob(RoundDistributionHandler.Kind, Some(contest.getId), Some("round"), next.id,
          Some(RoundDistributionHandler.dedupeKey(next.getId)),
          params = Json.obj("roundId" -> next.getId,
            "completingCreation" -> true),
          state = Json.obj("phase" -> "distribute")),
        owner = None)
      sql"UPDATE job SET status = 'failed' WHERE id = $failedId".update()
      // a juror being added to round r: queued, holding its key
      val idle = new JobScheduler(Seq(new TestRebalance(10)), JobScheduler.Settings())
      val rebalance = new RoundRebalanceService(idle)
      queued(rebalance.add(round, y.getId, admin, rebalance.preview(round, 0L).signature))
      val distributions = TestRoundServices.inlineScheduler(TestRoundServices.handler())
      val retry = distributions.retry(failedId)
      val resume = Try(roundService.distributeNewFiles(next.getId))
      (retry must beLeft(
        JobScheduler.RetryRefused(RoundDistributionHandler.PreviousRebalancing, round.number.toString))) and
        (JobJdbc.findById(failedId).map(_.status) must beSome(JobStatus.Failed)) and
        (resume.failed.toOption.collect { case e: RoundDistributionHandler.ExcludeRoundsRefused => e.refusal.key }
          must beSome(RoundDistributionHandler.PreviousRebalancing)) and
        (flags(r)._2 === 0)
    }

    "not retry a failed rebalance by Distribute new files" in {
      val (_, round, _, y, admin, _) = setUp(4)
      val r = round.getId
      val h = new TestRebalance(chunkRows = 2)
      h.failAtGive = Some(1)
      implicit val (service, _) = `inline`(h)
      val job = queued(service.add(round, y.getId, admin, signature(round)))
      val start = roundService.distributeNewFiles(r)
      (JobJdbc.findById(job.id).map(_.status) must beSome(JobStatus.Failed)) and
        (start.job.kind === RoundDistributionHandler.Kind) and (start.job.id !== job.id)
    }
  }

  "a round left frozen with no job" should {

    "be flagged, and root's Release reopen it, taking it off a failed job's state" in {
      val (contest, round, _, _, _, _) = setUp(2)
      val r = round.getId
      DB.localTx { s => Round.freeze(Seq(r))(s) }
      // a failed job whose cleanup didn't run: still lists the round
      val failedId = JobJdbc.insert(
        NewJob(RoundRebalanceHandler.Kind, Some(contest.getId), Some("round"), Some(r), None,
          params = Json.obj("roundId" -> r, "add" -> 1), state = Json.obj("frozen" -> Seq(r))),
        owner = None)(AutoSession)
      sql"UPDATE job SET status = 'failed' WHERE id = $failedId".update()
      val flagged = RoundFreezes.leftFrozen(Round.findByContest(contest.getId))
      // every round left frozen: the examples beside it may leave theirs, so only this round's entry is read
      val all = RoundFreezes.allLeftFrozen()
      val released = RoundFreezes.release(r)
      (flagged === Map(r -> 1)) and (all.get(r) must beSome(1)) and (released === 1) and (flags(r) === (true -> 0)) and
        ((JobJdbc.findById(failedId).get.state \ "frozen").as[Seq[Long]] must beEmpty) and
        (RoundFreezes.release(r) === 0) and (RoundFreezes.leftFrozen(Round.findByContest(contest.getId)) must beEmpty)
    }

    "not be flagged while a job holds it" in {
      val (contest, round, _, y, admin, _) = setUp(2)
      val r = round.getId
      val idle = new JobScheduler(Seq(new TestRebalance(10)), JobScheduler.Settings())
      val service = new RoundRebalanceService(idle)
      val job = queued(service.add(round, y.getId, admin, service.preview(round, 0L).signature))
      // as its "stop" step leaves it
      DB.localTx { s => Round.freeze(Seq(r))(s) }
      sql"UPDATE job SET state = ${Json.stringify(Json.obj("frozen" -> Seq(r)))} WHERE id = ${job.id}".update()
      (RoundFreezes.leftFrozen(Round.findByContest(contest.getId)) must beEmpty) and (RoundFreezes.release(r) === 0) and
        (Round.isPaused(r) must beTrue)
    }
  }

  // ── PR 1b: N > 0, the donors' unrated files ────────────────────────────────

  "the water-filling quotas" should {

    "split equal work equally, sum exactly to what the new juror gets, and give nothing to one who has as much" in {
      val equal = RoundRebalanceHandler.quotas(0, Seq(1L -> 100L, 2L -> 100L, 3L -> 100L, 4L -> 100L))
      val uneven = RoundRebalanceHandler.quotas(0, Seq(1L -> 10L, 2L -> 7L, 3L -> 3L))
      val plan = RoundRebalanceHandler.quotas(0, Seq(1L -> 1930L, 2L -> 1910L, 3L -> 1820L, 4L -> 1780L, 5L -> 1680L))
      val withOwn = RoundRebalanceHandler.quotas(5, Seq(1L -> 11L, 2L -> 11L))
      (equal === Map(1L -> 20L, 2L -> 20L, 3L -> 20L, 4L -> 20L)) and
        // 3 doesn't give (below the level); 10 and 7 end at 6 and 6, the new juror at 5
        (uneven === Map(1L -> 4L, 2L -> 1L)) and
        // the plan's example: 9,120 unrated files over 5 jurors, 1,520 for the new juror: from A 410, B 390, ...
        (plan === Map(1L -> 410L, 2L -> 390L, 3L -> 300L, 4L -> 260L, 5L -> 160L)) and
        (withOwn.values.sum === 9L - 5L) and
        (RoundRebalanceHandler.quotas(50, Seq(1L -> 40L, 2L -> 50L)) must beEmpty) and
        (RoundRebalanceHandler.quotas(0, Nil) must beEmpty)
    }
  }

  "adding a juror to a round of N jurors per file" should {

    "take the donors' unrated files to an even level, every file keeping its N rows, rated votes staying" in {
      Seq(1, 2, 3).map { perFile =>
        val (round, js, y, admin, _) = setUpN(24, perFile, jurors = 4)
        val r = round.getId
        // some rated votes, which never move
        val rated =
          js.flatMap(j => rows(r, j.getId).take(2).map { case (p, _) => TestData.rateVote(p, j.getId, r, 1); (p, j.getId) })
        val pagesBefore = perPage(r)
        val originsBefore = origins(r)
        val unratedBefore = unrated(r, js.map(_.getId))
        val expected = RoundRebalanceHandler.quotas(0, unratedBefore.toSeq).values.sum
        implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 5))
        val job = queued(service.add(round, y.getId, admin, signature(round), js.map(_.getId)))
        val done = JobJdbc.findById(job.id).get
        val after = unrated(r, js.map(_.getId) :+ y.getId)
        val levels = js.map(j => after.getOrElse(j.getId, 0L)) :+ after.getOrElse(y.getId, 0L)
        (done.status === JobStatus.Done) and (RoundRebalanceHandler.filesGiven(done) === expected) and
          (rows(r, y.getId).size.toLong === expected) and (rows(r, y.getId).forall(_._2 == 0) must beTrue) and
          (perPage(r) === pagesBefore) and pairsUnique(r) and (origins(r) === originsBefore) and
          (rated.forall { case (p, j) => VoteJdbc.findBy(p, j, r).exists(_.rate == 1) } must beTrue) and
          (levels.max - levels.min must be_<=(1L)) and
          (flags(r) === (true -> 0)) and (RoundImageInvariants.violations(r) must beEmpty)
      }.reduce(_ and _)
    }

    "take from ticked donors only; a ticked stopped donor gives and stays stopped" in {
      val (round, js, y, admin, _) = setUpN(30, 1, jurors = 3)
      val r = round.getId
      val Seq(a, b, c) = js
      TestData.setRoundUserActive(r, c.getId, active = false)
      val before = unrated(r, js.map(_.getId))
      implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 100))
      // b unticked; a active and c stopped ticked
      queued(service.add(round, y.getId, admin, signature(round), Seq(a.getId, c.getId)))
      val after = unrated(r, js.map(_.getId))
      (after(b.getId) === before(b.getId)) and (after(a.getId) must be_<(before(a.getId))) and
        (after(c.getId) must be_<(before(c.getId))) and (roundUser(r, c.getId) must beSome(false)) and
        (roundUser(r, y.getId) must beSome(true)) and (RoundImageInvariants.violations(r) must beEmpty)
    }

    "never move a rated round's ✗ or a criteria round's partly rated vote" in {
      val worst = {
        val (round, js, y, admin, _) = setUpN(8, 1, jurors = 2, rates = Round.ratesById(5))
        val r = round.getId
        sql"UPDATE round SET worst_mark = TRUE WHERE id = $r".update()
        val xs = js.map(j => { val p = rows(r, j.getId).last._1; TestData.rateVote(p, j.getId, r, -1); (p, j.getId) })
        implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 100))
        queued(service.add(Round.findById(r).get, y.getId, admin, signature(round), js.map(_.getId)))
        (xs.forall { case (p, j) => VoteJdbc.findBy(p, j, r).exists(_.rate == -1) } must beTrue) and
          (rows(r, y.getId).map(_._1).toSet.intersect(xs.map(_._1).toSet) must beEmpty)
      }
      val criteria = {
        val (round, js, y, admin, _) = setUpN(8, 1, jurors = 2, rates = Round.ratesById(10), criteria = Seq(1L, 2L))
        val r = round.getId
        // each juror's last file (the first a move would take) partly rated: one criterion only
        val partial = js.map { j =>
          val p = rows(r, j.getId).last._1
          CriteriaRate.updateRate(VoteJdbc.findBy(p, j.getId, r).get.getId, 1L, 6) must beTrue
          (p, j.getId)
        }
        implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 100))
        queued(service.add(round, y.getId, admin, signature(round), js.map(_.getId)))
        (partial.forall { case (p, j) => VoteJdbc.findBy(p, j, r).isDefined } must beTrue) and
          (rows(r, y.getId).map(_._1).toSet.intersect(partial.map(_._1).toSet) must beEmpty) and
          (rows(r, y.getId).size === 2) and (RoundImageInvariants.violations(r) must beEmpty)
      }
      worst and criteria
    }

    "roll a step back when a file's rows change in it; Retry gives the same result as an uninterrupted run" in {
      val (round, js, y, admin, _) = setUpN(20, 1, jurors = 2)
      val r = round.getId
      val quota = RoundRebalanceHandler.quotas(0, unrated(r, js.map(_.getId)).toSeq)
      val h: TestRebalance = new TestRebalance(chunkRows = 3) {
        val moves = new AtomicInteger()
        override protected def afterMove(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Unit =
          // the second move: another juror's row of one of its files, written in the step
          if (moves.incrementAndGet() == 2)
            sql"INSERT INTO vote (page_id, rate, jury_id, round_id) VALUES (${pageIds.head}, 0, ${admin.getId}, $roundId)".update()(
              session)
      }
      implicit val (service, scheduler) = `inline`(h)
      val job = queued(service.add(round, y.getId, admin, signature(round), js.map(_.getId)))
      val failed = JobJdbc.findById(job.id).get
      val atFailure = (failed.status === JobStatus.Failed) and (rows(r, y.getId).size === 3) and
        (VoteJdbc.byRound(r).count(_.juryId == admin.getId) === 0) and (flags(r) === (true -> 0))
      val retried = scheduler.retry(job.id).toOption.get
      atFailure and (retried.status === JobStatus.Done) and (rows(r, y.getId).size.toLong === quota.values.sum) and
        (perPage(r).values.forall(_ == 1) must beTrue) and (RoundImageInvariants.violations(r) must beEmpty) and
        (flags(r) === (true -> 0))
    }

    "start a stopped juror again with a fair share, their own unrated files counted" in {
      val (round, js, y, admin, _) = setUpN(30, 1, jurors = 3)
      val r = round.getId
      val stopped = js.head
      // the stopped juror rated 6 of their 10 files before being stopped
      rows(r, stopped.getId).take(6).foreach { case (p, _) => TestData.rateVote(p, stopped.getId, r, 1) }
      TestData.setRoundUserActive(r, stopped.getId, active = false)
      val others = js.tail.map(_.getId)
      implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 100))
      val preview = service.preview(Round.findById(r).get, stopped.getId)
      val before = unrated(r, js.map(_.getId))
      queued(service.add(round, stopped.getId, admin, signature(round), others, restart = true))
      val after = unrated(r, js.map(_.getId))
      (preview.restart must beTrue) and (preview.donors === others) and (preview.refusal must beNone) and
        (roundUser(r, stopped.getId) must beSome(true)) and
        (after(stopped.getId) must be_>(before(stopped.getId))) and
        (after.values.max - after.values.min must be_<=(1L)) and (RoundImageInvariants.violations(r) must beEmpty)
    }

    "refuse a ticked donor who isn't a juror of the round" in {
      val (round, js, y, admin, _) = setUpN(6, 1, jurors = 2)
      implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 100))
      (refusedKey(service.add(round, y.getId, admin, signature(round), Seq(js.head.getId, admin.getId))) must
        beSome(RoundRebalanceHandler.DonorKey)) and (rebalanceJobs(round.contestId) must beEmpty)
    }

  }

  // ── PR 1b, after review ───────────────────────────────────────────────────

  "adding a juror to a round of N jurors per file, after review" should {

    "on Cancel keep a juror given files started, and stop one given nothing" in {
      val `given` = {
        val (round, js, y, admin, _) = setUpN(20, 1, jurors = 2)
        val r = round.getId
        val h = new MoveHooks(chunkRows = 2)
        h.failAt = Some(2)
        implicit val (service, scheduler) = `inline`(h)
        val job = queued(service.add(round, y.getId, admin, signature(round), js.map(_.getId)))
        scheduler.cancel(job.id)
        (rows(r, y.getId).size === 2) and (roundUser(r, y.getId) must beSome(true)) and (flags(r) === (true -> 0)) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }
      val nothing = {
        val (round, js, y, admin, _) = setUpN(20, 1, jurors = 2)
        val r = round.getId
        val h = new MoveHooks(chunkRows = 2)
        h.failAt = Some(1)
        implicit val (service, scheduler) = `inline`(h)
        val job = queued(service.add(round, y.getId, admin, signature(round), js.map(_.getId)))
        scheduler.cancel(job.id)
        (rows(r, y.getId) must beEmpty) and (roundUser(r, y.getId) must beSome(false)) and (flags(r) === (true -> 0))
      }
      (`given` and nothing)
    }

    "keep started on Cancel a juror given files before a failed count check and its Retry" in {
      val (round, js, y, admin, _) = setUpN(20, 1, jurors = 2)
      val r = round.getId
      val h: MoveHooks = new MoveHooks(chunkRows = 100) {
        @volatile var deleteAfter = true
        override def step(job: Job, ctx: StepContext): StepResult = {
          val before = moves.get
          val result = super.step(job, ctx)
          // after the move's commit: one of the juror's rows gone behind its back (the count check fails)
          if (moves.get > before && deleteAfter) {
            deleteAfter = false
            ctx.afterCommit(sql"DELETE FROM vote WHERE round_id = $r AND jury_id = ${y.getId} LIMIT 1".update(): Unit)
          }
          result
        }
      }
      implicit val (service, _) = `inline`(h)
      val job = queued(service.add(round, y.getId, admin, signature(round), js.map(_.getId)))
      val failed = JobJdbc.findById(job.id).get
      // Retry queued (no step commits), then Cancel
      val idle = new JobScheduler(Seq(h), JobScheduler.Settings())
      val requeued = idle.retry(job.id)
      val cancelled = idle.cancel(job.id)
      (failed.failure.map(_.key) must beSome(RoundRebalanceHandler.VerifyKey)) and (requeued must beRight) and
        (cancelled.map(_.status) must beSome(JobStatus.Cancelled)) and
        (RoundRebalanceHandler.filesGiven(cancelled.get) === 0L) and
        (roundUser(r, y.getId) must beSome(true)) and (rows(r, y.getId) must not(beEmpty)) and (flags(r) === (true -> 0))
    }

    "refuse an active juror; stopped, a fair share counts their own unrated files" in {
      val (round, js, _, admin, _) = setUpN(30, 1, jurors = 3)
      val r = round.getId
      val Seq(a, b, c) = js
      // a has rated 6 of their 10: 4 unrated against 10 and 10
      rows(r, a.getId).take(6).foreach { case (p, _) => TestData.rateVote(p, a.getId, r, 1) }
      implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 100))
      val activePreview = service.preview(round, a.getId)
      val activeAdd = refusedKey(service.add(round, a.getId, admin, signature(round), Seq(b.getId, c.getId)))
      val before = unrated(r, js.map(_.getId))
      RoundRebalanceService.setJurorActive(r, a.getId, active = false) must beTrue
      val preview = service.preview(round, a.getId, Some(Seq(b.getId, c.getId)))
      queued(service.add(round, a.getId, admin, signature(round), Seq(b.getId, c.getId), restart = true))
      val after = unrated(r, js.map(_.getId))
      (activePreview.refusal.map(_.key) must beSome(RoundRebalanceHandler.AlreadyJurorKey)) and
        (activeAdd must beSome(RoundRebalanceHandler.AlreadyJurorKey)) and
        (before === Map(a.getId -> 4L, b.getId -> 10L, c.getId -> 10L)) and
        (preview.restart must beTrue) and (preview.files === 4L) and
        (after === Map(a.getId -> 8L, b.getId -> 8L, c.getId -> 8L)) and
        (roundUser(r, a.getId) must beSome(true)) and (RoundImageInvariants.violations(r) must beEmpty)
    }

    "not count or move a donor's rows of files deleted on Commons or that the receiver holds" in {
      val (round, js, y, admin, _) = setUpN(12, 2, jurors = 3)
      val r = round.getId
      val Seq(a, _, _) = js
      // a paused juror of the round holding 3 files (the receiver), resumed with a share
      RoundRebalanceService.setJurorActive(r, a.getId, active = false) must beTrue
      val held = rows(r, a.getId).map(_._1).toSet
      val others = js.tail.map(_.getId)
      val deleted = rows(r, others.head).map(_._1).find(p => !held(p)).get
      sql"UPDATE images SET deleted_at = NOW() WHERE page_id = $deleted".update()
      val counted = RoundRebalanceHandler.unratedCounts(r, others, receiver = Some(a.getId))
      val plain = RoundRebalanceHandler.unratedCounts(r, others)
      val before = others.map(o => o -> rows(r, o)).toMap
      implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 100))
      queued(service.add(Round.findById(r).get, a.getId, admin, signature(round), others, restart = true))
      val got = rows(r, a.getId).map(_._1).toSet -- held
      // the deleted file's rows count nowhere; the rows of files a holds don't count for a
      (plain(others.head) === before(others.head).size.toLong - 1) and
        others.map(o => counted(o) === plain(o) - before(o).count(p => held(p._1)).toLong).reduce(_ and _) and
        (got.contains(deleted) must beFalse) and (perPage(r).values.forall(_ == 2) must beTrue) and pairsUnique(r) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "rebaseline a donor's count on Retry by what changed while it was failed" in {
      val (round, js, y, admin, _) = setUpN(20, 1, jurors = 2)
      val r = round.getId
      val h = new MoveHooks(chunkRows = 2)
      h.failAt = Some(2)
      implicit val (service, scheduler) = `inline`(h)
      val job = queued(service.add(round, y.getId, admin, signature(round), js.map(_.getId)))
      // a rated row of a donor's gone meanwhile (by hand: a move aside keeps the count)
      val (page, _) = rows(r, js.head.getId).head
      TestData.rateVote(page, js.head.getId, r, 1)
      sql"DELETE FROM vote WHERE round_id = $r AND jury_id = ${js.head.getId} AND page_id = $page".update()
      val retried = scheduler.retry(job.id).toOption.get
      (retried.status === JobStatus.Done) and (flags(r) === (true -> 0))
    }

  }

  // ── an add's share: the files waiting for a juror first (the maintainer's decision of 2026-11-17) ──

  /** One vote row deleted from each of `pages` (the last assigned), the files' rows synced: they wait
    * for a juror (fewer rows than N).
    */
  private def makeWaiting(r: Long, pages: Seq[Long]): Unit = DB.localTx { implicit s =>
    RoundWrites.lock(Seq(r))
    pages.foreach(p => sql"DELETE FROM vote WHERE round_id = $r AND page_id = $p ORDER BY id DESC LIMIT 1".update())
    RoundImageJdbc.syncPairs(pages.map(r -> _))
  }

  private def waitingNow(r: Long): Long = RoundReassign.waitingCount(Round.findById(r).get).getOrElse(0L)

  "adding a juror to a round with files waiting for a juror" should {

    "take them first within the share: fewer than, equal to and more than it; the rest from the donors; checks hold" in {
      // 4 jurors with 10 files each (one juror per file); w of a's files left with no juror. The share
      // is 7 for each w (b, c and d give 2, 2 and 3 without waiting files)
      Seq(3 -> "fewer", 7 -> "equal", 8 -> "more").map { case (w, label) =>
        val (round, js, y, admin, _) = setUpN(40, 1, jurors = 4)
        val r = round.getId
        val a = js.head
        val waitingPages = rows(r, a.getId).take(w).map(_._1)
        makeWaiting(r, waitingPages)
        val donors = js.map(_.getId)
        val unratedBefore = unrated(r, donors)
        val split = RoundRebalanceHandler.addSplit(0, donors.map(d => d -> unratedBefore.getOrElse(d, 0L)), w.toLong)
        val pagesBefore = perPage(r)
        val originsBefore = origins(r)
        implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 2))
        val preview = service.preview(Round.findById(r).get, y.getId)
        val job = queued(service.add(round, y.getId, admin, signature(round), donors))
        val done = JobJdbc.findById(job.id).get
        val st = RoundRebalanceHandler.stateOf(done)
        val yPages = rows(r, y.getId).map(_._1)
        val after = unrated(r, donors)
        val givenBy =
          donors.map(d => d -> (unratedBefore.getOrElse(d, 0L) - after.getOrElse(d, 0L))).filter(_._2 > 0).toMap
        val waitingGiven = yPages.filter(waitingPages.contains)
        (s"$label: ${done.status}" === s"$label: ${JobStatus.Done}") and
          (split.total === 7L) and (split.waiting === math.min(w, 7).toLong) and
          // the page says what the job does
          (preview.waiting === split.waiting) and (preview.fromDonors === split.fromDonors.values.sum) and
          (preview.waitingLeft === split.waitingLeft) and (preview.files === split.total) and
          (st.waitingGiven === split.waiting) and (st.filesGiven === split.total) and
          (waitingGiven.size.toLong === split.waiting) and (yPages.size.toLong === split.total) and
          (givenBy === split.fromDonors) and (rows(r, y.getId).forall(_._2 == 0) must beTrue) and
          (waitingNow(r) === split.waitingLeft) and
          // every file not waiting before keeps its rows; each waiting one given has its juror now
          (perPage(r).filter { case (p, _) => !waitingPages.contains(p) } === pagesBefore) and
          (waitingGiven.forall(p => perPage(r).get(p).contains(1)) must beTrue) and pairsUnique(r) and
          // every file keeps its origin, the waiting ones too
          (origins(r) === originsBefore) and
          (flags(r) === (true -> 0)) and (RoundImageInvariants.violations(r) must beEmpty)
      }.reduce(_ and _)
    }

    "give a file of N > 1 its missing juror, never a file the new juror has aside or one disqualified as a conflict" in {
      val (round, js, y, admin, _) = setUpN(20, 2, jurors = 4)
      val r = round.getId
      // four files each with one juror less
      val Seq(coi, aside, p3, p4) = rows(r, js.head.getId).take(4).map(_._1)
      makeWaiting(r, Seq(coi, aside, p3, p4))
      // a conflict of interest disqualified: its votes aside, no longer waiting
      DB.localTx { implicit s =>
        RoundWrites.lock(Seq(r))
        ImageJdbc.moveVotesAsideInRound(r, Seq(coi))
        sql"UPDATE round_image SET status = 'dq', dq_code = 'coi', dq_at = NOW(3) WHERE round_id = $r AND page_id = $coi".update()
      }
      // the new juror holds a row of `aside` set aside (a deletion or disqualification restored since)
      DB.localTx { implicit s =>
        TestData.insertVote(aside, 0, y.getId, r)
        sql"INSERT INTO vote_aside SELECT * FROM vote WHERE round_id = $r AND page_id = $aside AND jury_id = ${y.getId}".update()
        sql"DELETE FROM vote WHERE round_id = $r AND page_id = $aside AND jury_id = ${y.getId}".update()
      }
      val waitingBefore = waitingNow(r)
      implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 100))
      val preview = service.preview(Round.findById(r).get, y.getId)
      val job = queued(service.add(round, y.getId, admin, signature(round), js.map(_.getId)))
      val st = RoundRebalanceHandler.stateOf(JobJdbc.findById(job.id).get)
      val yPages = rows(r, y.getId).map(_._1)
      (waitingBefore === 3L) and (preview.waiting === 2L) and (st.waitingGiven === 2L) and
        (yPages must contain(allOf(p3, p4))) and (yPages must not(contain(coi))) and
        (yPages must not(contain(aside))) and
        (perPage(r).get(p3) must beSome(2)) and (perPage(r).get(coi) must beNone) and
        (waitingNow(r) === 1L) and pairsUnique(r) and (flags(r) === (true -> 0)) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "roll a waiting step back when a file's rows change in it; Retry gives the same result as an uninterrupted run" in {
      val (round, js, y, admin, _) = setUpN(40, 1, jurors = 4)
      val r = round.getId
      val waitingPages = rows(r, js.head.getId).take(5).map(_._1)
      makeWaiting(r, waitingPages)
      val donors = js.map(_.getId)
      val before = unrated(r, donors)
      val split = RoundRebalanceHandler.addSplit(0, donors.map(d => d -> before.getOrElse(d, 0L)), 5)
      val h: TestRebalance = new TestRebalance(chunkRows = 2) {
        val takes = new AtomicInteger()
        override protected def afterTakeWaiting(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Unit =
          // the second: another juror's row of one of its files, written in the step
          if (takes.incrementAndGet() == 2)
            sql"INSERT INTO vote (page_id, rate, jury_id, round_id) VALUES (${pageIds.head}, 0, ${admin.getId}, $roundId)".update()(
              session)
      }
      implicit val (service, scheduler) = `inline`(h)
      val job = queued(service.add(round, y.getId, admin, signature(round), donors))
      val failed = JobJdbc.findById(job.id).get
      val atFailure = (failed.status === JobStatus.Failed) and (rows(r, y.getId).size === 2) and
        (VoteJdbc.byRound(r).count(_.juryId == admin.getId) === 0) and (flags(r) === (true -> 0))
      val retried = scheduler.retry(job.id).toOption.get
      atFailure and (retried.status === JobStatus.Done) and (rows(r, y.getId).size.toLong === split.total) and
        (waitingPages.forall(p => rows(r, y.getId).exists(_._1 == p)) must beTrue) and
        (perPage(r).values.forall(_ == 1) must beTrue) and (waitingNow(r) === 0L) and
        (RoundImageInvariants.violations(r) must beEmpty) and (flags(r) === (true -> 0))
    }

    "fail its count check on a new violation of the round's invariants, releasing the round" in {
      val (round, js, y, admin, _) = setUpN(20, 1, jurors = 2)
      val r = round.getId
      val h: TestRebalance = new TestRebalance(chunkRows = 100) {
        override protected def afterMove(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Unit =
          // a file with votes marked deleted (invariant 3) in the step: not the job's to leave
          sql"""UPDATE round_image SET status = 'deleted' WHERE round_id = $roundId
                AND page_id = (SELECT MIN(page_id) FROM vote WHERE round_id = $roundId)""".update()(session)
      }
      implicit val (service, _) = `inline`(h)
      val job = queued(service.add(round, y.getId, admin, signature(round), js.map(_.getId)))
      val failed = JobJdbc.findById(job.id).get
      (failed.status === JobStatus.Failed) and
        (failed.failure.map(_.key) must beSome(RoundRebalanceHandler.InvariantsKey)) and
        (failed.failure.map(_.args.take(2)) must beSome(Seq(round.number.toString, "1"))) and
        (flags(r) === (true -> 0)) and (js.size === 2)
    }

    "with a share of 0, give the new juror every waiting file they may take, and nothing with none waiting" in {
      def run(waiting: Int): (RoundRebalanceService.Preview, RebalanceState, Seq[Long], Long, Long) = {
        val (round, js, y, admin, _) = setUpN(40, 1, jurors = 4)
        val r = round.getId
        // every juror has rated all their files: no donor has more unrated files than the new juror
        js.foreach(j => rows(r, j.getId).foreach { case (p, _) => TestData.rateVote(p, j.getId, r, 1) })
        if (waiting > 0) makeWaiting(r, rows(r, js.head.getId).take(waiting).map(_._1))
        val before = waitingNow(r)
        implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 2))
        val preview = service.preview(Round.findById(r).get, y.getId)
        val job = queued(service.add(round, y.getId, admin, signature(round), js.map(_.getId)))
        val st = RoundRebalanceHandler.stateOf(JobJdbc.findById(job.id).get)
        (preview, st, rows(r, y.getId).map(_._1), before, waitingNow(r))
      }
      val (p5, st5, y5, before5, after5) = run(5)
      val (p0, st0, y0, before0, after0) = run(0)
      (p5.fairShare === 0L) and (p5.waiting === 5L) and (p5.fromDonors === 0L) and (p5.files === 5L) and
        (st5.waitingGiven === 5L) and (st5.filesGiven === 5L) and (y5.size === 5) and (before5 === 5L) and (after5 === 0L) and
        (p0.fairShare === 0L) and (p0.waiting === 0L) and (p0.files === 0L) and (st0.filesGiven === 0L) and
        (y0 must beEmpty) and (before0 === 0L) and (after0 === 0L)
    }

    "be unchanged in a round where every file goes to every juror: no waiting files" in {
      val (_, round, js, y, admin, _) = setUp(6)
      implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 100))
      val preview = service.preview(round, y.getId)
      queued(service.add(round, y.getId, admin, signature(round), Nil))
      (preview.waiting === 0L) and (preview.files === 6L) and
        (RoundReassign.waitingForCount(round.getId, round.distribution, y.getId) === 0L) and
        (rows(round.getId, y.getId).size === 6) and (js.size === 3)
    }
  }

  // ── no juror gets their own file (quorum D2, extended by the workflow review's Q6) ──

  "adding a juror, their own files (Q6)" should {

    "with every file to every juror, give the new juror every file but those they authored" in {
      val (_, round, _, y, admin, file) = setUp(6)
      val r = round.getId
      val name = authoredBy(y, "Juror Y", Seq(file(2), file(5)))
      // another account's file with the same name in other case is not theirs
      sql"UPDATE images SET author = ${name.toUpperCase} WHERE page_id = ${file(3)}".update()
      implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 2))
      val preview = service.preview(round, y.getId)
      val job = queued(service.add(round, y.getId, admin, signature(round), Nil))
      (JobJdbc.findById(job.id).get.status === JobStatus.Done) and (preview.files === 4L) and
        (rows(r, y.getId).map(_._1) === Seq(1, 3, 4, 6).map(file)) and (flags(r) === (true -> 0)) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "with N per file, take no waiting file and no donor's file the new juror authored" in {
      val (round, js, y, admin, _) = setUpN(40, 1, jurors = 4)
      val r = round.getId
      val waitingPages = rows(r, js.head.getId).take(5).map(_._1)
      makeWaiting(r, waitingPages)
      // three of the waiting files and three of each donor's others are the new juror's own
      val own =
        waitingPages.take(3) ++ js.flatMap(j => rows(r, j.getId).map(_._1).filterNot(waitingPages.contains).take(3))
      authoredBy(y, "Juror Y", own)
      val donors = js.map(_.getId)
      implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 2))
      val preview = service.preview(Round.findById(r).get, y.getId)
      val job = queued(service.add(round, y.getId, admin, signature(round), donors))
      val yPages = rows(r, y.getId).map(_._1)
      (JobJdbc.findById(job.id).get.status === JobStatus.Done) and
        (RoundReassign.waitingForCount(r, 1, y.getId) === 0L) and (preview.waiting === 2L) and
        (yPages.filter(own.contains) must beEmpty) and (yPages must contain(allOf(waitingPages.drop(3): _*))) and
        // the three own waiting files still wait: any other juror of the round could take them
        (waitingNow(r) === 3L) and
        (RoundReassign.waitingSplit(Round.findById(r).get) must beSome(RoundReassign.Waiting(3L, 0L))) and
        pairsUnique(r) and (flags(r) === (true -> 0)) and (RoundImageInvariants.violations(r) must beEmpty)
    }
  }

  "the files waiting for a juror (Q6)" should {

    "count apart those only their author among the active jurors lacks" in {
      val (round, js, _, _, file) = setUpN(6, 3, jurors = 3)
      val r = round.getId
      val Seq(_, b, _) = js
      // b's rows of files 1 and 2 removed: both lack only b; b authored file 1
      DB.localTx { implicit s =>
        RoundWrites.lock(Seq(r))
        sql"DELETE FROM vote WHERE round_id = $r AND jury_id = ${b.getId} AND page_id IN (${Seq(file(1), file(2))})".update()
        RoundImageJdbc.syncPairs(Seq(r -> file(1), r -> file(2)))
      }
      authoredBy(b, "Bee", Seq(file(1))): Unit
      val stored = Round.findById(r).get
      val split = RoundReassign.waitingSplit(stored)
      // b paused: no active juror lacks file 1 but its author, nor file 2 any more; both plain waiting
      sql"UPDATE round_user SET active = FALSE WHERE round_id = $r AND user_id = ${b.getId}".update()
      val paused = RoundReassign.waitingSplit(Round.findById(r).get)
      (waitingNow(r) === 2L) and (split must beSome(RoundReassign.Waiting(1L, 1L))) and
        (paused must beSome(RoundReassign.Waiting(2L, 0L)))
    }
  }

  // ── a stopped round (D3 revised 2026-11-25) ────────────────────────────────

  "adding a juror to a stopped round" should {

    "give a round of every file to every juror's new juror every file, the round staying stopped" in {
      val (_, round0, _, y, admin, file) = setUp(6)
      val r = round0.getId
      val round = stop(r)
      implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 2))
      val job = queued(service.add(round, y.getId, admin, signature(round)))
      (JobJdbc.findById(job.id).map(_.status) must beSome(JobStatus.Done)) and
        (rows(r, y.getId) === (1 to 6).map(file(_) -> 0)) and (roundState(r) === StoppedState) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "release the round on a Cancel while it still holds it frozen: back stopped, or back open" in {
      Seq(true, false).map { stopped =>
        val (_, round0, _, y, admin, _) = setUp(6)
        val r = round0.getId
        val round = if (stopped) stop(r) else round0
        val h = new TestRebalance(chunkRows = 2)
        val (service, scheduler) = `inline`(h)
        val held = mutable.Buffer.empty[(Boolean, Int, Option[Boolean], String)]
        // after the first give committed, between steps: the job running, the round frozen by it
        h.afterGive = Some(1 -> (() => {
          held += roundState(r)
          scheduler.cancel(rebalanceJobs(round.contestId).head.id)
        }))
        val job = queued(service.add(round, y.getId, admin, signature(round)(service)))
        (held.toSeq aka s"stopped=$stopped: frozen at Cancel" must_==
          Seq(if (stopped) FrozenStopped else (false, 1, Some(true), Round.Status.Active))) and
          (JobJdbc.findById(job.id).map(_.status) must beSome(JobStatus.Cancelled)) and
          (RoundRebalanceHandler.stateOf(JobJdbc.findById(job.id).get).frozen must beEmpty) and
          (roundState(r) aka s"stopped=$stopped: after Cancel" must_==
            (if (stopped) StoppedState else (true, 0, None, Round.Status.Active))) and
          // given files: the juror stays started with them
          (roundUser(r, y.getId) must beSome(true)) and (rows(r, y.getId).size === 2) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }.reduce(_ and _)
    }

    "start a stopped juror again with a fair share, the round staying stopped" in {
      val (round0, js, _, admin, _) = setUpN(30, 1, jurors = 3)
      val r = round0.getId
      val back = js.head
      // they rated 6 of their 10 files before being stopped
      rows(r, back.getId).take(6).foreach { case (p, _) => TestData.rateVote(p, back.getId, r, 1) }
      TestData.setRoundUserActive(r, back.getId, active = false)
      val round = stop(r)
      val others = js.tail.map(_.getId)
      implicit val (service, _) = `inline`(new TestRebalance(chunkRows = 100))
      val preview = service.preview(round, back.getId)
      val before = unrated(r, js.map(_.getId))
      queued(service.add(round, back.getId, admin, signature(round), others, restart = true))
      val after = unrated(r, js.map(_.getId))
      (preview.restart must beTrue) and (preview.refusal must beNone) and
        (roundUser(r, back.getId) must beSome(true)) and (roundState(r) === StoppedState) and
        (after(back.getId) must be_>(before(back.getId))) and
        (after.values.max - after.values.min must be_<=(1L)) and (RoundImageInvariants.violations(r) must beEmpty)
    }
  }
}
