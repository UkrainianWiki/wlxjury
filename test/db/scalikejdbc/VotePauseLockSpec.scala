package db.scalikejdbc

import org.intracer.wmua.{ContestJury, CriteriaRate, Image}
import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAll, BeforeEach}
import scalikejdbc._
import services.distribution.{RoundDistributionHandler, RoundRebalanceHandler}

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
class VotePauseLockSpec extends Specification with TestDb with BeforeAll with BeforeEach {

  sequential

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()

  /** Waits, 20 s at most, until a transaction waits for a lock (as WritePathLockSpec's). */
  private def lockWait(waiter: Future[_]): String = {
    val url = SharedTestDb.jdbcUrl.takeWhile(_ != '?')
    val root = java.sql.DriverManager.getConnection(url, "root", SharedTestDb.password)
    try {
      def transactions = {
        val rs = root.createStatement().executeQuery(
          "SELECT trx_mysql_thread_id, trx_state, trx_query FROM information_schema.INNODB_TRX")
        Iterator.continually(rs).takeWhile(_.next()).map(r => s"${r.getLong(1)} ${r.getString(2)} ${r.getString(3)}").toList
      }
      val deadline = 20.seconds.fromNow
      var outcome = Option.empty[String]
      while (outcome.isEmpty) {
        val now = transactions
        if (now.exists(_.contains(" LOCK WAIT "))) outcome = Some("LOCK WAIT")
        else if (waiter.isCompleted) outcome = Some(s"done without waiting: ${waiter.value}")
        else if (deadline.isOverdue()) outcome = Some(s"no lock wait in 20 s: $now")
        else Thread.sleep(200)
      }
      outcome.get
    } finally root.close()
  }

  private def withPool[A](threads: Int = 2)(body: ExecutionContext => A): A = {
    val pool = Executors.newFixedThreadPool(threads)
    try body(ExecutionContext.fromExecutor(pool))
    finally pool.shutdownNow(): Unit
  }

  /** A transaction that runs `first`, waits for `go`, runs `andThen`, and commits. */
  private def held[A](first: DBSession => Unit, go: CountDownLatch, ready: CountDownLatch)(andThen: DBSession => A)(implicit
      ec: ExecutionContext
  ): Future[A] =
    Future(DB.localTx { implicit s =>
      first(s)
      ready.countDown()
      go.await(30, TimeUnit.SECONDS)
      andThen(s)
    })

  private def image(id: Long) = Image(id, s"File:Image$id.jpg", Some(s"url$id"), None, 640, 480, Some("07-101-0001"))

  /** An open round of `files` files, each with an unrated vote of the juror, the juror active in it. */
  private def fixture(files: Int = 1): (Long, Long) = {
    implicit val contest: ContestJury = createContests(10).head
    val Seq(juror) = createUsers("jury", 1)
    val round = roundDao.create(Round(None, 1, None, contest.getId, active = true)).getId
    imageDao.batchInsert((1L to files.toLong).map(image))
    (1L to files.toLong).foreach(p => selectionDao.create(p, rate = 0, juryId = juror.getId, roundId = round))
    sql"INSERT INTO round_user (round_id, user_id, role, active) VALUES ($round, ${juror.getId}, 'jury', TRUE)"
      .update.apply()(AutoSession)
    (round, juror.getId)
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

  private def rateOf(round: Long, juror: Long, page: Long = 1L): Option[Int] =
    VoteJdbc.findBy(page, juror, round).map(_.rate)

  "a juror's vote and a job's freeze" should {

    "refuse a vote started while the freeze is held: it waits for the commit, then finds the round paused" in
      withPool() { implicit ec =>
        val (round, juror) = fixture()
        val ready = new CountDownLatch(1)
        val go = new CountDownLatch(1)
        val stop = held(freeze(round)(_), go, ready)(_ => ())
        ready.await(30, TimeUnit.SECONDS) must beTrue
        val voting = Future(VoteJdbc.rateIfOpen(1L, juror, round, 1))
        (lockWait(voting) === "LOCK WAIT") and {
          go.countDown()
          Await.result(stop, 30.seconds)
          (Await.result(voting, 30.seconds) === Left(Round.VoteGate.Paused)) and (rateOf(round, juror) === Some(0))
        }
      }

    "hold the freeze back while a vote is in progress: the vote commits first, then the round is frozen" in
      withPool() { implicit ec =>
        val (round, juror) = fixture()
        val ready = new CountDownLatch(1)
        val go = new CountDownLatch(1)
        // a vote's transaction past its gate, before its write
        val voting = held(s => Round.voteGate(round)(s) must_=== Round.VoteGate.Open, go, ready) { implicit s =>
          VoteJdbc.rate(1L, juror, round, 1)
        }
        ready.await(30, TimeUnit.SECONDS) must beTrue
        val freezing = Future(DB.localTx { implicit s => freeze(round); Round.isPaused(round) })
        (lockWait(freezing) === "LOCK WAIT") and {
          go.countDown()
          (Await.result(voting, 30.seconds) === 1) and (Await.result(freezing, 30.seconds) must beTrue) and
            (rateOf(round, juror) === Some(1)) and
            (VoteJdbc.rateIfOpen(1L, juror, round, 0) === Left(Round.VoteGate.Paused)) and (rateOf(round, juror) === Some(1))
        }
      }

    "refuse a criterion's rate the same way while the freeze is held" in withPool() { implicit ec =>
      val (round, juror) = fixture()
      val criterion = CriterionJdbc.add("Pause spec quality", None).map(_.id).getOrElse(CriterionJdbc.all().head.id)
      sql"INSERT INTO round_criterion (round_id, position, criterion_id) VALUES ($round, 1, $criterion)".update.apply()(AutoSession)
      val vote = VoteJdbc.findBy(1L, juror, round).get.getId
      val ready = new CountDownLatch(1)
      val go = new CountDownLatch(1)
      val stop = held(freeze(round)(_), go, ready)(_ => ())
      ready.await(30, TimeUnit.SECONDS) must beTrue
      val voting = Future(CriteriaRate.rateCriterionIfOpen(round, vote, criterion, 4))
      (lockWait(voting) === "LOCK WAIT") and {
        go.countDown()
        Await.result(stop, 30.seconds)
        (Await.result(voting, 30.seconds) === Left(Round.VoteGate.Paused)) and
          (DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM criteria_rate WHERE vote_id = $vote".map(_.int(1)).single()) === Some(0))
      }
    }

    "rate only a vote of the round it gates: another round's vote is not found" in {
      val (round, juror) = fixture()
      val other = roundDao.create(Round(None, 2, None, createContests(11).head.getId, active = true)).getId
      val criterion = CriterionJdbc.add("Pause spec quality", None).map(_.id).getOrElse(CriterionJdbc.all().head.id)
      sql"INSERT INTO round_criterion (round_id, position, criterion_id) VALUES ($round, 1, $criterion)".update.apply()(AutoSession)
      val vote = VoteJdbc.findBy(1L, juror, round).get.getId
      CriteriaRate.rateCriterionIfOpen(other, vote, criterion, 4) === Right(None)
    }

    "finish many votes beside a job's steps on the round without a deadlock, each written or refused whole" in
      withPool(12) { implicit ec =>
        val files = 40
        val (round, juror) = fixture(files)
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
        val votes = (1L to files.toLong).map(p => p -> Future(VoteJdbc.rateIfOpen(p, juror, round, 1)))
        val results = votes.map { case (p, f) => p -> Await.result(f, 60.seconds) }
        Await.result(job, 60.seconds)
        val stored = (1L to files.toLong).map(p => p -> rateOf(round, juror, p)).toMap
        // each vote either written (rate 1) or refused (rate 0): none lost, none half done
        (results.collect { case (p, Right(n)) if n != 1 => p } must beEmpty) and
          (results.forall { case (p, r) => stored(p) == Some(if (r.isRight) 1 else 0) } must beTrue) and
          (results.collect { case (_, Left(g)) => g: Round.VoteGate }.toSet.subsetOf(Set[Round.VoteGate](Round.VoteGate.Paused, Round.VoteGate.Closed)) must beTrue)
      }
  }
}
