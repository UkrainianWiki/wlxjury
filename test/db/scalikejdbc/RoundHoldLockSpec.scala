package db.scalikejdbc

import org.intracer.wmua.ContestJury
import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAll, BeforeEach}
import play.api.libs.json.Json
import scalikejdbc._
import services.distribution.{RoundDistributionHandler, RoundRebalanceHandler}
import services.jobs.{JobJdbc, NewJob}

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/** A start or stop of a round while a job of its own freezes it (finding F11 of the round-editing workflow review,
  * the maintainer's decision of 2026-12-01): the start or stop waits for the round's lock (`INNODB_TRX` `LOCK WAIT`)
  * and, once the job's first step has committed, finds the round held and saves the change for the job's end
  * (`active_before_freeze`), at READ COMMITTED (the pools' level).
  */
class RoundHoldLockSpec extends Specification with TestDb with BeforeAll with BeforeEach {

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

  private def withPool[A](body: ExecutionContext => A): A = {
    val pool = Executors.newFixedThreadPool(2)
    try body(ExecutionContext.fromExecutor(pool))
    finally pool.shutdownNow(): Unit
  }

  /** The round's active flag, freeze count and saved flag. */
  private def state(r: Long): (Boolean, Int, Option[Boolean]) =
    DB.readOnly { implicit s =>
      sql"SELECT active, freeze_count, active_before_freeze FROM round WHERE id = $r"
        .map(rs => (rs.boolean(1), rs.int(2), rs.booleanOpt(3))).single().get
    }

  "a start or stop of a round a job of its own is freezing [F11]" should {

    "wait for the job's freeze, then be saved for the job's end" in withPool { implicit ec =>
      Seq(true, false).map { open =>
        SharedTestDb.truncateAll()
        implicit val contest: ContestJury = createContests(10).head
        val r = roundDao.create(Round(None, 1, Some("R"), contest.getId, active = open,
          status = Some(if (open) Round.Status.Active else Round.Status.Paused))).getId
        val ready = new CountDownLatch(1)
        val go = new CountDownLatch(1)
        // a juror add's first step: its job queued, the round locked and frozen, not yet committed
        val freezing = Future(DB.localTx { implicit s =>
          JobJdbc.insert(NewJob(RoundRebalanceHandler.Kind, contestId = contest.id,
            subjectType = Some(RoundDistributionHandler.SubjectType), subjectId = Some(r),
            dedupeKey = Some(RoundDistributionHandler.dedupeKey(r)), params = Json.obj("add" -> 1L)), owner = None)
          Round.lock(Seq(r))
          Round.freeze(Seq(r))
          ready.countDown()
          go.await(30, TimeUnit.SECONDS)
        })
        ready.await(30, TimeUnit.SECONDS) must beTrue
        // the Rounds page's Stop of an open round, or Start of a stopped one
        val changing = Future(Round.setActiveOutcome(r, active = !open, None))
        (lockWait(changing) aka s"open=$open" must_== "LOCK WAIT") and {
          go.countDown()
          Await.result(freezing, 30.seconds)
          (Await.result(changing, 30.seconds) aka s"open=$open" must_== Round.StartStop.SavedForJob) and
            (state(r) === ((false, 1, Some(!open)))) and (Round.isHeldByJob(r) must beTrue)
        }
      }.reduce(_ and _)
    }
  }
}
