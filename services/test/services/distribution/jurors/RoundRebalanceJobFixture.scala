package services
package distribution
package jurors

import db.scalikejdbc._
import org.specs2.mutable.Specification
import play.api.Configuration
import scalikejdbc._
import services.jobs._
import services.{RoundService, TestRoundServices}
import testkit.TestData.{addToContestCategory, newFiles}
import testkit.Unique
import ua.org.wikimedia.wlx.jury.ContestJury

import java.util.concurrent.atomic.AtomicInteger

/** What [[RoundRebalanceJobSpec]] and [[RoundRebalanceJobLockSpec]] share: the rebalance handlers with hooks, the
  * services on an inline scheduler, a contest, its files, jurors and round of the example's own (database-assigned
  * ids, [[Unique]] values), and the round's reads by its id.
  */
trait RoundRebalanceJobFixture extends TestDb { this: Specification =>

  /** The spec's session ([[testkit.DbSpecBase]]'s). */
  protected implicit val s: DBSession

  /** A rebalance handler whose "give" steps can fail once, or run code after their commit. Code run in a give's
    * transaction as another request on a thread of its own, and a gate before each step, are
    * [[RoundRebalanceJobLockSpec]]'s ([[onGive]], [[beforeEachStep]]).
    */
  protected class TestRebalance(chunkRows: Int)
      extends RoundRebalanceHandler(Configuration("jobs.roundRebalance.chunkRows" -> chunkRows)) {
    val gives = new AtomicInteger()
    @volatile var failAtGive: Option[Int] = None
    @volatile var afterGive: Option[(Int, () => Unit)] = None
    @volatile var sleepMs = 0L

    /** Run in the n-th give's transaction, before its rows are given. */
    protected def onGive(n: Int): Unit = ()

    /** Run at the start of each step, before its transaction. */
    protected def beforeEachStep(): Unit = ()

    override protected def beforeGive(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Unit = {
      val n = gives.incrementAndGet()
      if (sleepMs > 0) Thread.sleep(sleepMs)
      onGive(n)
      if (failAtGive.contains(n)) { failAtGive = None; throw new RuntimeException(s"simulated failure in give $n") }
    }

    override def step(job: Job, ctx: StepContext): StepResult = {
      beforeEachStep()
      val before = gives.get
      val result = super.step(job, ctx)
      if (gives.get > before) afterGive.filter(_._1 == gives.get).foreach { case (_, f) =>
        afterGive = None; ctx.afterCommit(f())
      }
      result
    }
  }

  protected def `inline`(h: RoundRebalanceHandler): (RoundRebalanceService, JobScheduler) = {
    val s = TestRoundServices.inlineScheduler(h)
    (new RoundRebalanceService(s), s)
  }

  protected val roundService: RoundService = TestRoundServices.roundService()

  // ── fixture ────────────────────────────────────────────────────────────────

  /** A contest of `n` files in its category, `jurors` jurors in a round created and distributed
    * with every file to every juror (open), one more contest juror (`y`) outside it, its admin, and file i's page id
    * (from 1, ascending in i).
    */
  protected def setUp(n: Int, jurors: Int = 3, rates: Rates = Round.binaryRound, criteria: Seq[Long] = Nil)
      : (ContestJury, Round, Seq[User], User, User, Int => Long) = {
    implicit val contest: ContestJury = newContest()
    val imgs = newFiles(n)(i => s"12-345-$i")
    addToContestCategory(contest.getId, imgs)
    val js = createUsers("jury", 1 to jurors).sortBy(_.getId)
    val y = createUsers("jury", 100).head
    val admin = createUsers("admin", 200).head
    val round = roundService.createNewRound(
      Round(None, 0, Some("R"), contest.getId, distribution = 0, rates = rates, active = true, criterionIds = criteria),
      js.map(_.getId))
    (contest, Round.findById(round.getId).get, js, y, admin, i => imgs(i - 1).pageId)
  }

  protected def rows(roundId: Long, jurorId: Long): Seq[(Long, Int)] =
    sql"SELECT page_id, rate FROM vote WHERE round_id = $roundId AND jury_id = $jurorId ORDER BY page_id"
      .map(rs => rs.long(1) -> rs.int(2)).list()

  protected def allVotes(roundId: Long): Seq[(Long, Long, Int)] =
    sql"SELECT page_id, jury_id, rate FROM vote WHERE round_id = $roundId ORDER BY page_id, jury_id"
      .map(rs => (rs.long(1), rs.long(2), rs.int(3))).list()

  protected def flags(roundId: Long): (Boolean, Int) =
    sql"SELECT active, freeze_count FROM round WHERE id = $roundId".map(rs => rs.boolean(1) -> rs.int(2)).single().get

  protected def roundUser(roundId: Long, userId: Long): Option[Boolean] =
    sql"SELECT active FROM round_user WHERE round_id = $roundId AND user_id = $userId".map(_.boolean(1)).single()

  protected def origins(roundId: Long): Seq[(Long, String, Option[Long])] =
    sql"SELECT page_id, added_how, added_by_job_id FROM round_image WHERE round_id = $roundId ORDER BY page_id"
      .map(rs => (rs.long(1), rs.string(2), rs.longOpt(3))).list()

  protected def signature(round: Round)(implicit s: RoundRebalanceService) = s.preview(round, 0L)(this.s).signature

  protected def queued(outcome: RoundRebalanceService.Outcome): Job = outcome match {
    case RoundRebalanceService.Queued(job) => job
    case other                             => throw new IllegalStateException(s"not queued: $other")
  }

  protected def refusedKey(outcome: RoundRebalanceService.Outcome): Option[String] = outcome match {
    case RoundRebalanceService.Refused(e) => Some(e.key)
    case _                                => None
  }

  /** The rebalance jobs of the example's contest: other examples' jobs stay (testing practices §2.1a). */
  protected def rebalanceJobs(contestId: Long): Seq[Job] =
    sql"SELECT id FROM job WHERE kind = ${RoundRebalanceHandler.Kind} AND contest_id = $contestId".map(_.long(1)).list()
      .flatMap(JobJdbc.findById(_))

  /** A round of `n` files, each to `perFile` of `jurors` jurors, created and distributed; file i's page id (from 1,
    * ascending in i).
    */
  protected def setUpN(n: Int, perFile: Int, jurors: Int, rates: Rates = Round.binaryRound, criteria: Seq[Long] = Nil)
      : (Round, Seq[User], User, User, Int => Long) = {
    implicit val contest: ContestJury = newContest()
    val imgs = newFiles(n)(i => s"12-345-$i")
    addToContestCategory(contest.getId, imgs)
    val js = createUsers("jury", 1 to jurors).sortBy(_.getId)
    val y = createUsers("jury", 100).head
    val admin = createUsers("admin", 200).head
    val round = roundService.createNewRound(
      Round(None, 0, Some("R"), contest.getId, distribution = perFile, rates = rates, active = true,
        criterionIds = criteria),
      js.map(_.getId))
    (Round.findById(round.getId).get, js, y, admin, i => imgs(i - 1).pageId)
  }

  protected def unrated(r: Long, ids: Seq[Long]): Map[Long, Long] = RoundRebalanceHandler.unratedCounts(r, ids)

  protected def perPage(r: Long): Map[Long, Int] =
    sql"SELECT page_id, COUNT(*) FROM vote WHERE round_id = $r GROUP BY page_id".map(rs =>
      rs.long(1) -> rs.int(2)).list().toMap

  protected def pairsUnique(r: Long): Boolean =
    sql"SELECT COUNT(*) = COUNT(DISTINCT page_id, jury_id) FROM vote WHERE round_id = $r".map(_.boolean(1)).single().get

  /** A move handler that fails its `failAt`th move (before its rows move). Code run before its locks or with its rows
    * locked, as another request on a thread of its own, is [[RoundRebalanceJobLockSpec]]'s ([[beforeLocks]],
    * [[whileLocked]]).
    */
  protected class MoveHooks(chunkRows: Int) extends TestRebalance(chunkRows) {
    val moves = new AtomicInteger()
    @volatile var failAt: Option[Int] = None

    /** Run before a move's locks, with its rows' vote ids. */
    protected def beforeLocks(voteIds: Seq[Long]): Unit = ()

    /** Run with a move's rows locked, before they move. */
    protected def whileLocked(voteIds: Seq[Long]): Unit = ()

    override protected def beforeLock(roundId: Long, voteIds: Seq[Long])(implicit session: DBSession): Unit =
      beforeLocks(voteIds)
    override protected def beforeMove(roundId: Long, voteIds: Seq[Long])(implicit session: DBSession): Unit = {
      val n = moves.incrementAndGet()
      whileLocked(voteIds)
      if (failAt.contains(n)) { failAt = None; throw new RuntimeException(s"simulated failure in move $n") }
    }
  }

  protected def voteRow(id: Long): Option[(Long, Long, Int)] =
    sql"SELECT page_id, jury_id, rate FROM vote WHERE id = $id".map(rs => (rs.long(1), rs.long(2), rs.int(3))).single()

  /** The juror's wiki account set to a name of the example's own from `base` ([[Unique.wikiName]]: `Juror Y <n>`),
    * typed with `_` for a space, and these files authored by it as the import stores an author (MediaWiki's form, with
    * spaces): the name.
    */
  protected def authoredBy(juror: User, base: String, pages: Seq[Long]): String = {
    val name = Unique.wikiName(base)
    sql"UPDATE users SET wiki_account = ${name.replace(' ', '_')} WHERE id = ${juror.getId}".update()
    if (pages.nonEmpty)
      sql"UPDATE images SET author = $name WHERE page_id IN ($pages)".update()
    name
  }

  /** The round's active flag, freeze count, saved flag and status. */
  protected def roundState(r: Long): (Boolean, Int, Option[Boolean], String) =
    sql"SELECT active, freeze_count, active_before_freeze, status FROM round WHERE id = $r"
      .map(rs => (rs.boolean(1), rs.int(2), rs.booleanOpt(3), rs.string(4))).single().get

  /** Stopped, as its Stop leaves it, and as every path of the job must leave it. */
  protected val StoppedState = (false, 0, None, Round.Status.Paused)

  /** Held by the add's own freeze while stopped. */
  protected val FrozenStopped = (false, 1, Some(false), Round.Status.Paused)

  /** Stops the round as its Stop button does. */
  protected def stop(r: Long): Round = {
    require(Round.setActiveGuarded(r, active = false))
    Round.findById(r).get
  }

}
