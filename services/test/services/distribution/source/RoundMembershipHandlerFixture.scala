package services
package distribution
package source

import db.scalikejdbc._
import org.specs2.mutable.Specification
import scalikejdbc._
import services.imports.{CommonsSource, FakeCommonsSource, FakeFile}
import services.jobs._
import services.{RoundService, TestRoundServices}
import testkit.TestData
import testkit.TestData.addContestFiles
import ua.org.wikimedia.wlx.jury.UploadWindow
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

import java.time.{Instant, LocalDate, ZoneId}
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable

/** What [[RoundMembershipHandlerSpec]] and [[RoundMembershipHandlerLockSpec]] share: the handler with hooks, the
  * services on an inline scheduler, contests of files of the example's own ([[ExamplePages]]), the round's reads by
  * its id, and the upload dates' fixture.
  */
trait RoundMembershipHandlerFixture extends TestDb { this: Specification =>

  /** The spec's session ([[testkit.DbSpecBase]]'s). */
  protected implicit val s: DBSession

  /** The rating a vote's page showed, which every vote names: its round's, a yes/no round here (`Round`'s default). */
  protected val PageRates = Round.binaryRound.id

  /** A membership handler with hooks: a "remove" window that fails once, code run before a window's votes are
    * locked or in a "remove" window (another request's work, made on a thread of its own by the spec that sets it:
    * [[RoundMembershipHandlerLockSpec]]), and code run after the commit of a step that started in a given phase.
    */
  protected class TestMembership(distribution: RoundDistributionHandler, preview: RoundSourcePreviewHandler)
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
      atLock.foreach(f => f(pageIds))

    override protected def beforeRemove(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Unit = {
      val n = removes.incrementAndGet()
      duringRemove.foreach(f => f())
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
  protected final class Setup(chunkRows: Int = 6, commons: CommonsSource = TestRoundServices.emptyCommons) {
    val distribution: RoundDistributionHandler = TestRoundServices.handler(chunkRows = chunkRows, commons = commons)
    val preview = new RoundSourcePreviewHandler(distribution)
    val membership = new TestMembership(distribution, preview)
    val scheduler: JobScheduler = TestRoundServices.inlineScheduler(distribution, preview, membership)
    val rounds = new RoundService(Round, scheduler, distribution, PoolTxRunner)
    val previews = new SourcePreviewService(scheduler)
    val edits = new RoundMembershipService(scheduler)
  }

  // ── fixture ────────────────────────────────────────────────────────────────

  /** Files 1-4 small (0.8 Mpx), 5 and up large (6 Mpx). */
  protected def images(ids: Seq[Long])(implicit files: ExamplePages): Seq[Image] =
    ids.map(i =>
      Image(files(i), files.title(i), None, None, if (i <= 4) 1000 else 3000, if (i <= 4) 800 else 2000,
        Some(s"14-101-$i")))

  protected def addImages(contest: ContestJury, ids: Seq[Long])(implicit files: ExamplePages): Unit = {
    val imgs = images(ids)
    addContestFiles(contest.getId, imgs)
  }

  /** A contest of `n` files, three jurors and an admin. */
  protected def contestOf(n: Int = 12)(implicit files: ExamplePages): (ContestJury, Seq[User], User) = {
    implicit val contest: ContestJury = newContest()
    addImages(contest, (1 to n).map(_.toLong))
    (contest, createUsers("jury", 1, 2, 3).sortBy(_.getId), createUsers("admin", 200).head)
  }

  /** A yes/no round of every contest file, every file to every juror, distributed and open. */
  protected def openRound(s: Setup, contest: ContestJury, jurors: Seq[User], name: String = "R",
      edit: Round => Round = identity): Long =
    s.rounds.createNewRound(edit(Round(None, 0, Some(name), contest.getId, active = true, rates = Round.binaryRound)),
      jurors.map(_.getId)).getId

  protected def round(id: Long): Round = Round.findById(id).get

  /** `stored` with `edit`'s filters and its upload-date rule (the edit's window: the stored one unless it sets another). */
  protected def proposed(stored: Round, edit: Round => Round): Round = {
    val edited = edit(stored)
    val canonical = RoundService.withFilters(stored, edited).copy(uploadWindow = edited.uploadWindow)
      .withFixedCategories.withCanonicalCategoryRule
    canonical.withExplicitTopOrder(RoundDistributionHandler.previousRounds(canonical).exists(_.isBinary))
  }

  /** A done preview of `edit` on round `r`. */
  protected def previewOf(setup: Setup, r: Long, edit: Round => Round, mode: String = "all", by: User): Job = {
    val job = setup.previews.start(proposed(round(r), edit), mode, by.id).asInstanceOf[SourcePreviewService.Started].job
    val done = JobJdbc.findById(job.id).get
    require(done.status == JobStatus.Done, s"preview ${job.id}: ${done.status} ${done.failure}")
    done
  }

  protected def started(outcome: RoundMembershipService.Outcome): Job = outcome match {
    case RoundMembershipService.Started(job) => JobJdbc.findById(job.id).get
    case other                               => throw new IllegalStateException(s"not started: $other")
  }

  /** The round's files by the spec's numbers ([[ExamplePages]]), with their status and disqualification code. */
  protected def rows(r: Long)(implicit files: ExamplePages): Seq[(Long, String, Option[String])] =
    sql"SELECT page_id, status, dq_code FROM round_image WHERE round_id = $r ORDER BY page_id"
      .map(rs => (files.index(rs.long(1)), rs.string(2), rs.stringOpt(3))).list()

  /** The round's votes: id, file (by the spec's number), juror, rate. */
  protected def votes(r: Long)(implicit files: ExamplePages): Seq[(Long, Long, Long, Int)] =
    sql"SELECT id, page_id, jury_id, rate FROM vote WHERE round_id = $r ORDER BY id".map(rs =>
      (rs.long(1), files.index(rs.long(2)), rs.long(3), rs.int(4))).list()

  /** The round's votes moved aside, as [[votes]]. */
  protected def aside(r: Long)(implicit files: ExamplePages): Seq[(Long, Long, Long, Int)] =
    sql"SELECT id, page_id, jury_id, rate FROM vote_aside WHERE round_id = $r ORDER BY id".map(rs =>
      (rs.long(1), files.index(rs.long(2)), rs.long(3), rs.int(4))).list()

  /** A preview's files of a category by the spec's numbers. */
  protected implicit class DiffNumbers(diff: SourcePreview.Diff) {
    def numbers(category: String)(implicit files: ExamplePages): Seq[Long] = diff.ids(category).map(files.index)
  }

  /** The round's active flag, freeze count, saved flag and status. */
  protected def roundState(r: Long): (Boolean, Int, Option[Boolean], String) =
    sql"SELECT active, freeze_count, active_before_freeze, status FROM round WHERE id = $r"
      .map(rs => (rs.boolean(1), rs.int(2), rs.booleanOpt(3), rs.string(4))).single().get

  protected val OpenState = (true, 0, None, Round.Status.Active)
  protected val StoppedState = (false, 0, None, Round.Status.Paused)

  protected def stop(r: Long): Unit = require(Round.setActiveGuarded(r, active = false))

  protected def ins(r: Long)(
      implicit files: ExamplePages): Seq[Long] = rows(r).filter(_._2 == RoundImageJdbc.Status.In).map(_._1)
  protected def sourceDq(r: Long)(implicit files: ExamplePages): Seq[Long] =
    rows(r).filter(_._3.contains(RoundImageJdbc.DqCode.Source)).map(_._1)

  protected def changes(r: Long): Seq[(String, Option[String], Option[String])] =
    sql"""SELECT kind, JSON_UNQUOTE(JSON_EXTRACT(detail, '$$.path')), comment FROM contest_change
          WHERE JSON_EXTRACT(detail, '$$.round') = $r ORDER BY id"""
      .map(rs => (rs.string(1), rs.stringOpt(2), rs.stringOpt(3))).list()

  protected def fills(r: Long): Seq[Job] =
    sql"SELECT id FROM job WHERE kind = ${RoundDistributionHandler.Kind} AND subject_id = $r ORDER BY id"
      .map(_.long(1)).list().flatMap(JobJdbc.findById(_)).filter(RoundDistributionHandler.fillOnly)

  /** The juror's vote on the spec's file `page` cast, as a juror's vote is written: its file's counts marked dirty in
    * the same transaction ([[VoteJdbc.rate]], without the gallery's gate, so also in a paused or frozen round). Written
    * without the mark, a rate that commits while another spec's recompute (`RoundCountsRecompute.untilClean`, which
    * recounts every round) has read the votes and not yet committed is lost to the counts, and the round is left clean
    * with them wrong: [[RoundImageInvariants]]' invariant 5 failed so once at 8 specs in flight (the parallel-tests
    * plan's specs-ab). With the mark the file stays dirty for the next pass.
    */
  protected def cast(r: Long, page: Long, juror: User, rate: Int = 1)(implicit files: ExamplePages): Unit =
    DB.localTx(tx => VoteJdbc.rate(files(page), juror.getId, r, rate)(tx)): Unit

  /** Votes cast on files 2 (voted, to leave) and 6 (stays), and the edit leaving files 1-4 out. */
  protected val minSize: Round => Round = _.copy(minMpx = Some(1))

  protected val inside = Instant.parse("2026-05-10T12:00:00Z")
  protected val early = Instant.parse("2026-04-10T12:00:00Z")
  protected val late = Instant.parse("2026-06-10T12:00:00Z")
  protected val kyiv = ZoneId.of("Europe/Kyiv")
  protected def window(first: LocalDate, last: LocalDate) =
    UploadWindow.of(UploadWindow.Custom, first, last, kyiv)
  protected val may = window(LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31))
  protected def file(i: Long, at: Option[Instant])(implicit files: ExamplePages) = FakeFile(images(Seq(i)).head,
    firstUpload = at.map(a => CommonsSource.FirstUpload(Some(a), Some("Uploader"))))
  protected def firstUpload(ids: Seq[Long], at: Option[Instant], checked: Boolean = true)(
      implicit files: ExamplePages): Unit =
    sql"""UPDATE images SET first_upload_ms = ${at.map(_.toEpochMilli)},
      first_upload_checked = $checked WHERE page_id IN (${files(ids)})""".update(): Unit

  /** An open round of files 1-12 with no date rule: 5 first uploaded early, 6 late (voted), 7 with no time on Commons,
    * 8 and 9 not checked yet (Commons answers 9 late, never 8), 2 early too (small: it fails the size rule as well).
    */
  protected def dated(chunkRows: Int = 6)(implicit files: ExamplePages): (Setup, Long, User, Seq[User]) = {
    val fx = new Setup(chunkRows = chunkRows,
      commons = new FakeCommonsSource((1L to 12L).map(i => file(i, if (i == 9L) Some(late) else None))))
    val (contest, jurors, admin) = contestOf()
    val r = openRound(fx, contest, jurors)
    firstUpload(1L to 12L, Some(inside))
    firstUpload(Seq(2L, 5L), Some(early))
    firstUpload(Seq(6L), Some(late))
    firstUpload(Seq(7L), None)
    firstUpload(Seq(8L, 9L), None, checked = false)
    TestData.rateVote(files(6), jurors.head.getId, r, 1)
    (fx, r, admin, jurors)
  }
}
