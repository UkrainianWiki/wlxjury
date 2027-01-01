package services
package distribution
package jurors

import db.scalikejdbc._
import scalikejdbc._
import services.jobs._
import testkit.GateWait.{ProductionSeconds, withGateWait}
import testkit.{AnotherRequest, DbSpec, SerialGroup, TestData}

import java.util.concurrent.{CountDownLatch, Executors}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/** The quorum change's examples with another transaction at once ([[RoundQuorumJobSpec]] has the others): a row rated
  * between a trim's read and its lock, and the pause read, each as another request on a thread of its own; a vote in
  * progress that the change waits for, seen as root, and one refused while the change holds the round; votes between
  * the POST and the job's first step; and the round paused again by a Retry, read on another request's thread.
  */
class RoundQuorumJobLockSpec extends DbSpec with RoundQuorumJobFixture with SerialGroup {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root, runs another request on a thread of its own and runs its work on threads of its own"

  /** The rating a vote's page showed, which every vote names: its round's, a yes/no round here (`Round`'s default). */
  private val PageRates = Round.binaryRound.id

  /** [[Hooks]] whose trims run code before their rows are locked, as another request on a thread of its own, and
    * read whether the round is paused there the first time, on its own connection.
    */
  private class LockHooks(chunkRows: Int) extends Hooks(chunkRows) {
    @volatile var onLock: Option[Seq[Long] => Unit] = None
    @volatile var pausedSeen: Option[Boolean] = None
    override protected def beforeQuorumLock(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Unit = {
      // read on its own connection: the "stop" step that paused the round has committed
      if (pausedSeen.isEmpty) pausedSeen = Some(AnotherRequest(DB.readOnly(s => Round.isPaused(roundId)(s))))
      onLock.foreach { f => onLock = None; AnotherRequest(f(pageIds)) }
    }
  }

  // ── to fewer jurors ──────────────────────────────────────────────────────

  "a change to fewer jurors per file (2 → 1)" should {

    "keep a row rated just before the step locked it" in {
      val (round, js, admin, file) = setUp(3, 2, jurors = 2)
      val r = round.getId
      val Seq(a, b) = js
      val h = new LockHooks(chunkRows = 10)
      // committed on its own connection between the window's read and the rows' lock
      h.onLock = Some(_ =>
        DB.localTx { implicit s => TestData.rateVote(file(1), a.getId, r, 1); TestData.rateVote(file(1), b.getId, r, -1) })
      implicit val (service, _) = `inline`(h)
      val job = queued(change(service, round, 1, admin))
      (job.status === JobStatus.Done) and (rows(r, file(1)) === Seq(a.getId -> 1, b.getId -> -1)) and
        (perPage(r) === Map(file(1) -> 2, file(2) -> 1, file(3) -> 1)) and (RoundRebalanceHandler.quorumStateOf(
          job).above === 1L) and
        (h.pausedSeen must beSome(true)) and clean(r)
    }
  }

  // ── the airtight pause (the maintainer's decision of 2026-12-01) ─────────

  "a juror's vote beside a quorum change" should {

    // b's vote waits at the gate until the trim step commits, which must come before the gate's limit: production's
    // wait, not the tests' 1 s (GateWait)
    "hold the change back while a vote is in progress, which it then counts; refuse a vote while it holds the round" in
      withGateWait(ProductionSeconds) {
        val (round, js, admin, file) = setUp(4, 2, jurors = 2)
        val r = round.getId
        val Seq(a, b) = js
        val pool = Executors.newFixedThreadPool(3)
        implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(pool)
        try {
          val h = new LockHooks(chunkRows = 2)
          // in a trim step, the round held for update and frozen: b's vote on file 3 waits, then finds it paused
          @volatile var duringTrim: Option[Future[Either[Round.VoteGate, Int]]] = None
          h.onLock = Some(_ => duringTrim = Some(Future(VoteJdbc.rateIfOpen(file(3), b.getId, r, 1, PageRates))))
          val (service, _) = `inline`(h)
          // a's vote on file 1, past its gate (the round share-locked) when the change is confirmed
          val ready = new CountDownLatch(1)
          val go = new CountDownLatch(1)
          val voting = Future(DB.localTx { tx =>
            Round.voteGate(r, PageRates)(tx) must_=== Round.VoteGate.Open
            ready.countDown()
            go.await(30, SECONDS)
            TestData.rateVote(file(1), a.getId, r, 1)(tx)
          })
          ready.await(30, SECONDS) must beTrue
          val changing = Future(queued(change(service, round, 1, admin)))
          (LockWaits.lockWait(changing) === "LOCK WAIT") and {
            go.countDown()
            val voted = Await.result(voting, 30.seconds)
            val job = Await.result(changing, 60.seconds)
            val refused = duringTrim.map(Await.result(_, 30.seconds))
            (voted === 1) and (job.status === JobStatus.Done) and (refused must beSome(Left(Round.VoteGate.Paused))) and
              // a's vote, cast before the change, kept: b's open row of file 1 went
              (rows(r, file(1)) === Seq(a.getId -> 1)) and (perPage(r).values.toSet === Set(1)) and clean(r)
          }
        } finally pool.shutdownNow(): Unit
      }
  }

  "the confirm of a page shown before a vote" should {

    "check the confirmed outcome again at the job's stop: votes since the POST that change it leave nothing saved" in {
      // the votes land between the POST and the job's first step, before it locks the round
      def run(rateBoth: Boolean) = {
        val (round, js, admin, file) = setUp(3, 2, jurors = 2)
        val r = round.getId
        class FirstStep extends LockHooks(chunkRows = 10) {
          @volatile var first: Option[() => Unit] = None
          override def step(job: Job, ctx: StepContext): StepResult = {
            first.foreach { f => first = None; AnotherRequest(f()) }
            super.step(job, ctx)
          }
        }
        val h = new FirstStep
        h.first = Some(() => {
          TestData.rateVote(file(2), js.head.getId, r, 1)
          if (rateBoth) TestData.rateVote(file(2), js(1).getId, r, -1)
        })
        implicit val (service, _) = `inline`(h)
        val job = queued(change(service, round, 1, admin))
        (job, distribution(r), flags(r))
      }
      val (refused, refusedN, refusedFlags) = run(rateBoth = true)
      val (passed, passedN, _) = run(rateBoth = false)
      (refused.status === JobStatus.Failed) and
        (refused.failure.map(_.key) must beSome(RoundQuorum.OutcomeChangedKey)) and
        (RoundRebalanceHandler.quorumStateOf(refused).committed must beFalse) and (refusedN === 2) and
        (refusedFlags === (true -> 0)) and
        (passed.status === JobStatus.Done) and (passedN === 1)
    }

  }

  // ── pause and recovery ───────────────────────────────────────────────────

  "the quorum job's pause, Cancel, Retry and Abandon" should {

    "release the round on a failure in trim window 2, refuse Cancel, and Retry, the round paused again while it " +
      "works, to the result of an uninterrupted run" in {
        def run(failAt: Option[Int])
            : (Map[Long, Seq[Long]], Option[Either[String, Unit]], (Boolean, Int), Int, Option[Boolean]) = {
          val (round, js, admin, file) = setUp(8, 2, jurors = 3)
          val place = (1 to 8).map(i => file(i) -> i.toLong).toMap
          val r = round.getId
          val h = new LockHooks(chunkRows = 2)
          h.failAt = failAt
          val (service, scheduler) = `inline`(h)
          val job = queued(change(service, round, 1, admin))
          val afterFail = flags(r)
          val cancel = failAt.map { _ =>
            scheduler.cancelOrRefuse(job.id).fold(refused => Left(refused.messageKey), _ => Right(()))
          }
          val distributionAfterFail = distribution(r)
          // the Retry's first trim, read on another connection: the round paused again by the Retry before it works
          @volatile var pausedInRetry: Option[Boolean] = None
          h.onLock = Some(_ => pausedInRetry = Some(DB.readOnly(s => Round.isPaused(r)(s))))
          if (failAt.isDefined) scheduler.retry(job.id)
          // each file's holders by the file's place and the jurors' places in js: the two runs' files and accounts
          // have different ids
          val holders = sql"SELECT page_id, jury_id FROM vote WHERE round_id = $r ORDER BY page_id, jury_id"
            .map(rs => place(rs.long(1)) -> js.indexWhere(_.getId == rs.long(2)).toLong).list().groupMap(_._1)(_._2)
          JobJdbc.findById(job.id).get.status must_=== JobStatus.Done
          (holders, cancel, afterFail, distributionAfterFail, pausedInRetry)
        }
        val plain = run(None)
        val retried = run(Some(2))
        (retried._1 === plain._1) and (retried._2 must beSome(Left(RoundQuorum.CommittedKey))) and
          (retried._3 === (true -> 0)) and (retried._4 === 1) and (retried._5 must beSome(true))
      }
  }
}
