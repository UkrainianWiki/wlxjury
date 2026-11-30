package services.distribution

import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, Image}
import org.specs2.mutable.Specification
import org.specs2.specification.{AfterEach, BeforeAll, BeforeEach}
import scalikejdbc._
import services.jobs._
import services.{GalleryService, RoundService, TestRoundServices}

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable
import scala.concurrent.duration._

/** R4 PR A1's apply of a previewed source or filter change (docs/plans/2026-11-30-round-membership-apply.md §9):
  * parity with the preview, the follow-up's additions, a vote after the preview and one racing a "remove" window,
  * an already-disqualified extra, a later round taking the round's files, an interrupted job (Retry, a lease
  * takeover), Cancel before and after "commit", the pause and the upload dates. Jobs run inline; truncation.
  */
class RoundMembershipHandlerSpec extends Specification with TestDb with BeforeAll with BeforeEach with AfterEach {

  sequential

  private implicit val autoSession: DBSession = AutoSession

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()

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

    override protected def beforeLock(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Unit =
      atLock.foreach(_(pageIds))

    override protected def beforeRemove(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Unit = {
      val n = removes.incrementAndGet()
      duringRemove.foreach(_())
      if (failAtRemove.contains(n)) { failAtRemove = None; throw new RuntimeException(s"simulated failure in remove $n") }
    }

    override def step(job: Job, ctx: StepContext): StepResult = {
      val phase = RoundMembershipHandler.stateOf(job).phase
      val result = super.step(job, ctx)
      afterPhase.filter(_._1 == phase).foreach { case (_, f) => afterPhase = None; ctx.afterCommit(f()) }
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
    ids.map(i => Image(i, s"File:Image$i.jpg", None, None, if (i <= 4) 1000 else 3000, if (i <= 4) 800 else 2000,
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

  private def proposed(stored: Round, edit: Round => Round): Round = {
    val canonical = RoundService.withFilters(stored, edit(stored)).withFixedCategories.withCanonicalCategoryRule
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
    DB.autoCommit(implicit autoSession => sql"UPDATE vote SET rate = $rate WHERE round_id = $r AND page_id = $page AND jury_id = ${juror.getId}"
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
        (changes(r).last === ((ContestChangeJdbc.RoundFiltersReapplied, Some(RoundChanges.Path.SourceEdit), Some("Wrong size")))) and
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
        case other                               => other.toString
      }
      (key(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "   ")) === RoundMembershipHandler.ReasonKey) and
        (key(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "x" * 256)) === RoundMembershipHandler.ReasonKey) and
        (key(s.edits.applySourceEdit(admin, r, pv.id, None, "Why")) === RoundMembershipHandler.VotedChoiceKey) and
        (key(s.edits.applySourceEdit(admin, other, pv.id, Some("keep"), "Why")) === RoundMembershipHandler.PreviewKey) and
        (rows(r) === before) and
        (sql"SELECT COUNT(*) FROM job WHERE kind = ${RoundMembershipHandler.Kind}".map(_.int(1)).single() must beSome(0))
    }

    "refuse at its commit when a file it would remove got a vote since the preview: nothing changed, the round back as it was" in {
      Seq(false, true).map { stopped =>
        SharedTestDb.truncateAll()
        val s = new Setup()
        val (contest, jurors, admin) = contestOf()
        val r = openRound(s, contest, jurors)
        if (stopped) stop(r)
        val pv = previewOf(s, r, minSize, by = admin)
        cast(r, 3, jurors.head)
        val before = (rows(r), votes(r), round(r).minMpx, DistributionSource.currentSource(r))
        val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
        (job.status aka s"stopped=$stopped" must_== JobStatus.Failed) and
          (job.failure.map(_.key) must beSome(RoundMembershipHandler.StaleKey)) and
          ((rows(r), votes(r), round(r).minMpx, DistributionSource.currentSource(r)) === before) and
          (roundState(r) === (if (stopped) StoppedState else OpenState)) and
          (changes(r).map(_._2) must not(contain(beSome(RoundChanges.Path.SourceEdit))))
      }.reduce(_ and _)
    }

    "never lose a vote that lands between a window's read and its lock: kept with `keep`, set aside with `disqualify`" in {
      Seq("keep", "disqualify").map { voted =>
        SharedTestDb.truncateAll()
        val s = new Setup()
        val (contest, jurors, admin) = contestOf()
        val r = openRound(s, contest, jurors)
        val pv = previewOf(s, r, minSize, by = admin)
        s.membership.atLock = Some(ids => if (ids.contains(3L)) { s.membership.atLock = None; cast(r, 3, jurors(2)) })
        val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some(voted), "Why"))
        val st = RoundMembershipHandler.stateOf(job)
        val kept = voted == "keep"
        (job.status === JobStatus.Done) and (st.counts.votedAfterCheck === 1L) and
          (rows(r).find(_._1 == 3L).map(_._2) must beSome(if (kept) RoundImageJdbc.Status.In else RoundImageJdbc.Status.Dq)) and
          ((votes(r) ++ aside(r)).exists(v => v._2 == 3L && v._3 == jurors(2).getId && v._4 == 1) must beTrue) and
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

    "keep a member whose first upload is still not checked under the date rule" in {
      val s = new Setup()
      val (contest, jurors, admin) = contestOf()
      val r = openRound(s, contest, jurors)
      val inside = java.time.Instant.parse("2026-05-10T12:00:00Z").toEpochMilli
      val early = java.time.Instant.parse("2026-04-10T12:00:00Z").toEpochMilli
      DB.autoCommit { implicit autoSession =>
        sql"UPDATE images SET first_upload_ms = $inside, first_upload_checked = TRUE".update()
        sql"UPDATE images SET first_upload_ms = $early WHERE page_id = 10".update()
        sql"UPDATE images SET first_upload_ms = NULL, first_upload_checked = FALSE WHERE page_id = 11".update()
      }
      val may = org.intracer.wmua.UploadWindow.of(org.intracer.wmua.UploadWindow.Custom,
        java.time.LocalDate.of(2026, 5, 1), java.time.LocalDate.of(2026, 5, 31), java.time.ZoneId.of("Europe/Kyiv"))
      DB.localTx(implicit autoSession => Round.updateFilters(r, round(r).copy(uploadWindow = Some(may))))
      val pv = previewOf(s, r, identity, by = admin)
      val pst = SourcePreview.stateOf(pv)
      val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
      (pst.diff.ids(Category.Unchecked) === Seq(11L)) and (pst.diff.ids(Category.Unvoted) === Seq(10L)) and
        (job.status === JobStatus.Done) and (sourceDq(r) === Seq(10L)) and (ins(r) must contain(11L)) and
        (RoundMembershipHandler.stateOf(job).counts.keptUnchecked === 1L)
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
      val held = DB.localTx(implicit autoSession => sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key, status,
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
      (refused === RoundMembershipService.Refused(RoundMembershipHandler.LinkedBusyKey, Seq("S"))) and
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
        (s.scheduler.cancelOrRefuse(failed.id).left.map(_.messageKey) must beLeft(RoundMembershipHandler.CommittedKey)) and
        (JobJdbc.findById(failed.id).map(_.status) must beSome(JobStatus.Failed)) and
        (RoundMembershipHandler.cancellable(JobJdbc.findById(failed.id).get) must beFalse)
      val retried = s.scheduler.retry(failed.id).toOption.get
      val st = RoundMembershipHandler.stateOf(retried)
      new services.counts.RoundCountsRecompute(services.counts.RoundCountsRecompute.Settings(background = false, window = 2))
        .untilClean()
      atFailure and (retried.status === JobStatus.Done) and (sourceDq(r) === Seq(1L, 2L, 3L, 4L)) and
        (st.counts.left === 4L) and (ins(r).size === inBefore - 4) and (roundState(r) === OpenState) and
        (RoundImageInvariants.violations(r) must beEmpty) and (RoundCounts.drift(r) must beEmpty)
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
          s.scheduler.cancel(sql"SELECT id FROM job WHERE kind = ${RoundMembershipHandler.Kind}".map(_.long(1)).single().get)
        }))
        val job = started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why"))
        (job.status aka s"stopped=$stopped" must_== JobStatus.Cancelled) and
          (frozenSeen.toSeq === Seq((false, 1, Some(!stopped), if (stopped) Round.Status.Paused else Round.Status.Active))) and
          ((rows(r), votes(r), aside(r), round(r).minMpx, DistributionSource.currentSource(r), changes(r)) === before) and
          (roundState(r) === (if (stopped) StoppedState else OpenState))
      }.reduce(_ and _)
    }
  }
}
