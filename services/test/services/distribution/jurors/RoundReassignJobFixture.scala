package services
package distribution
package jurors

import db.scalikejdbc._
import org.specs2.mutable.Specification
import play.api.Configuration
import scalikejdbc._
import services.jobs._
import services.{RoundService, TestRoundServices}
import testkit.TestData
import testkit.TestData.{addToContestCategory, newFiles}
import ua.org.wikimedia.wlx.jury.ContestJury

import java.util.concurrent.atomic.AtomicInteger

/** What [[RoundReassignJobSpec]] and [[RoundReassignJobLockSpec]] share: the rebalance handler with hooks, the
  * services on an inline scheduler, a contest, its files, jurors and round of the example's own (database-assigned
  * ids, [[testkit.Unique]] values), and the round's reads by its id.
  */
trait RoundReassignJobFixture extends TestDb { this: Specification =>

  /** The spec's session ([[testkit.DbSpecBase]]'s). */
  protected implicit val s: DBSession

  /** A rebalance handler whose reassign moves can fail once, run code with their rows locked, or
    * before "verify", or after a step's commit. Code run before a step, as another request on a thread of its own,
    * is [[RoundReassignJobLockSpec]]'s ([[beforeEachStep]]).
    */
  protected class Hooks(
      chunkRows: Int) extends RoundRebalanceHandler(Configuration("jobs.roundRebalance.chunkRows" -> chunkRows)) {
    val moves = new AtomicInteger()
    @volatile var failAt: Option[Int] = None
    @volatile var locked: Option[Seq[Long] => Unit] = None
    @volatile var atVerify: Option[() => Unit] = None
    @volatile var afterStep: Option[(String, () => Unit)] = None
    @volatile var sleepMs = 0L

    /** Run at the start of each step of this phase, before it takes the round's lock. */
    protected def beforeEachStep(phase: String): Unit = ()

    override def step(job: Job, ctx: StepContext): StepResult = {
      val phase = RoundRebalanceHandler.reassignStateOf(job).phase
      beforeEachStep(phase)
      val result = super.step(job, ctx)
      afterStep.filter(_._1 == phase).foreach { case (_, f) => afterStep = None; ctx.afterCommit(f()) }
      result
    }
    override protected def beforeReassign(roundId: Long, voteIds: Seq[Long])(implicit session: DBSession): Unit = {
      val n = moves.incrementAndGet()
      if (sleepMs > 0) Thread.sleep(sleepMs)
      locked.foreach { f => locked = None; f(voteIds) }
      if (failAt.contains(n)) { failAt = None; throw new RuntimeException(s"simulated failure in move $n") }
    }
    override protected def beforeReassignVerify(roundId: Long)(implicit session: DBSession): Unit =
      atVerify.foreach { f => atVerify = None; f() }
  }

  protected def `inline`(h: RoundRebalanceHandler): (RoundRebalanceService, JobScheduler) = {
    val s = TestRoundServices.inlineScheduler(h)
    (new RoundRebalanceService(s), s)
  }

  protected val roundService: RoundService = TestRoundServices.roundService()

  /** A contest of `n` files, `jurors` jurors in a round created and distributed with each file to
    * `perFile` jurors (0: every juror), open; its admin, and file i's page id (from 1, ascending in i).
    */
  protected def setUp(n: Int, perFile: Int, jurors: Int, rates: Rates = Round.binaryRound, criteria: Seq[Long] = Nil)
      : (Round, Seq[User], User, Int => Long) = {
    implicit val contest: ContestJury = newContest()
    val imgs = newFiles(n)(i => s"12-345-$i")
    addToContestCategory(contest.getId, imgs)
    val js = createUsers("jury", 1 to jurors).sortBy(_.getId)
    val admin = createUsers("admin", 200).head
    val round = roundService.createNewRound(
      Round(None, 0, Some("R"), contest.getId, distribution = perFile, rates = rates, active = true,
        criterionIds = criteria),
      js.map(_.getId))
    (Round.findById(round.getId).get, js, admin, i => imgs(i - 1).pageId)
  }

  protected def rows(r: Long, jurorId: Long): Seq[(Long, Int)] =
    sql"SELECT page_id, rate FROM vote WHERE round_id = $r AND jury_id = $jurorId ORDER BY page_id"
      .map(rs => rs.long(1) -> rs.int(2)).list()

  protected def asideRows(r: Long, jurorId: Long): Seq[Long] =
    sql"SELECT page_id FROM vote_aside WHERE round_id = $r AND jury_id = $jurorId ORDER BY page_id".map(_.long(1)).list()

  protected def unrated(r: Long, ids: Seq[Long]): Map[Long, Long] = RoundRebalanceHandler.unratedCounts(r, ids)

  protected def perPage(r: Long): Map[Long, Int] =
    sql"SELECT page_id, COUNT(*) FROM vote WHERE round_id = $r GROUP BY page_id".map(rs =>
      rs.long(1) -> rs.int(2)).list().toMap

  protected def pairsUnique(r: Long): Boolean =
    sql"SELECT COUNT(*) = COUNT(DISTINCT page_id, jury_id) FROM vote WHERE round_id = $r".map(_.boolean(1)).single().get

  protected def roundFiles(r: Long): Seq[(Long, String)] =
    sql"SELECT page_id, status FROM round_image WHERE round_id = $r ORDER BY page_id".map(rs =>
      rs.long(1) -> rs.string(2)).list()

  protected def origins(r: Long): Seq[(Long, String, Option[Long])] =
    sql"SELECT page_id, added_how, added_by_job_id FROM round_image WHERE round_id = $r ORDER BY page_id"
      .map(rs => (rs.long(1), rs.string(2), rs.longOpt(3))).list()

  protected def flags(r: Long): (Boolean, Int) =
    sql"SELECT active, freeze_count FROM round WHERE id = $r".map(rs => rs.boolean(1) -> rs.int(2)).single().get

  protected def roundUser(r: Long, userId: Long): Option[Boolean] =
    sql"SELECT active FROM round_user WHERE round_id = $r AND user_id = $userId".map(_.boolean(1)).single()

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
    sql"SELECT id FROM job WHERE kind = ${RoundRebalanceHandler.Kind} AND contest_id = $contestId"
      .map(_.long(1)).list().flatMap(JobJdbc.findById(_))

  /** x's files that y holds too, in vote. */
  protected def sharedWith(r: Long, x: User, y: User): Seq[Long] = {
    val ys = rows(r, y.getId).map(_._1).toSet
    rows(r, x.getId).map(_._1).filter(ys)
  }

  /** A row of `juror` for the page set aside (as a deletion or disqualification left it), unrated. */
  protected def asideFor(r: Long, page: Long, juror: User): Unit = DB.localTx { implicit s =>
    TestData.insertVote(page, 0, juror.getId, r)
    sql"INSERT INTO vote_aside SELECT * FROM vote WHERE round_id = $r AND page_id = $page AND jury_id = ${juror.getId}".update()
    sql"DELETE FROM vote WHERE round_id = $r AND page_id = $page AND jury_id = ${juror.getId}".update()
  }

  protected def stateOf(jobId: Long): ReassignState = RoundRebalanceHandler.reassignStateOf(JobJdbc.findById(jobId).get)
}
