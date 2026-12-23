package controllers
package round.edit

import db.scalikejdbc._
import org.intracer.wmua.AverageRule
import play.api.libs.json.JsObject
import scalikejdbc.{DB, SQL}
import services.TestRoundServices
import testkit.{AppDbSpec, RoundPhaseFixtures, SerialGroup}

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext, Future}

/** The round form's save while another transaction holds the round's lock (2026-12-18; review of part 3,
  * task 8): a worst mark committed meanwhile kept, the rating changed with it; the Rating section's score
  * rule and worst mark not written back. Each example holds the lock on a thread of its own and waits, as
  * root, until the save waits for it ([[LockWaits]]). The form's other examples are
  * [[RoundFormRefusalSpec]]'s.
  */
class RoundFormRefusalLockSpec extends AppDbSpec with RoundPhaseFixtures with RoundFormRequests with SerialGroup {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root and runs its work on threads of its own"

  "the round form's save under the round's lock" should {

    "keep a worst mark committed while a rename waits for the round's lock, the rating changed with it (2026-12-18)" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val round = inReview(contest)
        val pool = Executors.newFixedThreadPool(2)
        implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(pool)
        try {
          val ready = new CountDownLatch(1)
          val go = new CountDownLatch(1)
          val holder = Future(DB.localTx { implicit s =>
            Round.lock(Seq(round.getId))
            ready.countDown()
            go.await(30, TimeUnit.SECONDS)
            Round.updateRates(round.getId, Round.ratesById(5))
            SQL("UPDATE round SET worst_mark = 1 WHERE id = ?").bind(round.getId).update(): Unit
          })
          ready.await(30, TimeUnit.SECONDS) must beTrue
          val renamed = save(app, c.admin.email, edit(round, "name" -> "Renamed"): _*)
          (LockWaits.rowLockWaits("round", round.getId, Seq("X"), renamed) === "LOCK WAIT") and {
            go.countDown()
            Await.result(holder, Duration(30, "s"))
            val code = status(renamed) // the save done before the row is read
            val after = Round.findById(round.getId).get
            (code === SEE_OTHER) and (after.name must beSome("Renamed")) and (after.rates.id === 5) and
              (after.worstMark must beTrue)
          }
        } finally pool.shutdownNow(): Unit
      }
    }

    "keep the score rule and worst mark the Rating section saved while the round form's save of the round waited for its lock" in {
      // two pages write the round's score rule and worst mark once it is given out: the round form, which no longer
      // shows them, must not write back the values it read before its lock (review of part 3, task 8)
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val round =
          inReview(contest, Round(None, 0, Some("Rated"), contest.getId, active = true, rates = Round.ratesById(5)))
        val juror = c.jurors.head
        TestRoundServices.roundService().distributeReviewed(round.getId, admin.id, jurors = Some(Seq(juror.getId)))
        val stored = Round.findById(round.getId).get
        val other = AverageRule.all.find(_ != stored.averageRule).get
        val pool = Executors.newFixedThreadPool(1)
        implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(pool)
        try {
          val ready = new CountDownLatch(1)
          val go = new CountDownLatch(1)
          // the Rating section's save, under the round's lock, not committed yet
          val section = Future(DB.localTx { implicit s =>
            Round.lock(Seq(round.getId))
            Round.updateRound(round.getId, stored.copy(averageRule = other, worstMark = true))
            ready.countDown()
            go.await(30, TimeUnit.SECONDS)
          })
          ready.await(30, TimeUnit.SECONDS) must beTrue
          // the round form's save: its round read now (the old rule), then it waits for the round's lock
          val form = save(app, c.admin.email, edit(stored, "name" -> "Renamed"): _*)
          val waited = LockWaits.lockWait(form)
          go.countDown()
          Await.result(section, Duration(30, "s"))
          val code = status(form)
          val after = Round.findById(round.getId).get
          val formChanges =
            ContestChangeJdbc.findByRound(contest.getId, round.getId, 50, ContestChangeJdbc.RoundSettingKinds)
              .filter(e => (e.detail \ "path").asOpt[String].contains(RoundChanges.Path.Edit))
              .flatMap(e => (e.detail \ "changed").asOpt[JsObject].toSeq.flatMap(_.keys))
          (waited === "LOCK WAIT") and (code === SEE_OTHER) and (after.name must beSome("Renamed")) and
            (after.averageRule === other) and (after.worstMark must beTrue) and (formChanges === Seq("name"))
        } finally pool.shutdownNow(): Unit
      }
    }
  }
}
