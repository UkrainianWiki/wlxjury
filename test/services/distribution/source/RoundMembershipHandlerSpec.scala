package services
package distribution
package source

import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, CriteriaRate, Image}
import org.specs2.specification.AfterEach
import scalikejdbc._
import services.jobs._
import services.{GalleryService, RoundService, TestRoundServices}
import testkit.DbSpec

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable
import scala.concurrent.duration._

/** R4 PR A1's apply of a previewed source or filter change (docs/plans/2026-11-30-round-membership-apply.md §9):
  * parity with the preview, the follow-up's additions, a vote after the preview and one racing a "remove" window,
  * an already-disqualified extra, a later round taking the round's files, an interrupted job (Retry, a lease
  * takeover), Cancel before and after "commit", the pause and the upload dates. Jobs run inline; truncation.
  */
class RoundMembershipHandlerSpec extends DbSpec with AfterEach {

  /** The rating a vote's page showed, which every vote names: its round's, a yes/no round here (`Round`'s default). */
  private val PageRates = Round.binaryRound.id

  private implicit val autoSession: DBSession = AutoSession

  private val schedulers = mutable.Buffer.empty[JobScheduler]
  override protected def after: Any = { schedulers.foreach(_.stop()); schedulers.clear() }

  import SourcePreview.Category

  /** A membership handler with hooks: a "remove" window that fails once, code run before a window's votes are
    * locked, and code run after the commit of a step that started in a given phase.
    */
  private class TestMembership(distribution: RoundDistributionHandler, preview: RoundSourcePreviewHandler)
      extends RoundMembershipHandler(distribution, preview) {
    val removes = new AtomicInteger()
    @volatile var failAtRemove: Option[Int] = None
    @volatile var atLock: Option[Seq[Long] => Unit] = None
    @volatile var afterPhase: Option[(String, () => Unit)] = None
    @volatile var duringRemove: Option[() => Unit] = None

    /** A step of this phase crashes once (before "commit": nothing saved). */
    @volatile var crashAt: Option[String] = None

    /** More hooks after a step of a phase, each run once. */
    val afterPhases: mutable.Map[String, () => Unit] = mutable.Map.empty

    override protected def beforeLock(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Unit =
      atLock.foreach(_(pageIds))

    override protected def beforeRemove(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Unit = {
      val n = removes.incrementAndGet()
      duringRemove.foreach(_())
      if (failAtRemove.contains(n)) { failAtRemove = None; throw new RuntimeException(s"simulated failure in remove $n") }
    }

    override def step(job: Job, ctx: StepContext): StepResult = {
      val phase = RoundMembershipHandler.stateOf(job).phase
      if (crashAt.contains(phase)) { crashAt = None; throw new RuntimeException(s"simulated crash in $phase") }
      val result = super.step(job, ctx)
      afterPhase.filter(_._1 == phase).foreach { case (_, f) => afterPhase = None; ctx.afterCommit(f()) }
      afterPhases.remove(phase).foreach(f => ctx.afterCommit(f()))
      result
    }
  }

  /** The handlers, the scheduler (inline), the services. */
  private final class Setup(chunkRows: Int = 6, commons: services.imports.CommonsSource = TestRoundServices.emptyCommons) {
    val distribution: RoundDistributionHandler = TestRoundServices.handler(chunkRows = chunkRows, commons = commons)
    val preview = new RoundSourcePreviewHandler(distribution)
    val membership = new TestMembership(distribution, preview)
    val scheduler: JobScheduler = TestRoundServices.inlineScheduler(distribution, preview, membership)
    val rounds = new RoundService(Round, scheduler, distribution)
    val previews = new SourcePreviewService(scheduler)
    val edits = new RoundMembershipService(scheduler)
  }

  // ── fixture ────────────────────────────────────────────────────────────────

  /** Files 1-4 small (0.8 Mpx), 5 and up large (6 Mpx). */
  private def images(ids: Seq[Long]): Seq[Image] =
    ids.map(i =>
      Image(i, s"File:Image$i.jpg", None, None, if (i <= 4) 1000 else 3000, if (i <= 4) 800 else 2000,
        Some(s"14-101-$i")))

  private def addImages(contest: ContestJury, ids: Seq[Long]): Unit = {
    val imgs = images(ids)
    imageDao.batchInsert(imgs)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, imgs)
  }

  /** A contest of `n` files, three jurors and an admin. */
  private def contestOf(n: Int = 12): (ContestJury, Seq[User], User) = {
    implicit val contest: ContestJury = createContests(10).head
    addImages(contest, (1 to n).map(_.toLong))
    (contest, createUsers("jury", 1, 2, 3).sortBy(_.getId), createUsers("admin", 200).head)
  }

  /** A yes/no round of every contest file, every file to every juror, distributed and open. */
  private def openRound(s: Setup, contest: ContestJury, jurors: Seq[User], name: String = "R",
      edit: Round => Round = identity): Long =
    s.rounds.createNewRound(edit(Round(None, 0, Some(name), contest.getId, active = true, rates = Round.binaryRound)),
      jurors.map(_.getId)).getId

  private def round(id: Long): Round = Round.findById(id).get

  /** `stored` with `edit`'s filters and its upload-date rule (the edit's window: the stored one unless it sets another). */
  private def proposed(stored: Round, edit: Round => Round): Round = {
    val edited = edit(stored)
    val canonical = RoundService.withFilters(stored, edited).copy(uploadWindow = edited.uploadWindow)
      .withFixedCategories.withCanonicalCategoryRule
    canonical.withExplicitTopOrder(RoundDistributionHandler.previousRounds(canonical).exists(_.isBinary))
  }

  /** A done preview of `edit` on round `r`. */
  private def previewOf(s: Setup, r: Long, edit: Round => Round, mode: String = "all", by: User): Job = {
    val job = s.previews.start(proposed(round(r), edit), mode, by.id).asInstanceOf[SourcePreviewService.Started].job
    val done = JobJdbc.findById(job.id).get
    require(done.status == JobStatus.Done, s"preview ${job.id}: ${done.status} ${done.failure}")
    done
  }

  private def started(outcome: RoundMembershipService.Outcome): Job = outcome match {
    case RoundMembershipService.Started(job) => JobJdbc.findById(job.id).get
    case other                               => throw new IllegalStateException(s"not started: $other")
  }

  private def rows(r: Long): Seq[(Long, String, Option[String])] =
    sql"SELECT page_id, status, dq_code FROM round_image WHERE round_id = $r ORDER BY page_id"
      .map(rs => (rs.long(1), rs.string(2), rs.stringOpt(3))).list()

  private def votes(r: Long): Seq[(Long, Long, Long, Int)] =
    sql"SELECT id, page_id, jury_id, rate FROM vote WHERE round_id = $r ORDER BY id".map(rs =>
      (rs.long(1), rs.long(2), rs.long(3), rs.int(4))).list()

  private def aside(r: Long): Seq[(Long, Long, Long, Int)] =
    sql"SELECT id, page_id, jury_id, rate FROM vote_aside WHERE round_id = $r ORDER BY id".map(rs =>
      (rs.long(1), rs.long(2), rs.long(3), rs.int(4))).list()

  /** The round's active flag, freeze count, saved flag and status. */
  private def roundState(r: Long): (Boolean, Int, Option[Boolean], String) =
    sql"SELECT active, freeze_count, active_before_freeze, status FROM round WHERE id = $r"
      .map(rs => (rs.boolean(1), rs.int(2), rs.booleanOpt(3), rs.string(4))).single().get

  private val OpenState = (true, 0, None, Round.Status.Active)
  private val StoppedState = (false, 0, None, Round.Status.Paused)

  private def stop(r: Long): Unit = require(Round.setActiveGuarded(r, active = false))

  private def ins(r: Long): Seq[Long] = rows(r).filter(_._2 == RoundImageJdbc.Status.In).map(_._1)
  private def sourceDq(r: Long): Seq[Long] = rows(r).filter(_._3.contains(RoundImageJdbc.DqCode.Source)).map(_._1)

  private def changes(r: Long): Seq[(String, Option[String], Option[String])] =
    sql"""SELECT kind, JSON_UNQUOTE(JSON_EXTRACT(detail, '$$.path')), comment FROM contest_change
          WHERE JSON_EXTRACT(detail, '$$.round') = $r ORDER BY id"""
      .map(rs => (rs.string(1), rs.stringOpt(2), rs.stringOpt(3))).list()

  private def fills(r: Long): Seq[Job] =
    sql"SELECT id FROM job WHERE kind = ${RoundDistributionHandler.Kind} AND subject_id = $r ORDER BY id"
      .map(_.long(1)).list().flatMap(JobJdbc.findById(_)).filter(RoundDistributionHandler.fillOnly)

  private def cast(r: Long, page: Long, juror: User, rate: Int = 1): Unit =
    DB.autoCommit(implicit autoSession =>
      sql"UPDATE vote SET rate = $rate WHERE round_id = $r AND page_id = $page AND jury_id = ${juror.getId}"
        .update(): Unit)

  /** Votes cast on files 2 (voted, to leave) and 6 (stays), and the edit leaving files 1-4 out. */
  private val minSize: Round => Round = _.copy(minMpx = Some(1))

  // ── the apply ──────────────────────────────────────────────────────────────

  "applying a previewed change" should {

    "remove exactly the preview's unvoted removals with `keep`, keep the voted one, and add the preview's added" in {
      val s = new Setup()
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      VoteJdbc.rate(2, jurors.head.getId, r, 1)
      VoteJdbc.rate(6, jurors(1).getId, r, -1)
      addImages(contest, Seq(13L, 14L))
      val pv = previewOf(s, r, minSize, by = admin)
      val pst = SourcePreview.stateOf(pv)
      val votesBefore = votes(r)
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "  Wrong size  "))
      val st = RoundMembershipHandler.stateOf(job)
      val fill = fills(r).last
      (job.status === JobStatus.Done) and
        (pst.diff.ids(Category.Unvoted) === Seq(1L, 3L, 4L)) and (pst.diff.ids(Category.Voted) === Seq(2L)) and
        (pst.votedCast === 1L) and (sourceDq(r) === pst.diff.ids(Category.Unvoted)) and
        (rows(r).find(_._1 == 2L).map(_._2) must beSome(RoundImageJdbc.Status.In)) and
        // their open tasks aside, never deleted; the others' votes as they were
        (aside(r).map(_._2).distinct.sorted === Seq(1L, 3L, 4L)) and (aside(r).size === 9) and
        (votesBefore.filterNot(v => Set(1L, 3L, 4L).contains(v._2)).forall(votes(r).contains) must beTrue) and
        (RoundDistributionHandler.imagesAdded(fill) === pst.diff.count(Category.Added)) and
        (ins(r) must contain(allOf(13L, 14L))) and
        (st.counts === MembershipCounts(unvoted = 3, keptVoted = 1, votesAside = 9)) and
        (round(r).minMpx must beSome(1)) and (roundState(r) === OpenState) and
        (RoundImageInvariants.violations(r) must beEmpty) and
        (changes(r).last === ((ContestChangeJdbc.RoundFiltersReapplied, Some(RoundChanges.Path.SourceEdit),
          Some("Wrong size")))) and
        (st.sourceVersion === DistributionSource.currentSource(r).map(_._1))
    }

    "with `disqualify`, set the voted removal aside too, its votes kept with their rates" in {
      val s = new Setup()
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      VoteJdbc.rate(2, jurors.head.getId, r, 1)
      val pv = previewOf(s, r, minSize, by = admin)
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("disqualify"), "Wrong size"))
      (job.status === JobStatus.Done) and (sourceDq(r) === Seq(1L, 2L, 3L, 4L)) and
        (aside(r).filter(_._2 == 2L).map(v => v._3 -> v._4).toSet must contain(jurors.head.getId -> 1)) and
        (RoundMembershipHandler.stateOf(job).counts.voted === 1L) and (RoundImageInvariants.violations(r) must beEmpty)
    }

    "be refused without a reason, without the voted choice, and for another round's preview, writing nothing" in {
      val s = new Setup()
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      val other = openRound(s, contest, jurors, "Other")
      VoteJdbc.rate(2, jurors.head.getId, r, 1)
      val pv = previewOf(s, r, minSize, by = admin)
      val before = rows(r)
      def key(o: RoundMembershipService.Outcome) = o match {
        case RoundMembershipService.Refused(k, _) => k
        case other                                => other.toString
      }
      (key(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "   ")) === RoundMembershipHandler.ReasonKey) and
        (key(
          s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "x" * 256)) === RoundMembershipHandler.ReasonKey) and
        (key(s.edits.applySourceEdit(admin, r, pv.id, None, "Why")) === RoundMembershipHandler.VotedChoiceKey) and
        (key(
          s.edits.applySourceEdit(admin, other, pv.id, Some("keep"), "Why")) === RoundMembershipHandler.PreviewKey) and
        (rows(r) === before) and
        (sql"SELECT COUNT(*) FROM job WHERE kind = ${RoundMembershipHandler.Kind}".map(_.int(1)).single() must beSome(0))
    }

    "refuse, writing nothing: a busy round, one not editable, a stale preview (newer, changed settings), no jury" in {
      val s = new Setup()
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      addImages(contest, Seq(13L))
      def key(o: RoundMembershipService.Outcome) = o match {
        case RoundMembershipService.Refused(k, _) => k
        case other                                => other.toString
      }
      def apply(pv: Job) = key(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
      val before = (rows(r), votes(r), round(r).minMpx)
      val pv = previewOf(s, r, minSize, by = admin)
      // a job of the round's key (a juror being added)
      val held = DB.localTx(implicit autoSession => sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id,
        dedupe_key, status, params, state) VALUES (${RoundRebalanceHandler.Kind}, ${contest.getId}, 'round', $r,
        ${RoundDistributionHandler.dedupeKey(r)}, 'queued', '{}', '{}')""".updateAndReturnGeneratedKey())
      val busy = apply(pv)
      DB.autoCommit(implicit autoSession => sql"UPDATE job SET status = 'cancelled' WHERE id = $held".update())
      // finalized
      DB.autoCommit(implicit autoSession => sql"UPDATE round SET status = 'finalized' WHERE id = $r".update())
      val finalized = apply(pv)
      DB.autoCommit(implicit autoSession => sql"UPDATE round SET status = 'active' WHERE id = $r".update())
      // no active juror: the added file has no one to go to
      DB.autoCommit(implicit autoSession => sql"UPDATE round_user SET active = FALSE WHERE round_id = $r".update())
      val noJury = apply(pv)
      DB.autoCommit(implicit autoSession => sql"UPDATE round_user SET active = TRUE WHERE round_id = $r".update())
      // its settings changed since the preview
      DB.localTx(implicit autoSession => Round.updateFilters(r, round(r).copy(minImageSize = Some(100))))
      val changed = apply(pv)
      DB.localTx(implicit autoSession => Round.updateFilters(r, round(r).copy(minImageSize = None)))
      // a newer preview
      previewOf(s, r, minSize, by = admin)
      val newer = apply(pv)
      (busy === RoundMembershipHandler.BusyKey) and (finalized === RoundMembershipHandler.NotEditableKey) and
        (noJury === RoundMembershipHandler.JuryKey) and (changed === RoundMembershipHandler.StaleKey) and
        (newer === RoundMembershipHandler.StaleKey) and ((rows(r), votes(r), round(r).minMpx) === before) and
        (sql"SELECT COUNT(*) FROM job WHERE kind = ${RoundMembershipHandler.Kind}".map(_.int(1)).single() must beSome(0))
    }

    "refuse while a round it leaves out is being distributed" in {
      val s = new Setup()
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      val x = openRound(s, contest, jurors, "X")
      val pv = previewOf(s, r, _.copy(excludeRounds = Seq(x)), by = admin)
      DB.localTx(implicit autoSession => sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key,
        status, params, state) VALUES (${RoundDistributionHandler.Kind}, ${contest.getId}, 'round', $x,
        ${RoundDistributionHandler.dedupeKey(x)}, 'queued', '{"mode": "fill"}', '{}')""".update())
      s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why") ===
        RoundMembershipService.Refused(RoundMembershipHandler.ExcludedBusyKey + RoundMembershipHandler.NamedSuffix,
          Seq("X"))
    }

    "take `keep` whatever is posted when the preview has no voted removal" in {
      val s = new Setup()
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      val pv = previewOf(s, r, minSize, by = admin)
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("disqualify"), "Why"))
      (job.status === JobStatus.Done) and (RoundMembershipHandler.votedOf(job) === RoundMembershipHandler.Voted.Keep)
    }

    "be refused when a file it would remove got a vote since the preview, before the apply: no job, nothing written" in {
      val s = new Setup()
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      val pv = previewOf(s, r, minSize, by = admin)
      cast(r, 3, jurors.head)
      val before = (rows(r), votes(r), round(r).minMpx, changes(r))
      (s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why") ===
        RoundMembershipService.Refused(RoundMembershipHandler.StaleKey)) and
        (SourcePreview.staleness(pv, round(r)) === Seq(SourcePreview.Stale.Votes)) and
        ((rows(r), votes(r), round(r).minMpx, changes(r)) === before) and
        (sql"SELECT COUNT(*) FROM job WHERE kind = ${RoundMembershipHandler.Kind}".map(_.int(1)).single() must beSome(0))
    }

    "end out of date when a file it would remove got a vote since the preview, found at its pause or its commit: " +
      "Done, nothing changed, the round back as it was, the change log entry, no Retry and no half-applied change" in {
        // the vote cast once the job runs: after "uploads" ("pause" finds it, nothing frozen yet), after "pause"
        // ("commit" finds it in the recheck's digests, the round frozen meanwhile), or after the recheck's "members"
        // (its digests as they were: "commit" reads the removals' votes again); the round open, and stopped
        Seq(false, true).flatMap(stopped =>
          Seq(RoundMembershipHandler.Phase.Uploads, RoundMembershipHandler.Phase.Pause,
            RoundMembershipHandler.Phase.Members).map(stopped -> _)).map { case (stopped, at) =>
          SharedTestDb.truncateAll()
          val s = new Setup()
          val (contest, jurors, admin) = contestOf()
          val r = openRound(s, contest, jurors)
          if (stopped) stop(r)
          val pv = previewOf(s, r, minSize, by = admin)
          val before = (rows(r), aside(r), round(r).minMpx, DistributionSource.currentSource(r), fills(r).size)
          s.membership.afterPhases(at) = () => cast(r, 3, jurors.head)
          val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
          val st = RoundMembershipHandler.stateOf(job)
          val label = s"stopped=$stopped vote after $at"
          (job.status aka label must_== JobStatus.Done) and (job.failure must beNone) and
            (RoundMembershipHandler.outOfDate(job) aka label must beSome(Seq(SourcePreview.Stale.Votes))) and
            (st.committed must beFalse) and (st.frozen must beEmpty) and
            ((rows(r), aside(r), round(r).minMpx, DistributionSource.currentSource(r), fills(r).size) === before) and
            (votes(r).exists(v => v._2 == 3L && v._3 == jurors.head.getId && v._4 == 1) must beTrue) and
            (roundState(r) aka label must_== (if (stopped) StoppedState else OpenState)) and
            (changes(r).last === ((ContestChangeJdbc.RoundFiltersReapplied, Some(RoundChanges.Path.SourceEditOutOfDate),
              Some("Why")))) and
            (changes(r).map(_._2) must not(contain(beSome(RoundChanges.Path.SourceEdit)))) and
            (RoundMembershipHandler.halfApplied(r) must beNone) and
            (RoundMembershipHandler.abandonOffered(job) must beFalse) and
            (s.scheduler.retry(job.id).left.map(_.messageKey) must beLeft("job.retry.not.failed")) and
            (RoundImageInvariants.violations(r) must beEmpty)
        }.reduce(_ and _)
      }

    "hold its pause back while a vote is in progress, which commits first; refuse a vote once the round is paused " +
      "(the airtight pause, the maintainer's decision of 2026-12-01)" in {
        val s = new Setup()
        val (contest, jurors, admin) = contestOf()
        val r = openRound(s, contest, jurors)
        val pv = previewOf(s, r, minSize, by = admin)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        implicit val ec: scala.concurrent.ExecutionContext = scala.concurrent.ExecutionContext.fromExecutor(pool)
        try {
          // after the pause's commit, the round frozen: a vote on file 8 (it stays) is refused, paused
          @volatile var afterPause: Option[Either[Round.VoteGate, Int]] = None
          s.membership.afterPhases(RoundMembershipHandler.Phase.Pause) = () =>
            afterPause = Some(VoteJdbc.rateIfOpen(8, jurors(1).getId, r, 1, PageRates))
          // a vote on file 7 (it stays), past its gate (the round share-locked) when the apply is confirmed
          val ready = new java.util.concurrent.CountDownLatch(1)
          val go = new java.util.concurrent.CountDownLatch(1)
          val voting = scala.concurrent.Future(DB.localTx { tx =>
            Round.voteGate(r, PageRates)(tx) must_=== Round.VoteGate.Open
            ready.countDown()
            go.await(30, java.util.concurrent.TimeUnit.SECONDS)
            VoteJdbc.rate(7, jurors.head.getId, r, 1)(tx)
          })
          ready.await(30, java.util.concurrent.TimeUnit.SECONDS) must beTrue
          val applying = scala.concurrent.Future(started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why")))
          (LockWaits.lockWait(applying) === "LOCK WAIT") and {
            go.countDown()
            val voted = scala.concurrent.Await.result(voting, 30.seconds)
            val job = scala.concurrent.Await.result(applying, 60.seconds)
            (voted === 1) and (job.status === JobStatus.Done) and
              (afterPause must beSome(Left(Round.VoteGate.Paused))) and
              (votes(r).collect { case (_, 7L, j, rate) if j == jurors.head.getId => rate } === Seq(1)) and
              (votes(r).collect { case (_, 8L, j, rate) if j == jurors(1).getId => rate } === Seq(0)) and
              (roundState(r) === OpenState)
          }
        } finally pool.shutdownNow(): Unit
      }

    "end out of date at its commit on the recheck's own reading of its removals' work: a vote after the recheck " +
      "(votes), a voted removal's vote cleared (the files), the preview's kept ids not involved" in {
        // the preview's kept "no votes" ids cleared (its digests kept): only the commit's read of the recheck's
        // removals (changedSinceRecheck) can tell; the round open, and stopped
        Seq(false, true).flatMap(stopped => Seq("vote", "clear").map(stopped -> _)).map { case (stopped, what) =>
          SharedTestDb.truncateAll()
          val s = new Setup()
          val (contest, jurors, admin) = contestOf()
          val r = openRound(s, contest, jurors)
          // file 2 voted: a voted removal
          VoteJdbc.rate(2, jurors.head.getId, r, 1)
          if (stopped) stop(r)
          val pv = previewOf(s, r, minSize, by = admin)
          DB.autoCommit(implicit autoSession =>
            sql"""UPDATE job SET state = JSON_SET(state, '$$.diff.categories.unvoted.ids',
          JSON_ARRAY()) WHERE id = ${pv.id}""".update())
          val cleared = JobJdbc.findById(pv.id).get
          val before = (rows(r), aside(r), round(r).minMpx, DistributionSource.currentSource(r))
          s.membership.afterPhases(RoundMembershipHandler.Phase.Members) = () =>
            if (what == "vote") cast(r, 3, jurors.head) else cast(r, 2, jurors.head, 0)
          val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
          val label = s"stopped=$stopped $what after the recheck"
          (SourcePreview.stateOf(cleared).diff.ids(Category.Unvoted) must beEmpty) and
            (SourcePreview.stateOf(cleared).diff.count(Category.Unvoted) === 3L) and
            (job.status aka label must_== JobStatus.Done) and
            (RoundMembershipHandler.outOfDate(job) aka label must beSome(
              Seq(if (what == "vote") SourcePreview.Stale.Votes else SourcePreview.Stale.Files))) and
            (RoundMembershipHandler.stateOf(job).committed must beFalse) and
            ((rows(r), aside(r), round(r).minMpx, DistributionSource.currentSource(r)) === before) and
            (roundState(r) aka label must_== (if (stopped) StoppedState else OpenState))
        }.reduce(_ and _)
      }

    "after ending out of date, preview again and apply that: the newly voted file stays as a voted one" in {
      val s = new Setup()
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      val pv = previewOf(s, r, minSize, by = admin)
      s.membership.afterPhases(RoundMembershipHandler.Phase.Pause) = () => cast(r, 3, jurors.head)
      val stale = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
      val again = previewOf(s, r, minSize, by = admin)
      val applied = started(s.edits.applySourceEdit(admin, r, again.id, Some("keep"), "Again"))
      (RoundMembershipHandler.outOfDate(stale) must beSome) and
        (SourcePreview.stateOf(again).diff.ids(Category.Voted) === Seq(3L)) and
        (applied.status === JobStatus.Done) and (RoundMembershipHandler.outOfDate(applied) must beNone) and
        (sourceDq(r) === Seq(1L, 2L, 4L)) and (ins(r) must contain(3L)) and (roundState(r) === OpenState) and
        (changes(r).map(_._2).flatten.takeRight(2) ===
          Seq(RoundChanges.Path.SourceEditOutOfDate, RoundChanges.Path.SourceEdit))
    }

    "end out of date when the round's settings changed after it was queued: found at its pause" in {
      val s = new Setup()
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      val pv = previewOf(s, r, minSize, by = admin)
      s.membership.afterPhases(RoundMembershipHandler.Phase.Uploads) = () =>
        DB.localTx(implicit autoSession => Round.updateFilters(r, round(r).copy(minImageSize = Some(100))))
      val before = (rows(r), votes(r))
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
      (job.status === JobStatus.Done) and
        (RoundMembershipHandler.outOfDate(job) must beSome(Seq(SourcePreview.Stale.Settings))) and
        ((rows(r), votes(r)) === before) and (round(r).minMpx must beNone) and
        (round(r).minImageSize must beSome(100)) and
        (roundState(r) === OpenState) and (changes(r).last._2 must beSome(RoundChanges.Path.SourceEditOutOfDate))
    }

    "never lose a vote that lands between a window's read and its lock: kept whatever the voted choice, listed (Q1)" in {
      Seq("keep", "disqualify").map { voted =>
        SharedTestDb.truncateAll()
        val s = new Setup()
        val (contest, jurors, admin) = contestOf()
        val r = openRound(s, contest, jurors)
        // a voted removal (file 2), so that the voted choice applies
        VoteJdbc.rate(2, jurors.head.getId, r, 1)
        val pv = previewOf(s, r, minSize, by = admin)
        s.membership.atLock = Some(ids => if (ids.contains(3L)) { s.membership.atLock = None; cast(r, 3, jurors(2)) })
        val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some(voted), "Why"))
        val st = RoundMembershipHandler.stateOf(job)
        val kept = voted == "keep"
        (job.status aka voted must_== JobStatus.Done) and (st.counts.votedAfterCheck === 1L) and
          (st.votedAfter.ids === Seq(3L)) and
          // file 2, voted at the check, as chosen; file 3 stays either way, its vote in the round
          (st.counts.keptVoted === (if (kept) 1L else 0L)) and (st.counts.voted === (if (kept) 0L else 1L)) and
          (rows(r).find(_._1 == 3L).map(_._2) must beSome(RoundImageJdbc.Status.In)) and
          (votes(r).exists(v => v._2 == 3L && v._3 == jurors(2).getId && v._4 == 1) must beTrue) and
          (sourceDq(r) === (if (kept) Seq(1L, 4L) else Seq(1L, 2L, 4L))) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }.reduce(_ and _)
    }

    "leave an already-disqualified extra disqualified, with its own code" in {
      val s = new Setup()
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      DB.localTx { implicit autoSession =>
        sql"UPDATE round_image SET added_how = 'manual' WHERE round_id = $r AND page_id = 2".update()
        RoundWrites.lock(Seq(r))
        val prior = RoundImageJdbc.statuses(r, Seq(2L))
        ImageJdbc.moveVotesAsideInRound(r, Seq(2L))
        RoundImageJdbc.disqualify(r, Map(2L -> "by hand"), RoundImageJdbc.DqCode.Manual, None, prior)
      }
      val pv = previewOf(s, r, minSize, by = admin)
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
      (job.status === JobStatus.Done) and
        (rows(r).find(_._1 == 2L) must beSome((2L, RoundImageJdbc.Status.Dq, Some(RoundImageJdbc.DqCode.Manual)))) and
        (sourceDq(r) === Seq(1L, 3L, 4L))
    }

    "pause the round for its jurors while it runs: the paused page and round_paused, not a refusal" in {
      val s = new Setup(chunkRows = 3)
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      val pv = previewOf(s, r, minSize, by = admin)
      val juror = User.findInContest(jurors.head.getId, contest.getId).get
      val seen = mutable.Buffer.empty[(Boolean, Boolean)]
      s.membership.afterPhase = Some(RoundMembershipHandler.Phase.Commit -> (() =>
        seen += ((Round.isPaused(r), new GalleryService().pausedFor(juror, round(r))))))
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
      (job.status === JobStatus.Done) and (seen.toSeq === Seq((true, true))) and (Round.isPaused(r) must beFalse) and
        (roundState(r) === OpenState)
    }

    "add through its follow-up exactly the preview's added files, a top N's replacements of disqualified files included (D17)" in {
      val s = new Setup()
      val (contest, jurors, admin) = contestOf()
      val p = openRound(s, contest, jurors, "P")
      // file 12 three yes, 11 two, 10 one: the top 3; the rest none
      for ((page, yes) <- Seq(12L -> 3, 11L -> 2, 10L -> 1); j <- jurors.take(yes)) VoteJdbc.rate(page, j.getId, p, 1)
      val r = openRound(s, contest, jurors, "R", _.copy(previous = Some(p.toString), topImages = Some(3)))
      val before = ins(r)
      // file 12 disqualified by hand: a re-apply's ranking (and the preview's) gives its place to the next file
      DB.localTx { implicit autoSession =>
        RoundWrites.lock(Seq(r))
        val prior = RoundImageJdbc.statuses(r, Seq(12L))
        ImageJdbc.moveVotesAsideInRound(r, Seq(12L))
        RoundImageJdbc.disqualify(r, Map(12L -> "by hand"), RoundImageJdbc.DqCode.Manual, None, prior)
      }
      val pv = previewOf(s, r, identity, mode = "previous", by = admin)
      val pst = SourcePreview.stateOf(pv)
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
      val fill = fills(r).last
      (before === Seq(10L, 11L, 12L)) and (pst.diff.count(Category.Added) === 1L) and
        (pst.diff.count(Category.AddedReplacing) === 1L) and (job.status === JobStatus.Done) and
        (fill.createdBy === admin.id) and (RoundDistributionHandler.skipDq(fill) must beTrue) and
        (RoundDistributionHandler.imagesAdded(fill) === 1L) and
        (ins(r).toSet === Set(10L, 11L) ++ pst.diff.ids(Category.Added)) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "keep a member whose first upload is still not checked only if it passes every other rule" in {
      val s = new Setup()
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      val inside = java.time.Instant.parse("2026-05-10T12:00:00Z").toEpochMilli
      val early = java.time.Instant.parse("2026-04-10T12:00:00Z").toEpochMilli
      DB.autoCommit { implicit autoSession =>
        sql"UPDATE images SET first_upload_ms = $inside, first_upload_checked = TRUE".update()
        sql"UPDATE images SET first_upload_ms = $early WHERE page_id = 10".update()
        sql"UPDATE images SET first_upload_ms = NULL, first_upload_checked = FALSE WHERE page_id IN (2, 11)".update()
      }
      val may = org.intracer.wmua.UploadWindow.of(org.intracer.wmua.UploadWindow.Custom,
        java.time.LocalDate.of(2026, 5, 1), java.time.LocalDate.of(2026, 5, 31), java.time.ZoneId.of("Europe/Kyiv"))
      DB.localTx(implicit autoSession => Round.updateFilters(r, round(r).copy(uploadWindow = Some(may))))
      // file 2 (small) fails the size rule too: an ordinary removal; file 11 passes every other rule: kept
      val pv = previewOf(s, r, minSize, by = admin)
      val pst = SourcePreview.stateOf(pv)
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
      (pst.diff.ids(Category.Unchecked) === Seq(11L)) and
        (pst.diff.ids(Category.Unvoted) === Seq(1L, 2L, 3L, 4L, 10L)) and
        (job.status === JobStatus.Done) and (sourceDq(r) === Seq(1L, 2L, 3L, 4L, 10L)) and
        (ins(r) must contain(11L)) and
        (RoundMembershipHandler.stateOf(job).counts.keptUnchecked === 1L)
    }

    "look first uploads up on Commons before the recheck, and fail before the pause when Commons answers none" in {
      val (contest, jurors, admin) = contestOf()
      val plain = new Setup()
      val r = openRound(plain, contest, jurors)
      val inside = java.time.Instant.parse("2026-05-10T12:00:00Z")
      DB.autoCommit { implicit autoSession =>
        sql"UPDATE images SET first_upload_ms = ${inside.toEpochMilli}, first_upload_checked = TRUE".update()
        sql"UPDATE images SET first_upload_ms = NULL, first_upload_checked = FALSE WHERE page_id = 11".update()
      }
      val may = org.intracer.wmua.UploadWindow.of(org.intracer.wmua.UploadWindow.Custom,
        java.time.LocalDate.of(2026, 5, 1), java.time.LocalDate.of(2026, 5, 31), java.time.ZoneId.of("Europe/Kyiv"))
      DB.localTx(implicit autoSession => Round.updateFilters(r, round(r).copy(uploadWindow = Some(may))))
      // the preview's Commons doesn't answer: file 11 kept as not checked
      val pv = previewOf(plain, r, minSize, by = admin)
      def file11 = services.imports.FakeFile(images(Seq(11L)).head,
        firstUpload = Some(services.imports.CommonsSource.FirstUpload(Some(inside), Some("Uploader"))))
      // Commons down for the apply: failed at its lookup, the round never paused, nothing changed
      val down = new services.imports.FakeCommonsSource(Seq(file11))
      down.failFirstUploadBatches = Set(1, 2, 3)
      val before = rows(r)
      val failed = started(new Setup(commons = down).edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
      val atFailure = (failed.status === JobStatus.Failed) and
        (failed.failure.map(_.key) must beSome(services.imports.FirstUploadBackfillHandler.FailedKey)) and
        (RoundMembershipHandler.stateOf(failed).frozen must beEmpty) and (roundState(r) === OpenState) and
        (rows(r) === before)
      // Commons answers: recorded by the apply's lookup, file 11 now passes and stays; the removals as previewed
      val up = new Setup(commons = new services.imports.FakeCommonsSource(Seq(file11)))
      val job = started(up.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
      val checked = sql"SELECT first_upload_checked FROM images WHERE page_id = 11".map(_.boolean(1)).single()
      atFailure and (SourcePreview.stateOf(pv).diff.ids(Category.Unchecked) === Seq(11L)) and
        (job.status === JobStatus.Done) and (checked must beSome(true)) and (sourceDq(r) === Seq(1L, 2L, 3L, 4L)) and
        (ins(r) must contain(11L)) and (RoundMembershipHandler.stateOf(job).counts.keptUnchecked === 0L)
    }

    "count a criteria mark as work, its mark following the vote aside" in {
      val s = new Setup()
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors, edit = _.copy(rates = Round.ratesById(10), criterionIds = Seq(1L, 2L)))
      val vote = VoteJdbc.findBy(3, jurors.head.getId, r).get
      CriteriaRate.updateRate(vote.getId, 1L, 7) must beTrue
      val pv = previewOf(s, r, minSize, by = admin)
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("disqualify"), "Why"))
      val mark =
        sql"SELECT rate FROM criteria_rate WHERE vote_id = ${vote.getId} AND criterion_id = 1".map(_.int(1)).single()
      (SourcePreview.stateOf(pv).diff.ids(Category.Voted) === Seq(3L)) and (job.status === JobStatus.Done) and
        (aside(r).map(_._1) must contain(vote.getId)) and (votes(r).map(_._1) must not(contain(vote.getId))) and
        (mark must beSome(7)) and (sourceDq(r) === Seq(1L, 2L, 3L, 4L))
    }

    "end out of date at its commit when a file left the round's source since the preview (no vote involved)" in {
      val s = new Setup()
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      val pv = previewOf(s, r, minSize, by = admin)
      // file 6 leaves the contest's category: it would be removed too, which the preview didn't show
      DB.autoCommit(implicit autoSession => sql"DELETE FROM category_members WHERE page_id = 6".update())
      val before = (rows(r), votes(r), round(r).minMpx)
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
      (job.status === JobStatus.Done) and
        (RoundMembershipHandler.outOfDate(job) must beSome(Seq(SourcePreview.Stale.Files))) and
        ((rows(r), votes(r), round(r).minMpx) === before) and (roundState(r) === OpenState) and
        (RoundMembershipHandler.halfApplied(r) must beNone)
    }
  }

  // ── a start or stop saved while the apply holds the round (F11) ───────────────

  "a Start or Stop saved while the apply holds the round [F11]" should {

    "be saved for the job's end, the apply going on to its end, the round ending as last set" in {
      Seq(true, false).map { startedMeanwhile =>
        SharedTestDb.truncateAll()
        val s = new Setup(chunkRows = 3)
        val (contest, jurors, admin) = contestOf()
        val r = openRound(s, contest, jurors)
        if (startedMeanwhile) stop(r)
        val pv = previewOf(s, r, minSize, by = admin)
        val outcomes = mutable.Buffer.empty[Round.StartStop]
        // after "pause" committed, the round held by the job: the Rounds page's Start or Stop
        s.membership.afterPhase = Some(RoundMembershipHandler.Phase.Pause -> (() =>
          outcomes += Round.setActiveOutcome(r, active = startedMeanwhile, admin.id)))
        val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
        (job.status aka s"started=$startedMeanwhile" must_== JobStatus.Done) and
          (outcomes.toSeq === Seq(Round.StartStop.SavedForJob)) and (round(r).minMpx must beSome(1)) and
          (roundState(r) === (if (startedMeanwhile) OpenState else StoppedState)) and
          (RoundImageInvariants.violations(r) must beEmpty) and
          (changes(r).map(_._2) must contain(Some(if (startedMeanwhile) RoundChanges.Path.StartDuringJob
          else RoundChanges.Path.StopDuringJob)))
      }.reduce(_ and _)
    }
  }

  "a Stop saved while the apply holds the round, then a failure or a Cancel [F11]" should {

    "be kept: failed before its commit, failed after it, or cancelled before it, the round ends stopped" in {
      Seq("crash before commit", "failure after commit", "cancel before commit").map { path =>
        SharedTestDb.truncateAll()
        val s = new Setup(chunkRows = 3)
        val (contest, jurors, admin) = contestOf()
        val r = openRound(s, contest, jurors)
        val pv = previewOf(s, r, minSize, by = admin)
        val outcomes = mutable.Buffer.empty[Round.StartStop]
        if (path.startsWith("crash")) s.membership.crashAt = Some(RoundMembershipHandler.Phase.Commit)
        // the second "remove" window, after the commit (as the half-applied specs fail it)
        if (path.startsWith("failure")) s.membership.failAtRemove = Some(2)
        // after "pause" committed, the round held by the job: the Rounds page's Stop (and the job page's Cancel)
        s.membership.afterPhase = Some(RoundMembershipHandler.Phase.Pause -> (() => {
          outcomes += Round.setActiveOutcome(r, active = false, admin.id)
          if (path.startsWith("cancel"))
            s.scheduler.cancel(
              sql"SELECT id FROM job WHERE kind = ${RoundMembershipHandler.Kind}".map(_.long(1)).single().get)
        }))
        val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
        (job.status aka path must_== (if (path.startsWith("cancel")) JobStatus.Cancelled else JobStatus.Failed)) and
          (RoundMembershipHandler.stateOf(job).committed aka path must_== path.startsWith("failure")) and
          (outcomes.toSeq === Seq(Round.StartStop.SavedForJob)) and (roundState(r) aka path must_== StoppedState) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }.reduce(_ and _)
    }
  }

  // ── a later round ──────────────────────────────────────────────────────────

  "a later round taking the round's files" should {

    "be untouched, refuse the apply while it has a job, be refused a fill while the apply runs, and skip the files that left" in {
      val s = new Setup(chunkRows = 3)
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      // file 9 has a yes now; files 3 and 10 get theirs after the later round is made
      VoteJdbc.rate(9, jurors.head.getId, r, 1)
      val later = openRound(s, contest, jurors, "S", _.copy(previous = Some(r.toString), prevSelectedBy = Some(1)))
      // the later round's creation closed the round: votes written as a juror's would have been before
      cast(r, 3, jurors.head)
      cast(r, 10, jurors.head)
      val laterBefore = (rows(later), votes(later), aside(later))
      val pv = previewOf(s, r, minSize, by = admin)
      // a job of the later round's key: the apply refused, nothing queued
      val held = DB.localTx(implicit autoSession =>
        sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key, status,
        params, state) VALUES (${RoundDistributionHandler.Kind}, ${contest.getId}, 'round', $later,
        ${RoundDistributionHandler.dedupeKey(later)}, 'queued', '{"mode": "fill"}', '{}')""".updateAndReturnGeneratedKey())
      val refused = s.edits.applySourceEdit(admin, r, pv.id, Some("disqualify"), "Why")
      DB.autoCommit(implicit autoSession => sql"UPDATE job SET status = 'cancelled' WHERE id = $held".update())
      // while it runs, between two steps: the later round's "Distribute new files" refused
      val whileRunning = mutable.Buffer.empty[Option[String]]
      s.membership.afterPhase = Some(RoundMembershipHandler.Phase.Commit -> (() =>
        whileRunning += (try { s.rounds.distributeNewFiles(later); None }
        catch { case e: RoundDistributionHandler.ExcludeRoundsRefused => Some(e.refusal.key) })))
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("disqualify"), "Why"))
      val untouched = (rows(later), votes(later), aside(later)) === laterBefore
      s.rounds.distributeNewFiles(later)
      (refused === RoundMembershipService.Refused(
        RoundMembershipHandler.LinkedBusyKey + RoundMembershipHandler.NamedSuffix, Seq("S"))) and
        (job.status === JobStatus.Done) and untouched and
        (whileRunning.toSeq === Seq(Some(RoundDistributionHandler.PreviousRebalancing))) and
        (sourceDq(r) must contain(3L)) and
        (rows(later).map(_._1) must contain(10L)) and (rows(later).map(_._1) must not(contain(3L)))
    }
  }

  // ── an interrupted job ─────────────────────────────────────────────────────

  "an interrupted job" should {

    "release the round on a failure in its second remove window; Retry finishes it with every count right" in {
      val s = new Setup(chunkRows = 3)
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      VoteJdbc.rate(2, jurors.head.getId, r, 1)
      val pv = previewOf(s, r, minSize, by = admin)
      val inBefore = ins(r).size
      s.membership.failAtRemove = Some(2)
      val failed = started(s.edits.applySourceEdit(admin, r, pv.id, Some("disqualify"), "Why"))
      val atFailure = (failed.status === JobStatus.Failed) and (roundState(r) === OpenState) and
        (RoundMembershipHandler.stateOf(failed).committed must beTrue) and
        // Cancel refused once the change is saved; the job as it was
        (s.scheduler.cancelOrRefuse(failed.id).left.map(_.messageKey) must beLeft(
          RoundMembershipHandler.CommittedKey)) and
        (JobJdbc.findById(failed.id).map(_.status) must beSome(JobStatus.Failed)) and
        (RoundMembershipHandler.cancellable(JobJdbc.findById(failed.id).get) must beFalse)
      val retried = s.scheduler.retry(failed.id).toOption.get
      val st = RoundMembershipHandler.stateOf(retried)
      new services.counts.RoundCountsRecompute(
        services.counts.RoundCountsRecompute.Settings(background = false, window = 2))
        .untilClean()
      atFailure and (retried.status === JobStatus.Done) and (sourceDq(r) === Seq(1L, 2L, 3L, 4L)) and
        (st.counts.left === 4L) and (ins(r).size === inBefore - 4) and (roundState(r) === OpenState) and
        (RoundImageInvariants.violations(r) must beEmpty) and (RoundCounts.drift(r) must beEmpty)
    }

    "while half applied, refuse a new preview, apply and \"Distribute new files\"; refuse its Retry once the settings changed" in {
      val s = new Setup(chunkRows = 3)
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      val pv = previewOf(s, r, minSize, by = admin)
      s.membership.failAtRemove = Some(2)
      val failed = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
      val half = RoundMembershipHandler.halfApplied(r).map(_.id)
      def refusedKey(f: => Any): Option[String] =
        try { f; None }
        catch { case e: RoundDistributionHandler.ExcludeRoundsRefused => Some(e.refusal.key) }
      val previewRefused = refusedKey(s.previews.start(proposed(round(r), minSize), "all", admin.id))
      val distributeRefused = refusedKey(s.rounds.distributeNewFiles(r))
      val applyRefused = s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why")
      // a juror's add and a reassign, their pages too (review F14): the files about to leave are not handed out
      val rebalance = new RoundRebalanceService(s.scheduler)
      val fresh = round(r)
      val jury = RoundRebalanceService.signature(rebalance.jury(fresh).jurors)
      def rebalanceKey(o: RoundRebalanceService.Outcome) = o match {
        case RoundRebalanceService.Refused(e) => Some(e.key)
        case _                                => None
      }
      val outsider = { implicit val c: ContestJury = contest; createUsers("jury", 9).head }
      val addRefused = rebalanceKey(rebalance.add(fresh, outsider.getId, admin, jury))
      val reassignRefused =
        rebalanceKey(rebalance.reassign(fresh, jurors.head.getId, admin, jury, jurors.tail.map(_.getId)))
      val addPage = rebalance.preview(fresh, outsider.getId).refusal.map(_.key)
      val reassignPage = rebalance.reassignPreview(fresh, jurors.head.getId).refusal.map(_.key)
      // its settings changed meanwhile (by hand): the Retry refused, the job still failed
      DB.localTx(implicit autoSession => Round.updateFilters(r, round(r).copy(minMpx = Some(2))))
      val retryChanged = s.scheduler.retry(failed.id)
      DB.localTx(implicit autoSession => Round.updateFilters(r, round(r).copy(minMpx = Some(1))))
      val retried = s.scheduler.retry(failed.id)
      (failed.status === JobStatus.Failed) and (half must beSome(failed.id)) and
        (previewRefused must beSome(RoundMembershipHandler.HalfAppliedKey)) and
        (distributeRefused must beSome(RoundMembershipHandler.HalfAppliedKey)) and
        (applyRefused === RoundMembershipService.Refused(RoundMembershipHandler.HalfAppliedKey,
          Seq(round(r).number.toString))) and
        (Seq(addRefused, reassignRefused, addPage, reassignPage) === Seq.fill(4)(
          Some(RoundMembershipHandler.HalfAppliedKey))) and
        (retryChanged.left.map(_.messageKey) must beLeft(RoundMembershipHandler.ChangedKey)) and
        (retried.map(_.status) must beRight(JobStatus.Done)) and (RoundMembershipHandler.halfApplied(r) must beNone) and
        (sourceDq(r) === Seq(1L, 2L, 3L, 4L))
    }

    "keep a file first voted while the round was open again after a failure, with `disqualify`; list it (Q1)" in {
      val s = new Setup(chunkRows = 3)
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      // file 2 voted at the check: disqualified as chosen; 1, 3 and 4 without votes
      VoteJdbc.rate(2, jurors.head.getId, r, 1)
      val pv = previewOf(s, r, minSize, by = admin)
      s.membership.failAtRemove = Some(2)
      val failed = started(s.edits.applySourceEdit(admin, r, pv.id, Some("disqualify"), "Why"))
      // the round is open again: a juror rates file 4, which the change was to remove as unvoted
      val reopened = roundState(r)
      cast(r, 4, jurors(1))
      val retried = s.scheduler.retry(failed.id).toOption.get
      val st = RoundMembershipHandler.stateOf(retried)
      (failed.status === JobStatus.Failed) and (reopened === OpenState) and
        (SourcePreview.stateOf(pv).diff.ids(Category.Unvoted) === Seq(1L, 3L, 4L)) and
        (retried.status === JobStatus.Done) and (sourceDq(r) === Seq(1L, 2L, 3L)) and (ins(r) must contain(4L)) and
        (votes(r).exists(v => v._2 == 4L && v._3 == jurors(1).getId && v._4 == 1) must beTrue) and
        (st.counts === MembershipCounts(unvoted = 2, voted = 1, votedAfterCheck = 1, votesAside = 9)) and
        (st.votedAfter.ids === Seq(4L)) and (RoundImageInvariants.violations(r) must beEmpty) and
        (RoundMembershipHandler.halfApplied(r) must beNone)
    }

    "remove only the recheck's removals after a Retry, whatever the previous round's votes say then" in {
      val s = new Setup(chunkRows = 3)
      val (contest, jurors, admin) = contestOf()
      val p = openRound(s, contest, jurors, "P")
      // files 7-12 one yes each; 9 and 10 a second
      for (page <- 7L to 12L) VoteJdbc.rate(page, jurors.head.getId, p, 1)
      for (page <- Seq(9L, 10L)) VoteJdbc.rate(page, jurors(1).getId, p, 1)
      val r = openRound(s, contest, jurors, "R", _.copy(previous = Some(p.toString), prevSelectedBy = Some(1)))
      // at least two yes now: 7, 8, 11 and 12 leave
      val pv = previewOf(s, r, _.copy(prevSelectedBy = Some(2)), mode = "previous", by = admin)
      s.membership.failAtRemove = Some(2)
      val failed = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
      // between the failure and the Retry, file 9 loses its second yes (the previous round released meanwhile)
      cast(p, 9, jurors(1), 0)
      val retried = s.scheduler.retry(failed.id).toOption.get
      (SourcePreview.stateOf(pv).diff.ids(Category.Unvoted) === Seq(7L, 8L, 11L, 12L)) and
        (failed.status === JobStatus.Failed) and (retried.status === JobStatus.Done) and
        (sourceDq(r) === Seq(7L, 8L, 11L, 12L)) and (ins(r) must contain(allOf(9L, 10L))) and
        (RoundMembershipHandler.stateOf(retried).removals.count === 4L)
    }

    "before its commit, refuse a Retry once a newer preview exists or the round is finalized, else check again from the pause" in {
      val s = new Setup()
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      val other = openRound(s, contest, jurors, "Other")
      // a step of its pause crashes: failed before anything was saved (an out-of-date apply ends Done instead)
      def failedOn(round: Long): Job = {
        val pv = previewOf(s, round, minSize, by = admin)
        s.membership.crashAt = Some(RoundMembershipHandler.Phase.Pause)
        val job = started(s.edits.applySourceEdit(admin, round, pv.id, Some("keep"), "Why"))
        require(job.status == JobStatus.Failed && !RoundMembershipHandler.stateOf(job).committed, s"$job")
        job
      }
      val first = failedOn(r)
      DB.autoCommit(implicit autoSession => sql"UPDATE round SET status = 'finalized' WHERE id = $r".update())
      val finalized = s.scheduler.retry(first.id)
      DB.autoCommit(implicit autoSession => sql"UPDATE round SET status = 'active' WHERE id = $r".update())
      previewOf(s, r, minSize, by = admin)
      val superseded = s.scheduler.retry(first.id)
      // the other round: the Retry checks again from the pause and applies the change
      val second = failedOn(other)
      val retried = s.scheduler.retry(second.id)
      (finalized.left.map(_.messageKey) must beLeft(RoundMembershipHandler.NotEditableKey)) and
        (superseded.left.map(_.messageKey) must beLeft(RoundMembershipHandler.SupersededKey)) and
        (retried.map(_.status) must beRight(JobStatus.Done)) and (sourceDq(other) === Seq(1L, 2L, 3L, 4L)) and
        (roundState(r) === OpenState) and (roundState(other) === OpenState)
    }

    "refuse a Cancel while it runs once the change is saved, and say so in the status JSON" in {
      val s = new Setup(chunkRows = 3)
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      val pv = previewOf(s, r, minSize, by = admin)
      implicit val messages: play.api.i18n.Messages =
        play.api.i18n.MessagesImpl(play.api.i18n.Lang("en"), new play.api.i18n.DefaultMessagesApi())
      def jobId = sql"SELECT id FROM job WHERE kind = ${RoundMembershipHandler.Kind}".map(_.long(1)).single().get
      def cancellable =
        (controllers.JobController.json(JobJdbc.findById(jobId).get, s.scheduler) \ "details" \ "cancellable")
          .asOpt[Boolean]
      val seen = mutable.Buffer.empty[(String, Option[Boolean], Option[String])]
      s.membership.afterPhases(RoundMembershipHandler.Phase.Pause) = () =>
        seen += (("pause", cancellable, None))
      s.membership.afterPhases(RoundMembershipHandler.Phase.Commit) = () =>
        seen += (("commit", cancellable, s.scheduler.cancelOrRefuse(jobId).left.toOption.map(_.messageKey)))
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
      (seen.toSeq === Seq(("pause", Some(true), None),
        ("commit", Some(false), Some(RoundMembershipHandler.CommittedKey)))) and
        (job.status === JobStatus.Done) and (sourceDq(r) === Seq(1L, 2L, 3L, 4L))
    }

    "resume frozen when another instance takes it over after its own died mid-job" in {
      val s = new Setup(chunkRows = 3)
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      val pv = previewOf(s, r, minSize, by = admin)
      // a crashed instance: a failed step leaves the state and the freezes (no cleanup ran)
      val crashing = new TestMembership(s.distribution, s.preview) {
        override def onFailed(job: Job, ctx: StepContext): play.api.libs.json.JsObject = job.state
      }
      crashing.failAtRemove = Some(2)
      val crashScheduler = TestRoundServices.inlineScheduler(s.distribution, s.preview, crashing)
      val job = started(new RoundMembershipService(crashScheduler).applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
      sql"""UPDATE job SET status = 'running', owner = 'dead-instance', heartbeat_at = NOW(3) - INTERVAL 120 SECOND
            WHERE id = ${job.id}""".update()
      val held = roundState(r)
      val bg = new JobScheduler(Seq(s.distribution, s.preview, new TestMembership(s.distribution, s.preview)),
        JobScheduler.Settings(pollInterval = 50.millis, heartbeatInterval = 200.millis, lease = 60.seconds))
      schedulers += bg
      bg.start()
      val done = bg.await(job.id, 30.seconds)
      (held === ((false, 1, Some(true), Round.Status.Active))) and (done.status === JobStatus.Done) and
        (sourceDq(r) === Seq(1L, 2L, 3L, 4L)) and (roundState(r) === OpenState) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "on Cancel before the change is saved, leave everything as before, the round back as it was" in {
      Seq(false, true).map { stopped =>
        SharedTestDb.truncateAll()
        val s = new Setup(chunkRows = 3)
        val (contest, jurors, admin) = contestOf()
        val r = openRound(s, contest, jurors)
        if (stopped) stop(r)
        val pv = previewOf(s, r, minSize, by = admin)
        val before = (rows(r), votes(r), aside(r), round(r).minMpx, DistributionSource.currentSource(r), changes(r))
        val frozenSeen = mutable.Buffer.empty[(Boolean, Int, Option[Boolean], String)]
        // after "pause" committed, the round frozen by the job
        s.membership.afterPhase = Some(RoundMembershipHandler.Phase.Pause -> (() => {
          frozenSeen += roundState(r)
          s.scheduler.cancel(
            sql"SELECT id FROM job WHERE kind = ${RoundMembershipHandler.Kind}".map(_.long(1)).single().get)
        }))
        val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
        (job.status aka s"stopped=$stopped" must_== JobStatus.Cancelled) and
          (frozenSeen.toSeq === Seq(
            (false, 1, Some(!stopped), if (stopped) Round.Status.Paused else Round.Status.Active))) and
          ((rows(r), votes(r), aside(r), round(r).minMpx, DistributionSource.currentSource(r),
            changes(r)) === before) and
          (roundState(r) === (if (stopped) StoppedState else OpenState))
      }.reduce(_ and _)
    }
  }

  // ── root's Abandon, the conflicts of interest of a dated top N, a Cancel's removal list ─────────────────────

  "root's Abandon of a change failed after saving it" should {

    "be refused to an admin and while a Retry is possible; end it as cancelled, partly applied, the round free again" in {
      val s = new Setup(chunkRows = 3)
      val (contest, jurors, admin) = contestOf()
      val root = User.create(User("Root", "root@example.com", isRoot = true))
      val r = openRound(s, contest, jurors)
      val pv = previewOf(s, r, minSize, by = admin)
      s.membership.failAtRemove = Some(2)
      val failed = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
      // a failure that needn't repeat (not a crash, nor its final check): its Retry would finish it
      DB.autoCommit(implicit autoSession =>
        sql"""UPDATE job SET error = ${services.jobs.JobError(
            RoundMembershipHandler.MissingKey, Seq(r.toString)).encode} WHERE id = ${failed.id}""".update())
      val asAdmin = s.edits.abandon(admin, failed.id, "Stuck")
      // its Retry still possible: refused
      val whileRetryable = s.edits.abandon(root, failed.id, "Stuck")
      val noReason = s.edits.abandon(root, failed.id, "  ")
      // the settings changed by hand meanwhile: no Retry possible, root abandons it
      DB.localTx(implicit autoSession => Round.updateFilters(r, round(r).copy(minMpx = Some(2))))
      val leftBefore = sourceDq(r)
      val abandoned = s.edits.abandon(root, failed.id, "Settings changed")
      val job = JobJdbc.findById(failed.id).get
      // the round's files can be changed again
      val again = s.previews.start(proposed(round(r), minSize), "all", admin.id)
      (asAdmin === RoundMembershipService.Refused(RoundMembershipHandler.AbandonRootKey)) and
        (whileRetryable === RoundMembershipService.Refused(RoundMembershipHandler.AbandonRetryKey,
          Seq(round(r).number.toString))) and
        (noReason === RoundMembershipService.Refused(RoundMembershipHandler.ReasonKey)) and
        (abandoned must beAnInstanceOf[RoundMembershipService.Started]) and (job.status === JobStatus.Cancelled) and
        (RoundMembershipHandler.stateOf(job).abandonedBy === root.id) and
        // its lists trimmed to their counts, as at Done
        (RoundMembershipHandler.stateOf(job).removals.ids must beEmpty) and
        (RoundMembershipHandler.stateOf(job).removals.count === 4L) and
        (RoundMembershipHandler.stateOf(job).unvotedAtCommit.ids must beEmpty) and
        (RoundMembershipHandler.halfApplied(r) must beNone) and (sourceDq(r) === leftBefore) and
        (leftBefore must not(beEmpty)) and
        (changes(r).last === ((ContestChangeJdbc.RoundFiltersReapplied, Some(RoundChanges.Path.SourceEditAbandoned),
          Some("Settings changed")))) and
        (again must beAnInstanceOf[SourcePreviewService.Started]) and (roundState(r) === OpenState) and
        // an abandoned job is no longer failed: a second Abandon refused
        (s.edits.abandon(root, failed.id, "Again") === RoundMembershipService.Refused(
          RoundMembershipHandler.AbandonNotKey))
    }

    "be the last resort of a failure that repeats, a Retry possible or not: a step crashing again after a Retry, " +
      "or its final check; refused after a single crash" in {
        Seq("crashed", "invariants").map { how =>
          SharedTestDb.truncateAll()
          val s = new Setup(chunkRows = 3)
          val (contest, jurors, admin) = contestOf()
          val root = User.create(User("Root", "root@example.com", isRoot = true))
          val r = openRound(s, contest, jurors)
          val pv = previewOf(s, r, minSize, by = admin)
          if (how == "crashed") s.membership.failAtRemove = Some(2)
          // its final check fails: a vote row of a file the change removed (invariant 1), after the change was saved
          else s.membership.afterPhases(RoundMembershipHandler.Phase.Remove) = () =>
            // by hand, as a broken writer would (the guarded writers refuse a vote of a disqualified file)
            DB.autoCommit(implicit autoSession =>
              sql"INSERT INTO vote (page_id, jury_id, round_id, rate) VALUES (1, ${jurors.head.getId}, $r, 0)".update(): Unit)
          val first = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
          // a single crash: refused, a Retry first; it crashes again at its next window, then Abandon is the way out
          val afterOneCrash = Option.when(how == "crashed") {
            val refused = s.edits.abandon(root, first.id, "It keeps failing")
            s.membership.failAtRemove = Some(s.membership.removes.get + 1)
            val retried = s.scheduler.retry(first.id).toOption.get
            (refused, retried)
          }
          val failed = JobJdbc.findById(first.id).get
          val retryPossible = DB.readOnly(implicit autoSession => RoundMembershipHandler.retryPossible(failed, round(r)))
          val abandoned = s.edits.abandon(root, failed.id, "It keeps failing")
          val crashSteps = afterOneCrash.map { case (refused, retried) =>
            (refused, retried.status, RoundMembershipHandler.stateOf(retried).retriesAfterCommit)
          }
          (crashSteps aka how must_== Option.when(how == "crashed")((
            RoundMembershipService.Refused(
              RoundMembershipHandler.AbandonRetryKey, Seq(round(r).number.toString)),
            JobStatus.Failed, 1))) and
            (failed.status aka how must_== JobStatus.Failed) and
            (failed.failure.map(_.key) must beSome(if (how == "crashed") services.jobs.JobError.CrashedKey
            else RoundRebalanceHandler.InvariantsKey)) and
            (retryPossible must beTrue) and (abandoned must beAnInstanceOf[RoundMembershipService.Started]) and
            (JobJdbc.findById(failed.id).map(_.status) must beSome(JobStatus.Cancelled)) and
            (RoundMembershipHandler.halfApplied(r) must beNone) and (roundState(r) === OpenState)
        }.reduce(_ and _)
      }

    "count as a last resort by the failure's key, not the phase it stopped in" in {
      val (contest, _, _) = contestOf()
      def failedWith(phase: String, error: services.jobs.JobError, retries: Int = 0): Job = {
        val state = s"""{"phase": "$phase", "committed": true, "retriesAfterCommit": $retries}"""
        val id = DB.localTx(implicit autoSession =>
          sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id,
          status, params, state, error) VALUES (${RoundMembershipHandler.Kind}, ${contest.getId}, 'round', 1,
          ${JobStatus.Failed}, '{"roundId": 1, "previewJobId": 0}', $state, ${error.encode})""".updateAndReturnGeneratedKey())
        JobJdbc.findById(id).get
      }
      val crash = services.jobs.JobError(services.jobs.JobError.CrashedKey, Nil)
      val verify = services.jobs.JobError(RoundMembershipHandler.VerifyKey, Seq("1", "2", "3"))
      // a first crash in "verify" is a crash: Retry first
      (RoundMembershipHandler.lastResort(failedWith(RoundMembershipHandler.Phase.Verify, crash)) must beFalse) and
        (RoundMembershipHandler.lastResort(
          failedWith(RoundMembershipHandler.Phase.Verify, crash, retries = 1)) must beTrue) and
        (RoundMembershipHandler.lastResort(failedWith(RoundMembershipHandler.Phase.Verify, verify)) must beTrue) and
        (RoundMembershipHandler.lastResort(failedWith(RoundMembershipHandler.Phase.Remove, crash)) must beFalse)
    }

    "be refused for a job failed before saving its change, which Cancel ends" in {
      val s = new Setup()
      val (contest, jurors, admin) = contestOf()
      val root = User.create(User("Root", "root@example.com", isRoot = true))
      val r = openRound(s, contest, jurors)
      val pv = previewOf(s, r, minSize, by = admin)
      s.membership.crashAt = Some(RoundMembershipHandler.Phase.Pause)
      val failed = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
      (failed.status === JobStatus.Failed) and
        (s.edits.abandon(root, failed.id, "Stuck") === RoundMembershipService.Refused(
          RoundMembershipHandler.AbandonNotKey))
    }
  }

  "a half-applied change" should {
    "refuse a re-apply of the round's filters (its settings stay as saved)" in {
      val s = new Setup(chunkRows = 3)
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      val pv = previewOf(s, r, minSize, by = admin)
      s.membership.failAtRemove = Some(2)
      started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
      val refused = try { s.rounds.reapplyFilters(round(r), admin.id); None }
      catch { case e: RoundDistributionHandler.ExcludeRoundsRefused => Some(e.refusal.key) }
      refused must beSome(RoundMembershipHandler.HalfAppliedKey)
    }
  }

  "a dated top N leaving out conflicts of interest" should {
    "keep a conflict-of-interest file whose first upload is not checked as a conflict, not a removal" in {
      val s = new Setup()
      val (contest, jurors, admin) = contestOf()
      User.create(User("Board", "board@example.com", None, Set(User.BOARD_ROLE), Some("h"), contest.id,
        wikiAccount = Some("Board_member")))
      val p = openRound(s, contest, jurors, "P")
      for ((page, yes) <- Seq(12L -> 3, 11L -> 2, 10L -> 1); j <- jurors.take(yes)) VoteJdbc.rate(page, j.getId, p, 1)
      // a top 2: without 12 (left out as a conflict), 11 and 10 differ from the files tied at 0 below them, so the
      // preview's check of the cut after its lookup keeps it
      val r = openRound(s, contest, jurors, "R", _.copy(previous = Some(p.toString), topImages = Some(2)))
      val inside = java.time.Instant.parse("2026-05-10T12:00:00Z").toEpochMilli
      DB.autoCommit { implicit autoSession =>
        sql"UPDATE images SET first_upload_ms = $inside, first_upload_checked = TRUE".update()
        // file 12 by the board member, its first upload not checked
        sql"""UPDATE images SET author = 'Board member', first_upload_ms = NULL, first_upload_checked = FALSE
              WHERE page_id = 12""".update()
      }
      val may = org.intracer.wmua.UploadWindow.of(org.intracer.wmua.UploadWindow.Custom,
        java.time.LocalDate.of(2026, 5, 1), java.time.LocalDate.of(2026, 5, 31), java.time.ZoneId.of("Europe/Kyiv"))
      DB.localTx { implicit autoSession =>
        Round.updateFilters(r, round(r).copy(uploadWindow = Some(may)))
        Round.writeExcludeCoi(r, excludeCoi = true)
      }
      val pv = previewOf(s, r, identity, mode = "previous", by = admin)
      val pst = SourcePreview.stateOf(pv)
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
      (ins(Seq(r).head) must contain(12L)) and (pst.diff.ids(Category.Coi) === Seq(12L)) and
        (pst.diff.ids(Category.Unvoted) must not(contain(12L))) and (job.status === JobStatus.Done) and
        (sourceDq(r) must not(contain(12L)))
    }
  }

  "a Cancel before the change is saved" should {
    "drop the recheck's removal list, as Done does" in {
      val s = new Setup(chunkRows = 3)
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      val pv = previewOf(s, r, minSize, by = admin)
      val seen = mutable.Buffer.empty[Long]
      // after the first window of the recheck's members (file 1, a removal), cancelled
      s.membership.afterPhases(RoundMembershipHandler.Phase.Members) = () => {
        val id = sql"SELECT id FROM job WHERE kind = ${RoundMembershipHandler.Kind}".map(_.long(1)).single().get
        seen += RoundMembershipHandler.stateOf(JobJdbc.findById(id).get).removals.count
        s.scheduler.cancel(id)
      }
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
      val st = RoundMembershipHandler.stateOf(job)
      (job.status === JobStatus.Cancelled) and (seen.headOption.exists(_ > 0) must beTrue) and
        (st.removals.deltas must beEmpty) and (sourceDq(r) must beEmpty) and (roundState(r) === OpenState)
    }
  }

  "a list's change" should {
    "promote the preview's version, keep three applied versions at Done (the base until then), and fill from the new list" in {
      val commons =
        new services.imports.FakeCommonsSource((1L to 12L).map(i => services.imports.FakeFile(images(Seq(i)).head)))
      val s = new Setup(commons = commons)
      val (contest, jurors, admin) = contestOf()
      def titles(ids: Long*) = ids.map(i => images(Seq(i)).head.title).mkString("\n")
      val r = s.rounds.submit(Round(None, 0, Some("L"), contest.getId, active = true, rates = Round.binaryRound),
        jurors.map(_.getId), createdBy = admin.id, review = false, explicitSource = Some("list"),
        sourceList = Some(titles(5, 6, 7))).round.getId
      def versions = DB.readOnly(implicit autoSession =>
        sql"SELECT id, preview_job_id FROM round_source WHERE round_id = $r ORDER BY id".map(rs =>
          rs.long(1) -> rs.longOpt(2)).list())
      val v1 = versions.head._1
      // two more applied versions: three kept
      DB.localTx { implicit autoSession =>
        RoundWrites.lock(Seq(r))
        RoundSourceSnapshot.write(r, contest.getId, admin.getId, "all", None)
        RoundSourceSnapshot.write(r, contest.getId, admin.getId, "all", None)
      }
      val pv = JobJdbc.findById(s.previews.start(proposed(round(r), identity), "list", admin.id, Some(titles(5, 6, 8)))
        .asInstanceOf[SourcePreviewService.Started].job.id)
        .get
      val proposedVersion = RoundSourceSnapshot.proposedOf(pv.id)
      val atCommit = mutable.Buffer.empty[Seq[(Long, Option[Long])]]
      s.membership.afterPhases(RoundMembershipHandler.Phase.Commit) = () => atCommit += versions
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Wrong list"))
      val fill = fills(r).last
      val pst = SourcePreview.stateOf(pv)
      (pv.status === JobStatus.Done) and (pst.diff.ids(Category.Unvoted) === Seq(7L)) and
        (pst.diff.ids(Category.Added) === Seq(
          8L)) and (proposedVersion must beSome) and (job.status === JobStatus.Done) and
        // at commit: promoted, the base and the older versions still kept (the undo's)
        (atCommit.toSeq.map(_.map(_._1)) === Seq(Seq(v1, v1 + 1, v1 + 2, proposedVersion.get))) and
        (atCommit.headOption.exists(_.forall(_._2.isEmpty)) must beTrue) and
        // at Done: three applied versions, the promoted one current
        (versions === Seq(v1 + 1, v1 + 2, proposedVersion.get).map(_ -> None)) and
        (DistributionSource.currentSource(r) === proposedVersion.map(_ -> "list")) and
        (sourceDq(r) === Seq(7L)) and ((fill.params \ "sourceId").asOpt[Long] === proposedVersion) and
        (RoundDistributionHandler.imagesAdded(fill) === 1L) and (ins(r).toSet === Set(5L, 6L, 8L))
    }
  }

  "a list's change with an upload-date rule" should {
    "record a new file's first upload from Commons, give it its shared row and fill it; leave one outside the dates out" in {
      val (contest, jurors, admin) = contestOf()
      val inside = java.time.Instant.parse("2026-05-10T12:00:00Z")
      val early = java.time.Instant.parse("2026-04-10T12:00:00Z")
      def file(i: Long, at: Option[java.time.Instant]) = services.imports.FakeFile(images(Seq(i)).head,
        firstUpload = at.map(a => services.imports.CommonsSource.FirstUpload(Some(a), Some("Uploader"))))
      // Commons has files 1-12 (stored) and 13, 14 (not stored); the preview's doesn't answer their first uploads,
      // the apply's does: 13 inside the dates, 14 before them
      val silent = new Setup(commons = new services.imports.FakeCommonsSource(((1L to 14L).map(file(_, None)))))
      val answering = new Setup(commons = new services.imports.FakeCommonsSource(
        (1L to 12L).map(file(_, None)) ++ Seq(file(13L, Some(inside)), file(14L, Some(early)))))
      def titles(ids: Long*) = ids.map(i => images(Seq(i)).head.title).mkString("\n")
      val r = silent.rounds.submit(Round(None, 0, Some("L"), contest.getId, active = true, rates = Round.binaryRound),
        jurors.map(_.getId), createdBy = admin.id, review = false, explicitSource = Some("list"),
        sourceList = Some(titles(5, 6))).round.getId
      DB.autoCommit(implicit autoSession =>
        sql"UPDATE images SET first_upload_ms = ${inside.toEpochMilli}, first_upload_checked = TRUE".update())
      val may = org.intracer.wmua.UploadWindow.of(org.intracer.wmua.UploadWindow.Custom,
        java.time.LocalDate.of(2026, 5, 1), java.time.LocalDate.of(2026, 5, 31), java.time.ZoneId.of("Europe/Kyiv"))
      DB.localTx(implicit autoSession => Round.updateFilters(r, round(r).copy(uploadWindow = Some(may))))
      val pv =
        JobJdbc.findById(silent.previews.start(proposed(round(r), identity), "list", admin.id, Some(titles(5, 6, 13, 14)))
          .asInstanceOf[SourcePreviewService.Started].job.id)
          .get
      val version = RoundSourceSnapshot.proposedOf(pv.id).get
      def dispositions = DB.readOnly(implicit autoSession =>
        sql"SELECT page_id, disposition FROM round_source_file WHERE source_id = $version AND page_id IN (13, 14) ORDER BY page_id"
          .map(rs => rs.long(1) -> rs.string(2)).list())
      def sharedRows = DB.readOnly(implicit autoSession =>
        sql"SELECT page_id, first_upload_checked FROM images WHERE page_id IN (13, 14) ORDER BY page_id"
          .map(rs => rs.long(1) -> rs.boolean(2)).list())
      val atPreview = (dispositions, sharedRows, SourcePreview.stateOf(pv).unchecked)
      val job = started(answering.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "New files"))
      val fill = fills(r).last
      (pv.status === JobStatus.Done) and
        // the preview: both not checked, no shared row (a preview keeps them in its version only)
        (atPreview === ((Seq(13L -> "unknown", 14L -> "unknown"), Nil, 2L))) and (job.status === JobStatus.Done) and
        // the apply's lookup decided them in the version; its commit gave the one inside the dates its shared row
        (dispositions === Seq(13L -> "eligible", 14L -> "early")) and (sharedRows === Seq(13L -> true)) and
        (DistributionSource.currentSource(r) === Some(version -> "list")) and
        ((fill.params \ "sourceId").asOpt[Long] === Some(version)) and
        (ins(r).toSet === Set(5L, 6L, 13L)) and (RoundImageInvariants.violations(r) must beEmpty)
    }
  }

  "a change of the round's upload dates (design D, step 5, part 3)" should {

    val inside = java.time.Instant.parse("2026-05-10T12:00:00Z")
    val early = java.time.Instant.parse("2026-04-10T12:00:00Z")
    val late = java.time.Instant.parse("2026-06-10T12:00:00Z")
    val kyiv = java.time.ZoneId.of("Europe/Kyiv")
    def window(first: java.time.LocalDate, last: java.time.LocalDate) =
      org.intracer.wmua.UploadWindow.of(org.intracer.wmua.UploadWindow.Custom, first, last, kyiv)
    val may = window(java.time.LocalDate.of(2026, 5, 1), java.time.LocalDate.of(2026, 5, 31))
    def file(i: Long, at: Option[java.time.Instant]) = services.imports.FakeFile(images(Seq(i)).head,
      firstUpload = at.map(a => services.imports.CommonsSource.FirstUpload(Some(a), Some("Uploader"))))
    def firstUpload(ids: Seq[Long], at: Option[java.time.Instant], checked: Boolean = true): Unit =
      DB.autoCommit(implicit autoSession => sql"""UPDATE images SET first_upload_ms = ${at.map(_.toEpochMilli)},
        first_upload_checked = $checked WHERE page_id IN ($ids)""".update(): Unit)

    /** The source edit's change log entry's upload dates: (from, to), JSON null as None. */
    def uploadDatesChange(r: Long): Option[(Option[String], Option[String])] =
      sql"""SELECT detail FROM contest_change WHERE JSON_EXTRACT(detail, '$$.round') = $r
            AND JSON_UNQUOTE(JSON_EXTRACT(detail, '$$.path')) = ${RoundChanges.Path.SourceEdit}"""
        .map(rs => play.api.libs.json.Json.parse(rs.string(1)) \ "changed" \ "uploadDates").single()
        .map(d => (d \ "from").asOpt[String] -> (d \ "to").asOpt[String])

    /** An open round of files 1-12 with no date rule: 5 first uploaded early, 6 late (voted), 7 with no time on Commons,
      * 8 and 9 not checked yet (Commons answers 9 late, never 8), 2 early too (small: it fails the size rule as well).
      */
    def dated(chunkRows: Int = 6): (Setup, Long, User, Seq[User]) = {
      val s = new Setup(chunkRows = chunkRows,
        commons = new services.imports.FakeCommonsSource((1L to 12L).map(i => file(i, if (i == 9L) Some(late) else None))))
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      firstUpload(1L to 12L, Some(inside))
      firstUpload(Seq(2L, 5L), Some(early))
      firstUpload(Seq(6L), Some(late))
      firstUpload(Seq(7L), None)
      firstUpload(Seq(8L, 9L), None, checked = false)
      VoteJdbc.rate(6, jurors.head.getId, r, 1)
      (s, r, admin, jurors)
    }

    "preview the files outside the new dates as a category of their own, voted apart; a file a filter removes too as the filter's" in {
      val (s, r, admin, _) = dated()
      val pv = previewOf(s, r, minSize.andThen(_.copy(uploadWindow = Some(may))), by = admin)
      val st = SourcePreview.stateOf(pv)
      (pv.status === JobStatus.Done) and
        (st.diff.ids(Category.Unvoted) === Seq(1L, 2L, 3L, 4L)) and (st.diff.ids(Category.Voted) must beEmpty) and
        // 9 looked up by the preview: late
        (st.diff.ids(Category.Outside) === Seq(5L, 7L, 9L)) and (st.diff.ids(Category.OutsideVoted) === Seq(6L)) and
        (st.diff.ids(Category.Unchecked) === Seq(8L)) and (st.diff.count(Category.Unchanged) === 3L) and
        (st.votedCast === 1L) and (st.afterKept === 12L - 4 - 3) and (st.afterDisqualified === 12L - 4 - 3 - 1) and
        (SourcePreview.proposedOf(pv, round(r)).uploadWindow must beSome(may)) and (round(r).uploadWindow must beNone)
    }

    "apply it: the window saved and logged, the files outside the dates out as a source change takes them, voted ones by the choice" in {
      val (s, r, admin, _) = dated()
      val pv = previewOf(s, r, _.copy(uploadWindow = Some(may)), by = admin)
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "May only"))
      val st = RoundMembershipHandler.stateOf(job)
      (job.status === JobStatus.Done) and (round(r).uploadWindow must beSome(may)) and
        (sourceDq(r) === Seq(2L, 5L, 7L, 9L)) and (ins(r) must contain(allOf(6L, 8L))) and
        (st.counts === MembershipCounts(unvoted = 4, keptVoted = 1, keptUnchecked = 1, votesAside = 12)) and
        (aside(r).map(_._2).distinct.sorted === Seq(2L, 5L, 7L, 9L)) and
        (uploadDatesChange(r) === Some(None -> Some(may.describe))) and
        (RoundImageInvariants.violations(r) must beEmpty) and (roundState(r) === OpenState)
    }

    "with `disqualify`, take the voted file outside the dates out too, its votes kept aside" in {
      val (s, r, admin, jurors) = dated()
      val pv = previewOf(s, r, _.copy(uploadWindow = Some(may)), by = admin)
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("disqualify"), "May only"))
      (job.status === JobStatus.Done) and (sourceDq(r) === Seq(2L, 5L, 6L, 7L, 9L)) and
        (aside(r).filter(_._2 == 6L).map(v => v._3 -> v._4) must contain(jurors.head.getId -> 1)) and
        (RoundMembershipHandler.stateOf(job).counts.voted === 1L) and (RoundImageInvariants.violations(r) must beEmpty)
    }

    "refuse the apply without the voted choice when only a file outside the dates has votes" in {
      val (s, r, admin, _) = dated()
      val pv = previewOf(s, r, _.copy(uploadWindow = Some(may)), by = admin)
      s.edits.applySourceEdit(admin, r, pv.id, None, "May only") ===
        RoundMembershipService.Refused(RoundMembershipHandler.VotedChoiceKey)
    }

    "add what a wider window lets in, and say nothing changed of a rule left as it is" in {
      val (contest, jurors, admin) = contestOf()
      val s = new Setup()
      val r = openRound(s, contest, jurors)
      DB.localTx(implicit autoSession => Round.updateFilters(r, round(r).copy(uploadWindow = Some(may))))
      // the contest's files 13 and 14, first uploaded in June: outside the round's dates
      addImages(contest, Seq(13L, 14L))
      firstUpload(1L to 14L, Some(inside))
      firstUpload(Seq(13L, 14L), Some(late))
      val before = ins(r)
      val same = SourcePreview.stateOf(previewOf(s, r, identity, by = admin))
      val mayJune = window(java.time.LocalDate.of(2026, 5, 1), java.time.LocalDate.of(2026, 6, 30))
      val pv = previewOf(s, r, _.copy(uploadWindow = Some(mayJune)), by = admin)
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "June too"))
      (before must not(contain(13L))) and (same.diff.count(Category.Added) === 0L) and
        (same.diff.count(Category.Outside) === 0L) and (same.diff.count(Category.Unvoted) === 0L) and
        (SourcePreview.stateOf(pv).diff.ids(Category.Added) === Seq(13L, 14L)) and (job.status === JobStatus.Done) and
        (round(r).uploadWindow must beSome(mayJune)) and (ins(r) must contain(allOf(13L, 14L))) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "make a preview stale once another change saved another window" in {
      val (s, r, admin, _) = dated()
      val pv = previewOf(s, r, _.copy(uploadWindow = Some(may)), by = admin)
      val june = window(java.time.LocalDate.of(2026, 6, 1), java.time.LocalDate.of(2026, 6, 30))
      DB.localTx(implicit autoSession => Round.updateFilters(r, round(r).copy(uploadWindow = Some(june))))
      SourcePreview.staleness(pv, round(r)) must contain(SourcePreview.Stale.Settings)
    }

    "judge a list round's files outside the new dates by its version's dispositions" in {
      val (contest, jurors, admin) = contestOf()
      val s = new Setup(commons = new services.imports.FakeCommonsSource((1L to 12L).map(file(_, None))))
      def titles(ids: Long*) = ids.map(i => images(Seq(i)).head.title).mkString("\n")
      firstUpload(1L to 12L, Some(inside))
      firstUpload(Seq(6L), Some(late))
      val r = s.rounds.submit(Round(None, 0, Some("L"), contest.getId, active = true, rates = Round.binaryRound),
        jurors.map(_.getId), createdBy = admin.id, review = false, explicitSource = Some("list"),
        sourceList = Some(titles(5, 6, 7))).round.getId
      val pv = JobJdbc.findById(s.previews.start(proposed(round(r), _.copy(uploadWindow = Some(may))), "list", admin.id,
        Some(titles(5, 6, 7))).asInstanceOf[SourcePreviewService.Started].job.id)
        .get
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "May only"))
      (pv.status === JobStatus.Done) and (SourcePreview.stateOf(pv).diff.ids(Category.Outside) === Seq(6L)) and
        (SourcePreview.stateOf(pv).diff.count(Category.Unvoted) === 0L) and (job.status === JobStatus.Done) and
        (ins(r).toSet === Set(5L, 7L)) and (sourceDq(r) === Seq(6L))
    }

    "keep a list round's member whose first upload Commons does not give when a rule is set: not checked, never a removal" in {
      val (contest, jurors, admin) = contestOf()
      val s = new Setup(commons = new services.imports.FakeCommonsSource((1L to 12L).map(file(_, None))))
      def titles(ids: Long*) = ids.map(i => images(Seq(i)).head.title).mkString("\n")
      firstUpload(1L to 12L, Some(inside))
      // 6 never looked up (the round had no rule), and Commons gives no answer for it
      firstUpload(Seq(6L), None, checked = false)
      val r = s.rounds.submit(Round(None, 0, Some("L"), contest.getId, active = true, rates = Round.binaryRound),
        jurors.map(_.getId), createdBy = admin.id, review = false, explicitSource = Some("list"),
        sourceList = Some(titles(5, 6, 7))).round.getId
      val pv = JobJdbc.findById(s.previews.start(proposed(round(r), _.copy(uploadWindow = Some(may))), "list", admin.id,
        Some(titles(5, 6, 7))).asInstanceOf[SourcePreviewService.Started].job.id)
        .get
      val pst = SourcePreview.stateOf(pv)
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "May only"))
      (pv.status === JobStatus.Done) and (pst.diff.ids(Category.Unchecked) === Seq(6L)) and
        (pst.diff.count(Category.Unvoted) === 0L) and (pst.diff.count(Category.Outside) === 0L) and
        (pst.diff.count(Category.Added) === 0L) and (job.status === JobStatus.Done) and
        (ins(r).toSet === Set(5L, 6L, 7L)) and (sourceDq(r) must beEmpty) and
        (RoundMembershipHandler.stateOf(job).counts.keptUnchecked === 1L)
    }

    /** The source edit's change log entry's counts. */
    def loggedCounts(r: Long): Option[play.api.libs.json.JsValue] =
      sql"""SELECT detail FROM contest_change WHERE JSON_EXTRACT(detail, '$$.round') = $r
            AND JSON_UNQUOTE(JSON_EXTRACT(detail, '$$.path')) = ${RoundChanges.Path.SourceEdit}"""
        .map(rs => (play.api.libs.json.Json.parse(rs.string(1)) \ "counts").get).single()

    "log the members kept because their first upload is not checked, one of them or every file (P7b, P10)" in {
      val (contest, jurors, admin) = contestOf()
      val s = new Setup(commons = new services.imports.FakeCommonsSource((1L to 12L).map(file(_, None))))
      val r = openRound(s, contest, jurors)
      firstUpload(1L to 12L, Some(inside))
      firstUpload(Seq(8L), None, checked = false)
      val one =
        started(s.edits.applySourceEdit(admin, r, previewOf(s, r, _.copy(uploadWindow = Some(may)), by = admin).id,
          None, "Kept"))
      val oneLogged = loggedCounts(r).map(c => (c \ "keptUnchecked").as[Long])
      val oneIns = ins(r) // read before the cleanup empties the round
      SharedTestDb.truncateAll()
      val (contest2, jurors2, admin2) = contestOf()
      val r2 = openRound(s, contest2, jurors2)
      val every = started(s.edits.applySourceEdit(admin2, r2,
        previewOf(s, r2, _.copy(uploadWindow = Some(may)), by = admin2).id, None, "All unknown"))
      (one.status === JobStatus.Done) and (oneIns must contain(8L)) and (oneLogged must beSome(1L)) and
        (every.status === JobStatus.Done) and (ins(r2).size === 12) and (round(r2).uploadWindow must beSome(may)) and
        (loggedCounts(r2).map(c => (c \ "keptUnchecked").as[Long]) must beSome(12L)) and
        (RoundMembershipHandler.stateOf(every).counts.keptUnchecked === 12L)
    }

    /** A yes/no round P of every file with 12 approved by three jurors, 11 by two, 10 by one; the top `n` round R of it
      * with the window `saved`, files 1-12 first uploaded in May but 12 (June) and those of `at`.
      */
    def topOf(n: Int, saved: Option[org.intracer.wmua.UploadWindow], at: Map[Long, java.time.Instant] = Map.empty) = {
      val s = new Setup()
      val (contest, jurors, admin) = contestOf()
      val p = openRound(s, contest, jurors, "P")
      for ((page, yes) <- Seq(12L -> 3, 11L -> 2, 10L -> 1); j <- jurors.take(yes)) VoteJdbc.rate(page, j.getId, p, 1)
      firstUpload(1L to 12L, Some(inside))
      firstUpload(Seq(12L), Some(late))
      at.foreach { case (id, t) => firstUpload(Seq(id), Some(t)) }
      val r =
        openRound(s, contest, jurors, "R", _.copy(previous = Some(p.toString), topImages = Some(n), uploadWindow = saved))
      (s, r, admin)
    }

    "count a top N's member outside the new dates by the ranking under the round's saved dates (P11, P4, P4b)" in {
      val firstHalf = window(java.time.LocalDate.of(2026, 5, 1), java.time.LocalDate.of(2026, 5, 15))
      // P11: top 1 under May (11, 12 being June); narrowed to May 1-15, 11 (May 20) leaves by the dates alone, 10 in
      // its place (a ranking without dates would have 12 first, and 11 would look like a filter's removal)
      val (s11, r11, admin11) = topOf(1, Some(may), Map(11L -> java.time.Instant.parse("2026-05-20T12:00:00Z")))
      val p11 = SourcePreview.stateOf(
        previewOf(s11, r11, _.copy(uploadWindow = Some(firstHalf)), mode = "previous", by = admin11))
      SharedTestDb.truncateAll()
      // P4: top 2 with no rule (12, 11); May: 12 (June) leaves by the dates, its place to 10
      val (s4, r4, admin4) = topOf(2, None)
      val p4 = SourcePreview.stateOf(previewOf(s4, r4, _.copy(uploadWindow = Some(may)), mode = "previous", by = admin4))
      SharedTestDb.truncateAll()
      // P4b: top 2 under May (11, 10), the rule removed: 12 comes in and pushes 10 out, a ranking's removal, no dates' one
      val (s4b, r4b, admin4b) = topOf(2, Some(may))
      val p4b = SourcePreview.stateOf(previewOf(s4b, r4b, _.copy(uploadWindow = None), mode = "previous", by = admin4b))
      (p11.diff.ids(Category.Outside) === Seq(11L)) and (p11.diff.tabCount(Category.Outside) === 1L) and
        (p11.diff.count(Category.Unvoted) === 0L) and (p11.diff.ids(Category.Added) === Seq(10L)) and
        (p4.diff.ids(Category.Outside) === Seq(12L)) and (p4.diff.count(Category.Unvoted) === 0L) and
        (p4.diff.ids(Category.Added) === Seq(10L)) and
        (p4b.diff.count(Category.Outside) === 0L) and (p4b.diff.ids(Category.Unvoted) === Seq(10L)) and
        (p4b.diff.ids(Category.Added) === Seq(12L))
    }

    "remove the rule through the preview and the apply: the files it left out added, the change logged (P1)" in {
      val (contest, jurors, admin) = contestOf()
      val s = new Setup()
      val r = openRound(s, contest, jurors)
      DB.localTx(implicit autoSession => Round.updateFilters(r, round(r).copy(uploadWindow = Some(may))))
      addImages(contest, Seq(13L, 14L))
      firstUpload(1L to 14L, Some(inside))
      firstUpload(Seq(13L, 14L), Some(late))
      val pv = previewOf(s, r, _.copy(uploadWindow = None), by = admin)
      val pst = SourcePreview.stateOf(pv)
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "No rule"))
      (SourcePreview.windowParam(pv, "uploadWindow") === Some(None)) and
        (pst.diff.ids(Category.Added) === Seq(13L, 14L)) and (pst.diff.count(Category.Outside) === 0L) and
        (job.status === JobStatus.Done) and (round(r).uploadWindow must beNone) and
        (ins(r) must contain(allOf(13L, 14L))) and
        (uploadDatesChange(r) === Some(Some(may.describe) -> None)) and (RoundImageInvariants.violations(r) must beEmpty)
    }

    "end out of date, nothing saved, when a file outside the dates with no votes is voted on after the preview: " +
      "refused at the apply, or found by the commit's recheck (P8)" in {
        // one window of the round's rows per step: the vote lands after the whole recheck
        val (s, r, admin, jurors) = dated(chunkRows = 100)
        val pv = previewOf(s, r, _.copy(uploadWindow = Some(may)), by = admin)
        // a vote after the queueing's check, before the commit: the commit reads the removals' work again
        s.membership.afterPhases(RoundMembershipHandler.Phase.Members) = () => cast(r, 5, jurors.head)
        val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "May only"))
        val ended = (RoundMembershipHandler.outOfDate(job), round(r).uploadWindow, sourceDq(r))
        // a newer preview with the vote now there; another vote on 7 (outside, no votes) before its apply: refused
        val pv2 = previewOf(s, r, _.copy(uploadWindow = Some(may)), by = admin)
        cast(r, 7, jurors.head)
        val refused = s.edits.applySourceEdit(admin, r, pv2.id, Some("keep"), "May only")
        (job.status === JobStatus.Done) and (ended === ((Some(Seq(SourcePreview.Stale.Votes)), None, Nil))) and
          (SourcePreview.votedSince(pv2, round(r)) must beTrue) and
          (refused === RoundMembershipService.Refused(RoundMembershipHandler.StaleKey)) and
          (round(r).uploadWindow must beNone)
      }

    "end out of date, nothing saved, when the files outside the dates differ at the apply's recheck" in {
      val (s, r, admin, _) = dated()
      val pv = previewOf(s, r, _.copy(uploadWindow = Some(may)), by = admin)
      // file 10's first upload recorded otherwise since the preview (another round's lookup): it is outside now
      firstUpload(Seq(10L), Some(early))
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "May only"))
      (job.status === JobStatus.Done) and (RoundMembershipHandler.outOfDate(job) must beSome) and
        (round(r).uploadWindow must beNone) and (sourceDq(r) must beEmpty) and
        (changes(r).map(_._2) must not(contain(beSome(RoundChanges.Path.SourceEdit))))
    }

    "put a file outside the dates that is also a conflict of interest among the conflicts, as a filter's removal would be (P3)" in {
      val s = new Setup()
      val (contest, jurors, admin) = contestOf()
      User.create(User("Board", "board@example.com", None, Set(User.BOARD_ROLE), Some("h"), contest.id,
        wikiAccount = Some("Board_member")))
      val r = openRound(s, contest, jurors)
      firstUpload(1L to 12L, Some(inside))
      // 5: a conflict of interest's file, early; 6: one, inside; 7: early only; 2: small and early
      DB.autoCommit(implicit autoSession =>
        sql"UPDATE images SET author = 'Board member' WHERE page_id IN (5, 6)".update())
      firstUpload(Seq(5L, 7L, 2L), Some(early))
      DB.localTx(implicit autoSession => Round.writeExcludeCoi(r, excludeCoi = true))
      val pst = SourcePreview.stateOf(previewOf(s, r, minSize.andThen(_.copy(uploadWindow = Some(may))), by = admin))
      (pst.diff.ids(Category.Outside) === Seq(7L)) and (pst.diff.ids(Category.Coi) === Seq(6L)) and
        (pst.diff.ids(Category.Unvoted) === Seq(1L, 2L, 3L, 4L, 5L))
    }

    "end the apply out of date, nothing saved, when its lookup puts the cut of a top N inside a tie; a new preview says why" in {
      val (contest, jurors, admin) = contestOf()
      val silent = new Setup(commons = new services.imports.FakeCommonsSource((1L to 12L).map(file(_, None))))
      val answering = new Setup(commons = new services.imports.FakeCommonsSource((1L to 12L).map(i =>
        file(i, Option.when(i == 10L)(inside)))))
      val p = openRound(silent, contest, jurors, "P")
      // 12 approved by three jurors, 11 by two, 10 and 9 by one: 10 ties with 9
      for ((page, yes) <- Seq(12L -> 3, 11L -> 2, 10L -> 1, 9L -> 1); j <- jurors.take(yes))
        VoteJdbc.rate(page, j.getId, p, 1)
      firstUpload(1L to 12L, Some(inside))
      firstUpload(Seq(10L), None, checked = false)
      // a top 3 under May: 12, 11 and 9 (10 not checked)
      val r = openRound(silent, contest, jurors, "R",
        _.copy(previous = Some(p.toString), topImages = Some(3), uploadWindow = Some(may)))
      val before = ins(r)
      val mayJune = window(java.time.LocalDate.of(2026, 5, 1), java.time.LocalDate.of(2026, 6, 30))
      val pv = previewOf(silent, r, _.copy(uploadWindow = Some(mayJune)), mode = "previous", by = admin)
      // the apply's lookup dates 10 in May: the top 3 falls inside the tie of 9 and 10
      val job = started(answering.edits.applySourceEdit(admin, r, pv.id, None, "May and June"))
      val again =
        JobJdbc.findById(answering.previews.start(proposed(round(r), _.copy(uploadWindow = Some(mayJune))), "previous",
          admin.id).asInstanceOf[SourcePreviewService.Started].job.id)
          .get
      (before === Seq(9L, 11L, 12L)) and (job.status === JobStatus.Done) and
        (RoundMembershipHandler.outOfDate(job) must beSome(Seq(SourcePreview.Stale.Cut))) and
        (round(r).uploadWindow must beSome(may)) and
        (ins(r) === before) and (sourceDq(r) must beEmpty) and (roundState(r) === OpenState) and
        (again.status === JobStatus.Failed) and (again.failure.map(_.key) must beSome(services.TopNCandidates.InTieKey))
    }

    "read in its remove windows no statement for the files outside the dates, which only the preview's counts need" in {
      // one window of the round's rows: "commit" removes it in its own step
      val (s, r, admin, _) = dated(chunkRows = 100)
      val pv = previewOf(s, r, _.copy(uploadWindow = Some(may)), by = admin)
      val seen = mutable.Buffer.empty[String]
      val previous = GlobalSettings.queryCompletionListener
      s.membership.afterPhases(RoundMembershipHandler.Phase.Members) = () =>
        GlobalSettings.queryCompletionListener = (sql, params, ms) => {
          synchronized(seen += sql.replaceAll("\\s+", " ").take(60)); previous(sql, params, ms)
        }
      s.membership.afterPhases(RoundMembershipHandler.Phase.Commit) =
        () => GlobalSettings.queryCompletionListener = previous
      val job = try started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "May only"))
      finally GlobalSettings.queryCompletionListener = previous
      println(
        s"RoundMembershipHandlerSpec statements of the commit step and its remove window (12 files, 5 outside the " +
          s"dates): ${seen.size}: ${seen.mkString(" | ")}")
      // the window's candidates read twice (the rules, and the files not checked), first uploads three times (the rules'
      // date rule, the files not checked, their candidates'): with the files outside the dates computed, 3 and 4 (52
      // statements of the step then 54)
      (job.status === JobStatus.Done) and (sourceDq(r) === Seq(2L, 5L, 7L, 9L)) and
        (seen.count(_.startsWith("SELECT i.page_id as pi_on_i")) === 2) and
        (seen.count(_.startsWith("SELECT page_id, first_upload_ms FROM images")) === 3)
    }
  }

  "a Commons category's change (R6b)" should {
    "promote the preview's listed version, fill from it, and never list the category again" in {
      val listings = new AtomicInteger()
      val changed = new java.util.concurrent.atomic.AtomicBoolean(false)
      // Commons: the contest's files 1-12 and 13 outside it; the category's 5, 6, 8 and 13
      val commons =
        new services.imports.FakeCommonsSource((1L to 13L).map(i => services.imports.FakeFile(images(Seq(i)).head)),
          members = Map("Category:Cat" -> Seq(5L, 6L, 8L, 13L))) {
          override def listFileTitles(source: services.imports.ImportSource, cursor: play.api.libs.json.JsObject,
              limit: Int): services.imports.FileTitlePage = {
            listings.incrementAndGet()
            // the category on Commons after the preview: a re-listing would take 9, not 8
            val page = super.listFileTitles(source, cursor, limit)
            if (changed.get) page.copy(files = page.files.map { case (id, t) =>
              if (id == 8L) 9L -> t.replace("8", "9") else id -> t
            })
            else page
          }
        }
      val s = new Setup(commons = commons)
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      val pv = previewOf(s, r, _.copy(category = Some("Cat")), mode = RoundSourceSnapshot.CommonsCategory, by = admin)
      val version = RoundSourceSnapshot.proposedOf(pv.id)
      val listedByPreview = listings.get
      changed.set(true)
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Category files"))
      val fill = fills(r).last
      (pv.status === JobStatus.Done) and (listedByPreview === 1) and (version must beSome) and
        (SourcePreview.stateOf(pv).diff.ids(Category.Added) === Seq(13L)) and (job.status === JobStatus.Done) and
        (DistributionSource.currentSource(r) === version.map(_ -> RoundSourceSnapshot.CommonsCategory)) and
        ((fill.params \ "sourceId").asOpt[Long] === version) and (fill.status === JobStatus.Done) and
        // the version as the preview listed it: never listed again
        (listings.get === listedByPreview) and (ins(r).toSet === Set(5L, 6L, 8L, 13L)) and
        (RoundImageInvariants.violations(r) must beEmpty) and
        // Count's time: when the preview read the category, which the apply reused (review of #263)
        (RoundSourceSnapshot.categoryCountBasis(r) === Some(Right(JobJdbc.findById(pv.id).get.finishedAt))) and
        (JobJdbc.findById(pv.id).get.finishedAt must beSome)
    }
  }
}
