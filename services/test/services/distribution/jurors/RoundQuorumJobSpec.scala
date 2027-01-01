package services
package distribution
package jurors

import db.scalikejdbc._
import scalikejdbc._
import services.imports.DeletedFiles
import services.jobs._
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{AverageRule, CriteriaRate}

import scala.collection.mutable
import scala.util.Try

/** Changing a running or a stopped round's jurors per file (a `round_rebalance` job of action `quorum`, R5,
  * docs/plans/2026-11-30-round-quorum.md §6): the trim (rated rows never go, departed jurors' rows first), the fill
  * (no duplicate, never the file's author: D2), N = 0 both ways, the preview's figures against the job's and the
  * scores, the pause (that the job holds its round, a stopped one too, and again in a Retry after its commit; the
  * hold's rules, a Start or Stop saved for its end through a failure and a takeover among them, are
  * [[services.distribution.RoundHoldSpec]]'s), Cancel, Retry,
  * the half-applied refusals, root's Abandon, and the author rule in the distribution's top-up tick. The examples with
  * another transaction at once (a vote waiting on the change's lock, another request's vote or read inside a step) are
  * [[RoundQuorumJobLockSpec]]'s; each example here builds its own contest, round, jurors and files and reads them by
  * their ids, so its examples run at once.
  */
class RoundQuorumJobSpec extends ScopedDbSpec with RoundQuorumJobFixture {

  // ── to fewer jurors ──────────────────────────────────────────────────────

  "a change to fewer jurors per file (2 → 1)" should {

    "keep rated and partly rated rows, remove open ones, a stopped juror's first; files aside untouched" in {
      val (round, js, admin, file) = setUp(5, 2, jurors = 2, rates = Round.ratesById(10), criteria = Seq(1L, 2L))
      val r = round.getId
      val Seq(a, b) = js
      val Seq(f1, f2, f3, f4, f5) = (1 to 5).map(file)
      def rateCriteria(page: Long, juror: User, rates: Seq[(Long, Int)]) =
        rates.foreach { case (c, rate) =>
          CriteriaRate.updateRate(VoteJdbc.findBy(page, juror.getId, r).get.getId, c, rate)
        }
      rateCriteria(f1, a, Seq(1L -> 3, 2L -> 4)); rateCriteria(f1, b, Seq(1L -> 2, 2L -> 3)) // both rated: kept, above N
      rateCriteria(f2, a, Seq(1L -> 3, 2L -> 3)) // b's open row goes
      // f3: both open, b stopped: b's row goes
      rateCriteria(f4, b, Seq(1L -> 7)) // partly rated: kept, a's open row goes
      DB.localTx { implicit s => DeletedFiles.markDeleted(Seq(f5)) } // its rows set aside
      TestData.setRoundUserActive(r, b.getId, active = false)
      val asideBefore = asideRows(r)
      val preview = plan(round, 1)
      implicit val (service, _) = `inline`(new Hooks(chunkRows = 2))
      val job = queued(change(service, round, 1, admin))
      val st = RoundRebalanceHandler.quorumStateOf(job)
      (job.status === JobStatus.Done) and
        (rows(r, f1).map(_._1) === Seq(a.getId, b.getId)) and
        (rows(r, f2) === Seq(a.getId -> 6)) and (rows(r, f1).map(_._2) === Seq(7, 5)) and
        (rows(r, f3).map(_._1) === Seq(a.getId)) and
        (rows(r, f4).map(_._1) === Seq(b.getId)) and
        (sql"SELECT COUNT(*) FROM criteria_rate cr JOIN vote v ON v.id = cr.vote_id WHERE v.page_id = $f4 AND cr.rate = 7"
          .map(_.int(1)).single() must beSome(1)) and
        (asideRows(r) === asideBefore) and (asideBefore must not(beEmpty)) and
        (st.removed === 3L) and (st.above === 1L) and (st.added === 0L) and
        (preview.removed === st.removed) and (preview.aboveFiles === st.above) and (preview.removedDeparted === 2L) and
        (preview.partlyKept === 1L) and
        (distribution(r) === 1) and (flags(r) === (true -> 0)) and clean(r) and
        (changes(r).last._1 === ContestChangeJdbc.RoundChanged) and
        (changes(r).last._2 must beSome(RoundChanges.Path.Quorum))
    }

  }

  // ── to more jurors ───────────────────────────────────────────────────────

  "a change to more jurors per file (1 → 3)" should {

    "give each file exactly N rows, a stopped juror's open row counting, never to the file's author" in {
      val (round, js, admin, _) = setUp(8, 1, jurors = 4)
      val r = round.getId
      val Seq(a, b, c, _) = js
      TestData.setRoundUserActive(r, a.getId, active = false)
      // a file c could take, held by b: c is its author (conflicts of interest kept in the round)
      val fx = jurorPages(r, b.getId).head
      sql"UPDATE images SET author = ${author(c)} WHERE page_id = $fx".update()
      val preview = plan(round, 3)
      implicit val (service, _) = `inline`(new Hooks(chunkRows = 3))
      val job = queued(change(service, round, 3, admin))
      val st = RoundRebalanceHandler.quorumStateOf(job)
      val counts = perPage(r)
      (job.status === JobStatus.Done) and pairsUnique(r) and
        (counts.removed(fx).values.toSet === Set(3)) and (counts(fx) === 2) and
        (rows(r, fx).map(_._1) must not(contain(c.getId))) and
        // a's files kept their stopped juror's row and got two more
        (jurorPages(r, a.getId).forall(p => counts(p) == 3) must beTrue) and
        (st.short === 1L) and (st.shortBy(RoundQuorum.Reason.Author) === 1L) and
        (preview.short === Map(RoundQuorum.Reason.Author -> 1L)) and (preview.added === st.added) and
        (distribution(r) === 3) and (flags(r) === (true -> 0)) and clean(r)
    }

    "never give a file to any juror account of its author: one person with two accounts" in {
      val (round, js, admin, _) = setUp(8, 1, jurors = 4)
      val r = round.getId
      val Seq(a, _, c, d) = js
      // c and d: one person's two juror accounts
      sql"UPDATE users SET wiki_account = ${author(c)} WHERE id = ${d.getId}".update()
      val fx = jurorPages(r, a.getId).head
      sql"UPDATE images SET author = ${author(c)} WHERE page_id = $fx".update()
      val preview = plan(round, 3)
      implicit val (service, _) = `inline`(new Hooks(chunkRows = 3))
      val job = queued(change(service, round, 3, admin))
      val st = RoundRebalanceHandler.quorumStateOf(job)
      (job.status === JobStatus.Done) and (rows(r, fx).map(_._1) must not(contain(c.getId))) and
        (rows(r, fx).map(_._1) must not(contain(d.getId))) and (perPage(r)(fx) === 2) and
        (preview.short === Map(RoundQuorum.Reason.Author -> 1L)) and (st.shortBy(RoundQuorum.Reason.Author) === 1L) and
        (preview.added === st.added) and pairsUnique(r) and clean(r)
    }

    "count a juror holding an acted-on file only aside, never the aside rows of a file the change leaves out" in {
      val (round, js, admin, _) = setUp(6, 1, jurors = 2)
      val r = round.getId
      val Seq(a, b) = js
      val Seq(p1, p2) = jurorPages(r, a.getId).take(2)
      val p3 = jurorPages(r, b.getId).head
      // p1 in the round, b's row only aside (as a restore can leave it); p2 deleted on Commons, its rows aside;
      // p3 disqualified, b's row aside
      DB.localTx { implicit s =>
        TestData.insertVote(p1, 0, b.getId, r)
        Seq(p1, p3).foreach { p =>
          sql"INSERT INTO vote_aside SELECT * FROM vote WHERE round_id = $r AND page_id = $p AND jury_id = ${b.getId}".update()
          sql"DELETE FROM vote WHERE round_id = $r AND page_id = $p AND jury_id = ${b.getId}".update()
        }
        sql"""UPDATE round_image SET status = ${RoundImageJdbc.Status.Dq}, dq_code = ${RoundImageJdbc.DqCode.Manual}
              WHERE round_id = $r AND page_id = $p3""".update()
        DeletedFiles.markDeleted(Seq(p2))
      }
      val held = RoundQuorum.asideHeld(r, js.map(_.getId))
      val preview = plan(round, 2)
      val all = plan(round, 0)
      (asideRows(r).map(_._1).toSet === Set(p1, p2, p3)) and (held === Map(p1 -> 1)) and
        // to every juror: p1 is the one file b holds only aside (review of #295)
        (all.heldAside === 1L) and (preview.heldAside === 1L) and
        // p1: a holds it, b only aside: no taker left, short of 2 for want of jurors
        (preview.shortBy(RoundQuorum.Reason.Jurors) === 1L) and (admin.getId must be_>(0L))
    }

    "refuse more jurors per file than eligible jurors (an inactive membership doesn't count), nothing written" in {
      val (round, js, admin, _) = setUp(6, 1, jurors = 3)
      val r = round.getId
      sql"UPDATE user_contest SET role = 'no' WHERE user_id = ${js(2).getId}".update()
      implicit val (service, _) = `inline`(new Hooks(chunkRows = 3))
      val before = perPage(r)
      val preview = RoundQuorum.preview(Round.findById(r).get, Some(3))
      (refusedKey(change(service, round, 3, admin)) must beSome(RoundQuorum.TooManyKey)) and
        (preview.eligible.size === 2) and (preview.refusal.map(_.key) must beSome(RoundQuorum.TooManyKey)) and
        (perPage(r) === before) and (distribution(r) === 1) and
        (refusedKey(change(service, round, 1, admin)) must beSome(RoundQuorum.SameKey))
    }

    "go from every juror to N and back (0 ↔ 2)" in {
      val (round, js, admin, file) = setUp(4, 0, jurors = 3)
      val r = round.getId
      TestData.rateVote(file(1), js.head.getId, r, 1)
      implicit val (service, _) = `inline`(new Hooks(chunkRows = 2))
      val down = queued(change(service, round, 2, admin))
      val afterDown = perPage(r)
      val up = queued(change(service, round, 0, admin))
      (down.status === JobStatus.Done) and (afterDown.values.toSet === Set(2)) and
        (rows(r, file(1)).map(_._1) must contain(js.head.getId)) and
        (up.status === JobStatus.Done) and (perPage(r).values.toSet === Set(3)) and pairsUnique(r) and
        (distribution(r) === 0) and clean(r)
    }
  }

  // ── a stale page ─────────────────────────────────────────────────────────

  "the confirm of a page shown before a vote" should {

    "pass when the vote changes none of the figures confirmed, show the page again when it does" in {
      val (round, js, admin, file) = setUp(3, 2, jurors = 2)
      val r = round.getId
      val Seq(a, b) = js
      implicit val (service, _) = `inline`(new Hooks(chunkRows = 10))
      val before = shown(round, 1)
      // one juror rates file 1: its other row still goes, the same tasks removed
      TestData.rateVote(file(1), a.getId, r, 1)
      val passed = service.quorum(Round.findById(r).get, 2, 1, admin, before._1, before._2)
      val (round2, js2, admin2, file2) = setUp(3, 2, jurors = 2)
      val r2 = round2.getId
      val shown2 = shown(round2, 1)
      // both rate file 2: nothing removed from it, now above N
      TestData.rateVote(file2(2), js2.head.getId, r2, 1); TestData.rateVote(file2(2), js2(1).getId, r2, -1)
      val refreshed = service.quorum(Round.findById(r2).get, 2, 1, admin2, shown2._1, shown2._2)
      (passed must beAnInstanceOf[RoundRebalanceService.Queued]) and (b.getId must be_>(0L)) and
        (refreshed === RoundRebalanceService.JuryChanged) and (distribution(r2) === 2) and
        (sql"SELECT COUNT(*) FROM job WHERE subject_id = $r2 AND kind = ${RoundRebalanceHandler.Kind}".map(
          _.int(1)).single() must beSome(0))
    }
  }

  // ── the scores ───────────────────────────────────────────────────────────

  "the preview's effect on the scores" should {

    /** Each file's rank key under the rule, from its vote rows as they are: under Sum the sum of grades itself. */
    def keys(r: Long, rule: AverageRule): Map[Long, Option[Long]] =
      sql"""SELECT page_id, SUM(GREATEST(rate, 0)), SUM(rate <> 0), COUNT(*) FROM vote WHERE round_id = $r GROUP BY page_id"""
        .map(rs => rs.long(1) -> (rs.long(2), rs.long(3), rs.long(4))).list().map { case (p, (sum, rated, assigned)) =>
          p -> (rule match {
            case AverageRule.Sum   => Some(sum)
            case AverageRule.Rated => Some(AverageRule.key(sum, rated))
            case _                 => Some(AverageRule.key(sum, assigned))
          })
        }.toMap

    "equal the rank keys' changes per rule: Rated and Sum unchanged, Assigned rising on trims, falling on fills" in {
      val (round, js, admin, file) =
        setUp(9, 3, jurors = 3, rates = Round.ratesById(5), averageRule = AverageRule.Assigned)
      val r = round.getId
      val Seq(a, b, _) = js
      // stars on some files, a ✗ only (rate -1, no grade) on others, nothing on the rest
      Seq(1, 2, 3).map(file).foreach(p => TestData.rateVote(p, a.getId, r, 4))
      TestData.rateVote(file(4), a.getId, r, 3); TestData.rateVote(file(4), b.getId, r, 5)
      sql"UPDATE round SET worst_mark = TRUE WHERE id = $r".update()
      TestData.rateVote(file(5), a.getId, r, -1)
      def changed(before: Map[Long, Option[Long]], after: Map[Long, Option[Long]], up: Boolean) =
        before.count { case (p, k) =>
          (k, after(p)) match {
            case (Some(x), Some(y)) => if (up) y > x else y < x
            case _                  => false
          }
        }.toLong
      val all = AverageRule.all.map(rule => rule -> keys(r, rule)).toMap
      val down = plan(round, 1)
      implicit val (service, _) = `inline`(new Hooks(chunkRows = 4))
      queued(change(service, round, 1, admin))
      val trimmed = AverageRule.all.map(rule => rule -> keys(r, rule)).toMap
      val up = plan(round, 3)
      queued(change(service, round, 3, admin))
      val filled = AverageRule.all.map(rule => rule -> keys(r, rule)).toMap
      (trimmed(AverageRule.Rated) === all(AverageRule.Rated)) and
        (filled(AverageRule.Rated) === all(AverageRule.Rated)) and
        // Sum: each file's sum of grades unchanged by the trim and by the fill (its coverage, below, apart)
        (trimmed(AverageRule.Sum) === all(AverageRule.Sum)) and (filled(AverageRule.Sum) === all(AverageRule.Sum)) and
        (all(AverageRule.Sum).values.flatten.sum must be_>(0L)) and
        (down.trimmedScored === changed(all(AverageRule.Assigned), trimmed(AverageRule.Assigned), up = true)) and
        (down.trimmedScored === 4L) and
        (up.filledScored === changed(trimmed(AverageRule.Assigned), filled(AverageRule.Assigned), up = false)) and
        (up.filledScored === 4L) and
        // file 4 keeps both rated rows above N: uneven coverage for Sum
        (down.aboveFiles === 1L) and (down.uneven === 1L) and clean(r)
    }

    "equal them in a yes/no round: no average, the files above N counted as uneven" in {
      val (round, js, admin, file) = setUp(6, 3, jurors = 3)
      val r = round.getId
      val Seq(a, b, _) = js
      TestData.rateVote(file(1), a.getId, r, 1); TestData.rateVote(file(1), b.getId, r, -1)
      TestData.rateVote(file(2), a.getId, r, 1)
      val rated = keys(r, AverageRule.Rated)
      val down = plan(round, 1)
      implicit val (service, _) = `inline`(new Hooks(chunkRows = 2))
      queued(change(service, round, 1, admin))
      (keys(r, AverageRule.Rated) === rated) and (down.aboveFiles === 1L) and (down.uneven === 1L) and
        (perPage(r)(file(1)) === 2) and (perPage(r).removed(file(1)).values.toSet === Set(1)) and clean(r)
    }

    "equal them in a criteria round with a partly rated vote: kept, no grade, the Assigned keys as predicted" in {
      val (round, js, admin, file) = setUp(4, 2, jurors = 2, rates = Round.ratesById(10), criteria = Seq(1L, 2L),
        averageRule = AverageRule.Assigned)
      val r = round.getId
      val Seq(a, b) = js
      def rateCriteria(page: Long, juror: User, rates: Seq[(Long, Int)]) =
        rates.foreach { case (c, rate) =>
          CriteriaRate.updateRate(VoteJdbc.findBy(page, juror.getId, r).get.getId, c, rate)
        }
      rateCriteria(file(1), a, Seq(1L -> 7)) // partly rated: kept, b's open row goes
      rateCriteria(file(2), b, Seq(1L -> 6, 2L -> 8)) // rated: a's open row goes, the average rises
      val assigned = keys(r, AverageRule.Assigned)
      val rated = keys(r, AverageRule.Rated)
      val down = plan(round, 1)
      implicit val (service, _) = `inline`(new Hooks(chunkRows = 2))
      queued(change(service, round, 1, admin))
      val after = keys(r, AverageRule.Assigned)
      val rose = assigned.count { case (p, k) => (k, after(p)) match { case (Some(x), Some(y)) => y > x; case _ => false } }
      (down.partlyKept === 1L) and (down.trimmedScored === rose.toLong) and (rose === 1) and
        (keys(r, AverageRule.Rated) === rated) and (rows(r, file(1)).map(_._1) === Seq(a.getId)) and clean(r)
    }
  }

  // ── pause and recovery ───────────────────────────────────────────────────

  "the quorum job's pause, Cancel, Retry and Abandon" should {

    "leave a stopped round stopped, also after a failure and its Retry" in {
      val (round, _, admin, _) = setUp(8, 2, jurors = 3)
      val r = round.getId
      sql"UPDATE round SET active = FALSE, status = ${Round.Status.Paused} WHERE id = $r".update()
      val h = new Hooks(chunkRows = 2)
      h.failAt = Some(2)
      val (service, scheduler) = `inline`(h)
      val job = queued(change(service, round, 1, admin))
      val afterFail = flags(r)
      scheduler.retry(job.id)
      (job.status === JobStatus.Failed) and (afterFail === (false -> 0)) and
        (JobJdbc.findById(job.id).map(_.status) must beSome(JobStatus.Done)) and (flags(r) === (false -> 0)) and
        (distribution(r) === 1) and (perPage(r).values.toSet === Set(1)) and clean(r)
    }

    "save a Start or Stop made while it holds the round for its end, going on to its end, the round ending as last set [F11]" in {
      Seq(true, false).map { startedMeanwhile =>
        val (round, _, admin, _) = setUp(8, 2, jurors = 3)
        val r = round.getId
        if (startedMeanwhile) sql"UPDATE round SET active = FALSE, status = ${Round.Status.Paused} WHERE id = $r".update()
        val h = new Hooks(chunkRows = 2)
        val outcomes = mutable.Buffer.empty[Round.StartStop]
        // after its "stop" step committed, the round held by the job: the Rounds page's Start or Stop
        h.afterStepN = Some(1 -> (() => outcomes += Round.setActiveOutcome(r, active = startedMeanwhile, admin.id)))
        val (service, _) = `inline`(h)
        val job = queued(change(service, round, 1, admin))
        (job.status aka s"started=$startedMeanwhile" must_== JobStatus.Done) and
          (outcomes.toSeq === Seq(Round.StartStop.SavedForJob)) and
          (flags(r) === (startedMeanwhile -> 0)) and (distribution(r) === 1) and
          (perPage(r).values.toSet === Set(1)) and
          clean(r) and (changes(r).map(_._2) must contain(Some(if (startedMeanwhile) RoundChanges.Path.StartDuringJob
          else RoundChanges.Path.StopDuringJob)))
      }.reduce(_ and _)
    }

    "change nothing when cancelled while queued" in {
      val (round, _, admin, _) = setUp(4, 2, jurors = 2)
      val r = round.getId
      val idle = new JobScheduler(Seq(new Hooks(10)), JobScheduler.Settings())
      val service = new RoundRebalanceService(idle)
      val before = perPage(r)
      val job = queued(change(service, round, 1, admin))
      val busy = change(service, round, 1, admin)
      val cancelled = idle.cancel(job.id).get
      (cancelled.status === JobStatus.Cancelled) and (busy must beAnInstanceOf[RoundRebalanceService.Busy]) and
        (perPage(r) === before) and (distribution(r) === 2) and (flags(r) === (true -> 0)) and
        (changes(r).map(_._2).flatten must not(contain(beEqualTo(RoundRebalanceHandler.Action.Quorum))))
    }

    "refuse other changes while half applied; refuse Retry once the round is finished; root abandons it" in {
      val (round, js, admin, _) = setUp(8, 2, jurors = 3)
      val r = round.getId
      val h = new Hooks(chunkRows = 2)
      h.failAt = Some(2)
      val (service, scheduler) = `inline`(h)
      val job = queued(change(service, round, 1, admin))
      val fresh = Round.findById(r).get
      val (jury, _) = shown(fresh, 2)
      val half = RoundJobGate.halfApplied(r).map(_.id)
      val add = refusedKey(service.add(fresh, js.head.getId, admin, jury))
      val reassign = refusedKey(service.reassign(fresh, js.head.getId, admin, jury, js.tail.map(_.getId)))
      // the add and reassign pages say so too, as their POSTs (review of #261)
      val addPage = service.preview(fresh, js.head.getId).refusal.map(_.key)
      val reassignPage = service.reassignPreview(fresh, js.head.getId).refusal.map(_.key)
      // an older add, failed before the quorum change: its Retry is refused while the change is half applied
      val oldAdd = sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
            SELECT kind, contest_id, subject_type, subject_id, ${JobStatus.Failed},
              ${s"""{"roundId": $r, "add": ${js.head.getId}}"""}, '{"phase": "move"}'
            FROM job WHERE id = ${job.id}""".updateAndReturnGeneratedKey()
      val addRetry = scheduler.retry(oldAdd).left.toOption.map(_.messageKey)
      val again = refusedKey(change(service, fresh, 2, admin))
      val distribute = Try(RoundJobGate.requireNotHalfApplied(fresh)).failed.toOption.collect {
        case e: RoundDistributionHandler.ExcludeRoundsRefused => e.refusal.key
      }
      val newFiles = Try(roundService.distributeNewFiles(r)).failed.toOption.collect {
        case e: RoundDistributionHandler.ExcludeRoundsRefused => e.refusal.key
      }
      DB.localTx { implicit s => Round.setStatus(r, Round.Status.Finalized) }
      val retry = scheduler.retry(job.id)
      val root = TestData.createAccountIn(User("Root", Unique.email("root"), isRoot = true))
      val edits = new RoundMembershipService(scheduler)
      val asAdmin = edits.abandon(admin, job.id, "Finished")
      val abandoned = edits.abandon(root, job.id, "Finished meanwhile")
      val after = JobJdbc.findById(job.id).get
      (job.status === JobStatus.Failed) and (half must beSome(job.id)) and
        (RoundJobGate.abandonOffered(job) must beTrue) and (RoundJobGate.cancellable(job) must beFalse) and
        (add must beSome(RoundQuorum.HalfAppliedKey)) and (reassign must beSome(RoundQuorum.HalfAppliedKey)) and
        (addPage must beSome(RoundQuorum.HalfAppliedKey)) and (reassignPage must beSome(RoundQuorum.HalfAppliedKey)) and
        (addRetry must beSome(RoundQuorum.HalfAppliedKey)) and
        (again must beSome(RoundQuorum.HalfAppliedKey)) and (distribute must beSome(RoundQuorum.HalfAppliedKey)) and
        (newFiles must beSome(RoundQuorum.HalfAppliedKey)) and
        (retry.left.toOption.map(_.messageKey) must beSome(RoundQuorum.RetryChangedKey)) and
        (asAdmin === RoundMembershipService.Refused(RoundMembershipHandler.AbandonRootKey)) and
        (abandoned must beAnInstanceOf[RoundMembershipService.Started]) and
        (after.status === JobStatus.Cancelled) and
        (RoundRebalanceHandler.quorumStateOf(after).abandonedBy === root.id) and
        (RoundJobGate.halfApplied(r) must beNone) and
        (changes(r).last === ((ContestChangeJdbc.RoundChanged, Some(RoundChanges.Path.QuorumAbandoned),
          Some("Finished meanwhile"))))
    }

    "stay half applied when a newer job of its kind exists (a Retry that committed after a newer add finished)" in {
      val (round, _, admin, _) = setUp(8, 2, jurors = 3)
      val r = round.getId
      val h = new Hooks(chunkRows = 2)
      h.failAt = Some(2)
      val (service, _) = `inline`(h)
      val job = queued(change(service, round, 1, admin))
      // a newer round_rebalance job of the round, done (as an add queued while the older one hadn't committed yet)
      sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key, status, params, state)
            SELECT kind, contest_id, subject_type, subject_id, dedupe_key, ${JobStatus.Done}, '{"roundId": 0, "add": 1}', '{}'
            FROM job WHERE id = ${job.id}""".update()
      val newer =
        JobJdbc.latestBySubjects(RoundRebalanceHandler.Kind, RoundDistributionHandler.SubjectType, Seq(r)).get(r)
      val newFiles = Try(roundService.distributeNewFiles(r)).failed.toOption.collect {
        case e: RoundDistributionHandler.ExcludeRoundsRefused => e.refusal.key
      }
      (job.status === JobStatus.Failed) and (newer.map(_.id) must beSome(be_>(job.id))) and
        (RoundJobGate.halfApplied(r).map(_.id) must beSome(job.id)) and
        (newFiles must beSome(RoundQuorum.HalfAppliedKey))
    }

    "finish a Retry after a juror cleared a rating while the failure had the round released" in {
      val (round, js, admin, _) = setUp(8, 2, jurors = 3)
      val r = round.getId
      val a = js.head
      val p = jurorPages(r, a.getId).last
      TestData.rateVote(p, a.getId, r, 1)
      val h = new Hooks(chunkRows = 2)
      h.failAt = Some(2)
      val (service, scheduler) = `inline`(h)
      val job = queued(change(service, round, 1, admin))
      val atEnd = RoundRebalanceHandler.quorumStateOf(job).ratedAtEnd
      // the round is open again: the juror clears the rating
      TestData.rateVote(p, a.getId, r, 0)
      val retried = scheduler.retry(job.id)
      val after = JobJdbc.findById(job.id).get
      (job.status === JobStatus.Failed) and (atEnd must beSome(1L)) and (retried must beRight) and
        (after.status === JobStatus.Done) and
        (RoundRebalanceHandler.quorumStateOf(after).ratedBefore must beSome(0L)) and
        (distribution(r) === 1) and (perPage(r).values.toSet === Set(1)) and clean(r)
    }

    "report the files short of N as they are when it ends: one deleted on Commons since its fill no longer counts" in {
      val (round, js, admin, _) = setUp(8, 1, jurors = 3)
      val r = round.getId
      val Seq(a, _, c) = js
      // a file c can't take: its author (conflicts of interest kept in the round)
      val fx = jurorPages(r, a.getId).head
      sql"UPDATE images SET author = ${author(c)} WHERE page_id = $fx".update()
      val h = new Hooks(chunkRows = 10)
      // marked deleted in the "verify" step's transaction (its votes not moved aside: only the figures are read)
      h.onVerify = Some { implicit s => sql"UPDATE images SET deleted_at = NOW() WHERE page_id = $fx".update() }
      val preview = plan(round, 3)
      implicit val (service, _) = `inline`(h)
      val job = queued(change(service, round, 3, admin))
      val st = RoundRebalanceHandler.quorumStateOf(job)
      (preview.short === Map(RoundQuorum.Reason.Author -> 1L)) and (job.status === JobStatus.Done) and
        (h.onVerify must beNone) and (st.short === 0L) and (st.shortReasons must beEmpty) and (st.above === 0L) and
        (st.added === preview.added)
    }

    "refuse root's Abandon after one crash (a Retry may finish it); allow it once a Retry crashed too" in {
      val (round, _, admin, _) = setUp(8, 2, jurors = 3)
      val h = new Hooks(chunkRows = 2)
      h.failAt = Some(2)
      val (service, scheduler) = `inline`(h)
      val job = queued(change(service, round, 1, admin))
      val root = TestData.createAccountIn(User("Root", Unique.email("root"), isRoot = true))
      val edits = new RoundMembershipService(scheduler)
      val once = edits.abandon(root, job.id, "Stuck")
      // the Retry's first trim crashes again
      h.failAt = Some(h.trims.get + 1)
      scheduler.retry(job.id)
      val again = JobJdbc.findById(job.id).get
      val twice = edits.abandon(root, job.id, "Stuck")
      (job.failure.map(_.key) must beSome(JobError.CrashedKey)) and
        (once === RoundMembershipService.Refused(RoundQuorum.AbandonRetryKey, Seq(round.number.toString))) and
        (again.status === JobStatus.Failed) and
        (RoundRebalanceHandler.quorumStateOf(again).retriesAfterCommit === 1) and
        (RoundRebalanceHandler.quorumLastResort(again) must beTrue) and
        (twice must beAnInstanceOf[RoundMembershipService.Started]) and
        (JobJdbc.findById(job.id).map(_.status) must beSome(JobStatus.Cancelled))
    }
  }

  // ── the distribution's top-up tick (D2) ──────────────────────────────────

  "the distribution's top-up of waiting files" should {

    "never give a file to its author, and finish when only its author could take it" in {
      val (round, js, _, file) = setUp(4, 2, jurors = 2)
      val r = round.getId
      val Seq(a, _) = js
      // file 1 waiting for a juror: a's row removed (the round's lock taken, its pair synced)
      DB.localTx { implicit s =>
        RoundWrites.lock(Seq(r))
        sql"DELETE FROM vote WHERE round_id = $r AND page_id = ${file(1)} AND jury_id = ${a.getId}".update()
        RoundImageJdbc.syncPairs(Seq(r -> file(1)))
      }
      sql"UPDATE images SET author = ${author(a)} WHERE page_id = ${file(1)}".update()
      val start = roundService.distributeNewFiles(r, topUpWaiting = true)
      val fill =
        sql"SELECT id FROM job WHERE kind = ${RoundDistributionHandler.Kind} AND subject_id = $r ORDER BY id DESC LIMIT 1"
          .map(_.long(1)).single().flatMap(JobJdbc.findById(_))
      (start must beAnInstanceOf[RoundService.Started]) and (fill.map(_.status) must beSome(JobStatus.Done)) and
        (rows(r, file(1)).map(_._1) must not(contain(a.getId))) and (perPage(r)(file(1)) === 1)
    }

    "count a file takeable behind a page of files only their authors could take" in {
      val (round, js, _, file) = setUp(4, 1, jurors = 2)
      val r = round.getId
      // with 2 jurors per file every file waits for its other juror; file 1's other juror is its author
      val holder = rows(r, file(1)).head._1
      val other = js.indexWhere(_.getId != holder) + 1
      sql"UPDATE images SET author = ${author(js(other - 1))} WHERE page_id = ${file(1)}".update()
      val count = Seq(1, 2, 10000).map(page => RoundTopUp.takeable(r, 2, js, page))
      count === Seq(3L, 3L, 3L)
    }
  }
}
