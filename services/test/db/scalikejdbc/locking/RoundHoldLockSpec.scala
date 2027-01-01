package db.scalikejdbc
package locking

import play.api.libs.json.Json
import scalikejdbc._
import services.distribution.{RoundDistributionHandler, RoundRebalanceHandler}
import services.jobs.{JobJdbc, NewJob}
import testkit.TestData
import testkit.{DbSpec, SerialGroup}
import ua.org.wikimedia.wlx.jury.ContestJury

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/** A start or stop of a round while a job of its own freezes it (finding F11 of the round-editing workflow review,
  * the maintainer's decision of 2026-12-01): the start or stop waits for the round's lock (`INNODB_TRX` `LOCK WAIT`)
  * and, once the job's first step has committed, finds the round held and saves the change for the job's end
  * (`active_before_freeze`), at READ COMMITTED (the pools' level). Its wait is [[LockWaits]]' (db practices §7.6).
  */
class RoundHoldLockSpec extends DbSpec with SerialGroup {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root, runs its work on threads of its own and empties the tables inside an example or a fixture"

  private def withPool[A](body: ExecutionContext => A): A = {
    val pool = Executors.newFixedThreadPool(2)
    try body(ExecutionContext.fromExecutor(pool))
    finally pool.shutdownNow(): Unit
  }

  /** The round's active flag, freeze count and saved flag. */
  private def state(r: Long): (Boolean, Int, Option[Boolean]) =
    sql"SELECT active, freeze_count, active_before_freeze FROM round WHERE id = $r"
      .map(rs => (rs.boolean(1), rs.int(2), rs.booleanOpt(3))).single().get

  "a start or stop of a round a job of its own is freezing [F11]" should {

    "wait for the job's freeze, then be saved for the job's end" in withPool { implicit ec =>
      Seq(true, false).map { open =>
        SharedTestDb.truncateAll()
        implicit val contest: ContestJury = newContest()
        val r = TestData.insertRound(Round(None, 1, Some("R"), contest.getId, active = open,
          status = Some(if (open) Round.Status.Active else Round.Status.Paused)))
          .getId
        val ready = new CountDownLatch(1)
        val go = new CountDownLatch(1)
        // a juror add's first step: its job queued, the round locked and frozen, not yet committed
        val freezing = Future(DB.localTx { implicit s =>
          JobJdbc.insert(
            NewJob(RoundRebalanceHandler.Kind, contestId = contest.id,
              subjectType = Some(RoundDistributionHandler.SubjectType), subjectId = Some(r),
              dedupeKey = Some(RoundDistributionHandler.dedupeKey(r)), params = Json.obj("add" -> 1L)),
            owner = None)
          Round.lock(Seq(r))
          Round.freeze(Seq(r))
          ready.countDown()
          go.await(30, TimeUnit.SECONDS)
        })
        ready.await(30, TimeUnit.SECONDS) must beTrue
        // the Rounds page's Stop of an open round, or Start of a stopped one
        val changing = Future(Round.setActiveOutcome(r, active = !open, None))
        // the freeze committed whatever the wait found, so that a failure is reported at once, not after its 30 s
        val waited = try LockWaits.lockWait(changing)
        finally go.countDown()
        Await.result(freezing, 30.seconds)
        (waited aka s"open=$open" must_== "LOCK WAIT") and
          (Await.result(changing, 30.seconds) aka s"open=$open" must_== Round.StartStop.SavedForJob) and
          (state(r) === ((false, 1, Some(!open)))) and (Round.isHeldByJob(r) must beTrue)
      }.reduce(_ and _)
    }
  }
}
