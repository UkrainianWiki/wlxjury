package services
package distribution
package jurors

import db.scalikejdbc._
import org.specs2.mutable.Specification
import play.api.Configuration
import scalikejdbc._
import services.counts.RoundCountsRecompute
import services.jobs._
import services.{RoundService, TestRoundServices}
import testkit.TestData.{addToContestCategory, newFiles}
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{AverageRule, ContestJury}

import java.util.concurrent.atomic.AtomicInteger
import scala.annotation.tailrec
import scala.concurrent.duration._

/** What [[RoundQuorumJobSpec]] and [[RoundQuorumJobLockSpec]] share: the rebalance handler with hooks, the services on
  * an inline scheduler, a contest, its files, jurors and round of the example's own (database-assigned ids,
  * [[Unique]] values), the round's reads by its id, and the round's recount.
  */
trait RoundQuorumJobFixture extends TestDb { this: Specification =>

  /** The spec's session ([[testkit.DbSpecBase]]'s). */
  protected implicit val s: DBSession

  /** A rebalance handler whose trims can fail once, or run code in its "verify" step or after a step's commit. Code
    * run before a trim's rows are locked, on another request's thread, is [[RoundQuorumJobLockSpec]]'s.
    */
  protected class Hooks(
      chunkRows: Int) extends RoundRebalanceHandler(Configuration("jobs.roundRebalance.chunkRows" -> chunkRows)) {
    val trims = new AtomicInteger()
    @volatile var failAt: Option[Int] = None
    override protected def beforeQuorumTrim(roundId: Long, voteIds: Seq[Long])(implicit session: DBSession): Unit = {
      val n = trims.incrementAndGet()
      if (failAt.contains(n)) { failAt = None; throw new RuntimeException(s"simulated failure in trim $n") }
    }
    @volatile var onVerify: Option[DBSession => Unit] = None
    override protected def beforeQuorumVerify(roundId: Long)(implicit session: DBSession): Unit =
      onVerify.foreach { f => onVerify = None; f(session) }

    /** Code run once after the commit of the job's n-th step. */
    @volatile var afterStepN: Option[(Int, () => Unit)] = None
    private val stepsRun = new AtomicInteger()
    override def step(job: Job, ctx: StepContext): StepResult = {
      val n = stepsRun.incrementAndGet()
      val result = super.step(job, ctx)
      afterStepN.filter(_._1 == n).foreach { case (_, f) => afterStepN = None; ctx.afterCommit(f()) }
      result
    }
  }

  protected def `inline`(h: RoundRebalanceHandler): (RoundRebalanceService, JobScheduler) = {
    val s = TestRoundServices.inlineScheduler(h)
    (new RoundRebalanceService(s), s)
  }

  protected val roundService: RoundService = TestRoundServices.roundService()

  /** A contest of `n` files, `jurors` jurors (wiki accounts "Juror i <n>", the example's own, [[Unique.wikiName]]) in a
    * round created and distributed with each file to `perFile` jurors (0: every juror), open; its admin, and file i's
    * page id (from 1, ascending in i).
    */
  protected def setUp(n: Int, perFile: Int, jurors: Int, rates: Rates = Round.binaryRound, criteria: Seq[Long] = Nil,
      averageRule: AverageRule = AverageRule.Default): (Round, Seq[User], User, Int => Long) = {
    implicit val contest: ContestJury = newContest()
    val imgs = newFiles(n)(i => s"12-345-$i")
    addToContestCategory(contest.getId, imgs)
    val js = createUsers("jury", 1 to jurors).sortBy(_.getId)
    js.zipWithIndex.foreach { case (j, i) =>
      sql"UPDATE users SET wiki_account = ${Unique.wikiName(s"Juror ${i + 1}")} WHERE id = ${j.getId}".update()
    }
    val admin = createUsers("admin", 200).head
    val round = roundService.createNewRound(
      Round(None, 0, Some("R"), contest.getId, distribution = perFile, rates = rates, active = true,
        criterionIds = criteria,
        averageRule = averageRule),
      js.map(_.getId))
    (Round.findById(round.getId).get, js.map(j => User.findById(j.getId).get), admin, i => imgs(i - 1).pageId)
  }

  /** The wiki account setUp gave juror `j`: the author of a file of theirs. */
  protected def author(j: User): String = j.wikiAccount.get

  protected def rows(r: Long, page: Long): Seq[(Long, Int)] =
    sql"SELECT jury_id, rate FROM vote WHERE round_id = $r AND page_id = $page ORDER BY jury_id".map(rs =>
      rs.long(1) -> rs.int(2)).list()

  protected def jurorPages(r: Long, jurorId: Long): Seq[Long] =
    sql"SELECT page_id FROM vote WHERE round_id = $r AND jury_id = $jurorId ORDER BY page_id".map(_.long(1)).list()

  protected def perPage(r: Long): Map[Long, Int] =
    sql"SELECT page_id, COUNT(*) FROM vote WHERE round_id = $r GROUP BY page_id".map(rs =>
      rs.long(1) -> rs.int(2)).list().toMap

  protected def pairsUnique(r: Long): Boolean =
    sql"SELECT COUNT(*) = COUNT(DISTINCT page_id, jury_id) FROM vote WHERE round_id = $r".map(_.boolean(1)).single().get

  protected def asideRows(r: Long): Seq[(Long, Long, Int)] =
    sql"SELECT page_id, jury_id, rate FROM vote_aside WHERE round_id = $r ORDER BY page_id, jury_id"
      .map(rs => (rs.long(1), rs.long(2), rs.int(3))).list()

  protected def flags(r: Long): (Boolean, Int) =
    sql"SELECT active, freeze_count FROM round WHERE id = $r".map(rs => rs.boolean(1) -> rs.int(2)).single().get

  protected def distribution(r: Long): Int = Round.findById(r).get.distribution

  protected def changes(r: Long): Seq[(String, Option[String], Option[String])] =
    sql"""SELECT kind, JSON_UNQUOTE(JSON_EXTRACT(detail, '$$.path')), comment FROM contest_change
          WHERE JSON_EXTRACT(detail, '$$.round') = $r ORDER BY id"""
      .map(rs => (rs.string(1), rs.stringOpt(2), rs.stringOpt(3))).list()

  /** The jury and the plan's outcome as the page shows them for N `to`. */
  protected def shown(round: Round, to: Int): (String, String) = {
    val p = RoundQuorum.preview(round, Some(to))
    (p.signature, p.plan.fold("-")(_.outcome))
  }

  protected def change(service: RoundRebalanceService, round: Round, to: Int, admin: User)
      : RoundRebalanceService.Outcome = {
    val fresh = Round.findById(round.getId).get
    val (jury, outcome) = shown(fresh, to)
    service.quorum(fresh, fresh.distribution, to, admin, jury, outcome)
  }

  protected def queued(outcome: RoundRebalanceService.Outcome): Job = outcome match {
    case RoundRebalanceService.Queued(job) => JobJdbc.findById(job.id).get
    case other                             => throw new IllegalStateException(s"not queued: $other")
  }

  protected def refusedKey(outcome: RoundRebalanceService.Outcome): Option[String] = outcome match {
    case RoundRebalanceService.Refused(e) => Some(e.key)
    case _                                => None
  }

  protected def plan(round: Round, to: Int): RoundQuorum.Plan =
    RoundQuorum.preview(Round.findById(round.getId).get, Some(to)).plan.get

  /** The round's invariants hold, and its stored counts are its votes': marked for a recount by the job's writes, or
    * equal to them; after the recount ([[recount]]), equal.
    */
  protected def clean(r: Long) = {
    val consistent = !RoundCounts.isClean(r) || RoundCounts.drift(r).isEmpty
    recount(r)
    (consistent must beTrue) and (RoundCounts.isClean(r) must beTrue) and (RoundCounts.drift(r) must beEmpty) and
      (RoundImageInvariants.violations(r) must beEmpty)
  }

  /** The recount of the example's round only, as the background job's pass over it: no other round's marks or
    * recounts touched, so a spec beside this one that reads a round it just made dirty sees it dirty. A pass leaves
    * the round for a later tick while another transaction holds it (busy), so a pass that met it busy repeats, as the
    * job's next ticks would, for 10 s at most; one that didn't must have cleaned it (as
    * `RoundImageVotelessReadersSpec`'s).
    */
  private def recount(r: Long): Unit = {
    val recompute = new RoundCountsRecompute(RoundCountsRecompute.Settings(background = false, window = 50))
    val deadline = 10.seconds.fromNow
    @tailrec def pass(): Unit = {
      val summary = recompute.untilClean(r)
      if (!RoundCounts.isClean(r)) {
        if (summary.busy == 0)
          throw new IllegalStateException(s"round $r not clean after a pass that met no busy round: $summary")
        if (deadline.isOverdue())
          throw new IllegalStateException(s"round $r still busy after ${10.seconds}: $summary")
        Thread.sleep(50)
        pass()
      }
    }
    pass()
  }
}
