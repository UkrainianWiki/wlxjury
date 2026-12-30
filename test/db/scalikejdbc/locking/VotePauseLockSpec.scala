package db.scalikejdbc
package locking

import com.typesafe.config.{Config, ConfigFactory}
import org.intracer.wmua.{ContestJury, CriteriaRate, Image}
import scalikejdbc._
import services.distribution.{RoundDistributionHandler, RoundRebalanceHandler}
import testkit.TestData
import testkit.Unique
import testkit.{DbSpec, SerialGroup}

import java.io.File
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/** The airtight pause (the maintainer's decision of 2026-12-01, db practices §7.1): a juror's vote reads its round
  * share-locked first in its transaction ([[Round.voteGate]], [[VoteJdbc.rateIfOpen]],
  * [[CriteriaRate.rateCriterionIfOpen]]). A job's freeze, under the round's `FOR UPDATE`, waits for a vote in
  * progress, which commits first; a vote that starts while the freeze is held waits for its commit and is refused,
  * paused. No vote lands in a frozen round, and votes beside a job's steps finish without a deadlock. Two
  * connections and `INNODB_TRX` `LOCK WAIT`, as [[WritePathLockSpec]].
  */
class VotePauseLockSpec extends DbSpec with SerialGroup {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root and runs its work on threads of its own"

  /** The rating a vote's page showed, which every vote names: its round's, a yes/no round here (`Round`'s default). */
  private val PageRates = Round.binaryRound.id

  private def lockWait(waiter: Future[_]): String = LockWaits.lockWait(waiter)

  private def withPool[A](threads: Int = 2)(body: ExecutionContext => A): A = {
    val pool = Executors.newFixedThreadPool(threads)
    try body(ExecutionContext.fromExecutor(pool))
    finally pool.shutdownNow(): Unit
  }

  /** A transaction that runs `first`, waits for `go`, runs `andThen`, and commits. */
  private def held[A](first: DBSession => Unit, go: CountDownLatch, ready: CountDownLatch)(andThen: DBSession => A)(
      implicit
      ec: ExecutionContext
  ): Future[A] =
    Future(DB.localTx { implicit s =>
      first(s)
      ready.countDown()
      go.await(30, TimeUnit.SECONDS)
      andThen(s)
    })

  private def image(id: Long) = Image(id, s"File:Image$id.jpg", Some(s"url$id"), None, 640, 480, Some("07-101-0001"))

  /** An open round of `files` files, each with an unrated vote of the juror, the juror active in it: the round, the
    * juror and the files' page ids ([[Unique.pageIds]], ascending).
    */
  private def fixture(files: Int = 1): (Long, Long, Seq[Long]) = {
    implicit val contest: ContestJury = newContest()
    val Seq(juror) = createUsers("jury", 1)
    val round = TestData.insertRound(Round(None, 1, None, contest.getId, active = true)).getId
    val pages = Unique.pageIds(files)
    TestData.insertImages(pages.map(image))
    pages.foreach(p => TestData.insertVote(p, rate = 0, juryId = juror.getId, roundId = round))
    sql"INSERT INTO round_user (round_id, user_id, role, active) VALUES ($round, ${juror.getId}, 'jury', TRUE)"
      .update.apply()(AutoSession)
    (round, juror.getId, pages)
  }

  /** A job's "stop" as R4's and R5's take it: the round locked for update, its pausing job active (the round's
    * dedupe key, so [[Round.pausedCond]] holds), the round frozen.
    */
  private def freeze(round: Long)(implicit s: DBSession): Unit = {
    RoundWrites.lock(Seq(round))
    sql"""INSERT INTO job (kind, subject_type, subject_id, dedupe_key, status, params, state)
          VALUES (${RoundRebalanceHandler.Kind}, 'round', $round, ${RoundDistributionHandler.dedupeKey(round)}, 'running',
            '{}', '{}')""".update()
    Round.freeze(Seq(round))
  }

  /** The vote gate's setting of production's conf/application.conf. */
  private lazy val ProductionConfig: Config =
    ConfigFactory.parseFile(new File("conf/application.conf")).withOnlyPath("wlxjury.votes").resolve()

  /** Production's gate wait (conf/application.conf's `wlxjury.votes.gateWaitSeconds`), in milliseconds. */
  private val ProductionWaitMs = 3000L

  /** `body` with the JVM's gate at production's wait (`VoteGateWaitSpec` reads it from conf/application.conf), then
    * the tests' again: the spec runs alone in its JVM (the serial group).
    */
  private def atProductionWait[A](body: => A): A = {
    val configured = Round.VoteGateWait.seconds
    Round.VoteGateWait.install(Round.VoteGateWait.from(ProductionConfig))
    try body
    finally Round.VoteGateWait.install(configured)
  }

  private def rateOf(round: Long, juror: Long, page: Long): Option[Int] =
    VoteJdbc.findBy(page, juror, round).map(_.rate)

  /** Server deadlocks so far (the status counter, global): the 40-vote example's delta must be 0. */
  private def deadlocks(): Long =
    sql"SHOW GLOBAL STATUS LIKE 'Innodb_deadlocks'".map(_.long(2)).single().getOrElse(0L)

  /** A criterion of its own (a unique name: the catalogue's names are unique), the round's, for its votes' criteria
    * rates.
    */
  private def criterionOf(round: Long): Long = {
    val name = Unique.name("Pause spec quality")
    val criterion = CriterionJdbc.add(name, None).map(_.id).getOrElse(sys.error(s"criterion $name not added"))
    sql"INSERT INTO round_criterion (round_id, position, criterion_id) VALUES ($round, 1, $criterion)".update.apply()(
      AutoSession)
    criterion
  }

  "a juror's vote and a job's freeze" should {

    "refuse a vote started while the freeze is held: it waits for the commit, then finds the round paused" in
      withPool() { implicit ec =>
        val (round, juror, pages) = fixture()
        val ready = new CountDownLatch(1)
        val go = new CountDownLatch(1)
        val stop = held(freeze(round)(_), go, ready)(_ => ())
        ready.await(30, TimeUnit.SECONDS) must beTrue
        val voting = Future(VoteJdbc.rateIfOpen(pages.head, juror, round, 1, PageRates))
        (lockWait(voting) === "LOCK WAIT") and {
          go.countDown()
          Await.result(stop, 30.seconds)
          (Await.result(voting, 30.seconds) === Left(Round.VoteGate.Paused)) and (rateOf(round, juror,
            pages.head) === Some(0))
        }
      }

    "hold the freeze back while a vote is in progress: the vote commits first, then the round is frozen" in
      withPool() { implicit ec =>
        val (round, juror, pages) = fixture()
        val ready = new CountDownLatch(1)
        val go = new CountDownLatch(1)
        // a vote's transaction past its gate, before its write
        val voting = held(s => Round.voteGate(round, PageRates)(s) must_=== Round.VoteGate.Open, go, ready) {
          implicit s =>
            TestData.rateVote(pages.head, juror, round, 1)
        }
        ready.await(30, TimeUnit.SECONDS) must beTrue
        val freezing = Future(DB.localTx { implicit s => freeze(round); Round.isPaused(round) })
        (lockWait(freezing) === "LOCK WAIT") and {
          go.countDown()
          (Await.result(voting, 30.seconds) === 1) and (Await.result(freezing, 30.seconds) must beTrue) and
            (rateOf(round, juror, pages.head) === Some(1)) and
            (VoteJdbc.rateIfOpen(pages.head, juror, round, 0, PageRates) === Left(Round.VoteGate.Paused)) and
            (rateOf(round, juror, pages.head) === Some(1))
        }
      }

    "refuse a criterion's rate the same way while the freeze is held" in withPool() { implicit ec =>
      val (round, juror, pages) = fixture()
      val criterion = criterionOf(round)
      val vote = VoteJdbc.findBy(pages.head, juror, round).get.getId
      val ready = new CountDownLatch(1)
      val go = new CountDownLatch(1)
      val stop = held(freeze(round)(_), go, ready)(_ => ())
      ready.await(30, TimeUnit.SECONDS) must beTrue
      val voting = Future(CriteriaRate.rateCriterionIfOpen(round, vote, criterion, 4, PageRates))
      (lockWait(voting) === "LOCK WAIT") and {
        go.countDown()
        Await.result(stop, 30.seconds)
        (Await.result(voting, 30.seconds) === Left(Round.VoteGate.Paused)) and
          (sql"SELECT COUNT(*) FROM criteria_rate WHERE vote_id = $vote".map(_.int(1)).single() === Some(0))
      }
    }

    "rate only a vote of the round it gates: another round's vote is not found" in {
      val (round, juror, pages) = fixture()
      val other = TestData.insertRound(Round(None, 2, None, newContest().getId, active = true)).getId
      val criterion = criterionOf(round)
      val vote = VoteJdbc.findBy(pages.head, juror, round).get.getId
      CriteriaRate.rateCriterionIfOpen(other, vote, criterion, 4, PageRates) === Right(None)
    }

    "finish many votes beside a job's steps on the round without a deadlock, each written or refused whole" in
      withPool(12) { implicit ec =>
        val files = 40
        val (round, juror, pages) = fixture(files)
        // a job: freeze, a step that locks the round then every vote row (as a trim window), then release
        val job = Future {
          DB.localTx { implicit s => freeze(round) }
          DB.localTx { implicit s =>
            RoundWrites.lock(Seq(round))
            sql"SELECT id FROM vote WHERE round_id = $round ORDER BY id FOR UPDATE".map(_.long(1)).list()
          }
          DB.localTx { implicit s =>
            RoundWrites.lock(Seq(round))
            sql"UPDATE job SET status = 'done' WHERE subject_id = $round".update()
            Round.release(Seq(round), close = false)
          }
        }
        val deadlocksBefore = deadlocks()
        val votes = pages.map(p => p -> Future(VoteJdbc.rateIfOpen(p, juror, round, 1, PageRates)))
        val results = votes.map { case (p, f) => p -> Await.result(f, 60.seconds) }
        Await.result(job, 60.seconds)
        val stored = pages.map(p => p -> rateOf(round, juror, p)).toMap
        // each vote either written (rate 1) or refused (rate 0): none lost, none half done
        (deadlocks() - deadlocksBefore === 0L) and (results.collect {
          case (p, Right(n)) if n != 1 => p
        } must beEmpty) and
          (results.forall { case (p, r) => stored(p) == Some(if (r.isRight) 1 else 0) } must beTrue) and
          (results.collect { case (_, Left(g)) => g: Round.VoteGate }.toSet.subsetOf(
            Set[Round.VoteGate](Round.VoteGate.Paused, Round.VoteGate.Closed)) must beTrue)
      }

    "keep the gate and the write in one transaction: a vote waiting on its row still holds the freeze back" in
      withPool(3) { implicit ec =>
        val (round, juror, pages) = fixture()
        val vote = VoteJdbc.findBy(pages.head, juror, round).get.getId
        val ready = new CountDownLatch(1)
        val go = new CountDownLatch(1)
        // T0 holds the vote row
        val t0 = held({ implicit s => sql"SELECT id FROM vote WHERE id = $vote FOR UPDATE".map(_.long(1)).single(); () },
          go, ready)(_ => ())
        ready.await(30, TimeUnit.SECONDS) must beTrue
        // the vote passes its gate (the round shared) and waits on the row
        val voting = Future(VoteJdbc.rateIfOpen(pages.head, juror, round, 1, PageRates))
        val voteWaits = LockWaits.lockWaits(1, voting)
        // the freeze waits for the vote's shared lock on the round: two transactions waiting
        val freezing = Future(DB.localTx { implicit s => freeze(round); Round.isPaused(round) })
        val freezeWaits = LockWaits.lockWaits(2, freezing)
        go.countDown()
        Await.result(t0, 30.seconds)
        (voteWaits === "LOCK WAIT") and (freezeWaits === "LOCK WAIT") and
          (Await.result(voting, 30.seconds) === Right(1)) and (Await.result(freezing, 30.seconds) must beTrue) and
          (rateOf(round, juror, pages.head) === Some(1))
      }

    "keep the gate and the criterion's rate in one transaction the same way" in withPool(3) { implicit ec =>
      val (round, juror, pages) = fixture()
      val criterion = criterionOf(round)
      val vote = VoteJdbc.findBy(pages.head, juror, round).get.getId
      val ready = new CountDownLatch(1)
      val go = new CountDownLatch(1)
      val t0 = held({ implicit s => sql"SELECT id FROM vote WHERE id = $vote FOR UPDATE".map(_.long(1)).single(); () },
        go, ready)(_ => ())
      ready.await(30, TimeUnit.SECONDS) must beTrue
      val voting = Future(CriteriaRate.rateCriterionIfOpen(round, vote, criterion, 4, PageRates))
      val voteWaits = LockWaits.lockWaits(1, voting)
      val freezing = Future(DB.localTx { implicit s => freeze(round); Round.isPaused(round) })
      val freezeWaits = LockWaits.lockWaits(2, freezing)
      go.countDown()
      Await.result(t0, 30.seconds)
      (voteWaits === "LOCK WAIT") and (freezeWaits === "LOCK WAIT") and
        (Await.result(voting, 30.seconds) === Right(Some(1))) and (Await.result(freezing, 30.seconds) must beTrue) and
        (sql"SELECT rate FROM criteria_rate WHERE vote_id = $vote".map(_.int(1)).single() === Some(4))
    }
  }

  "a juror's vote and a long holder of the round" should {

    // production's wait (conf/application.conf), which the tests' config shortens to 1 s for the other examples that
    // wait it out (testing practices §7.2a): waited out here once
    "answer busy within production's 3 s gate, writing nothing, never an error" in withPool() { implicit ec =>
      val (round, juror, pages) = fixture()
      val ready = new CountDownLatch(1)
      val go = new CountDownLatch(1)
      // a structural writer holding the round for update longer than the gate waits (an import's step, say)
      val holder = held(s => RoundWrites.lock(Seq(round))(s), go, ready)(_ => ())
      ready.await(30, TimeUnit.SECONDS) must beTrue
      val (answer, tookMs) = atProductionWait {
        val t0 = System.nanoTime()
        val answer = VoteJdbc.rateIfOpen(pages.head, juror, round, 1, PageRates)
        (answer, (System.nanoTime() - t0) / 1000000L)
      }
      go.countDown()
      Await.result(holder, 30.seconds)
      (answer === Left(Round.VoteGate.Busy)) and (tookMs must beLessThan(ProductionWaitMs + 2000L)) and
        (tookMs must beGreaterThanOrEqualTo(ProductionWaitMs - 500L)) and
        (rateOf(round, juror, pages.head) === Some(0)) and
        // once the holder is gone, the vote goes in
        (VoteJdbc.rateIfOpen(pages.head, juror, round, 1, PageRates) === Right(1))
    }
  }
}
