package services
package distribution
package jurors

import db.scalikejdbc._
import org.specs2.specification.AfterEach
import scalikejdbc._
import services.jobs._
import testkit.TestData
import testkit.{AnotherRequest, DbSpec, SerialGroup}

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.collection.mutable
import scala.concurrent.duration._
import scala.util.Random

/** The reassign's examples with another transaction at once ([[RoundReassignJobSpec]] has the others): a juror
  * stopped, a membership ended or a juror removed, and a Stop of the round, each committed as another request on a
  * thread of its own before a step takes the round's lock; and votes cast on threads of their own while a started
  * scheduler's worker moves the files.
  */
class RoundReassignJobLockSpec extends DbSpec with RoundReassignJobFixture with AfterEach with SerialGroup {
  override protected def serialReason: String =
    "runs another request on a thread of its own, runs its work on threads of its own and starts a job scheduler, which polls every job"

  private val schedulers = mutable.Buffer.empty[JobScheduler]
  override protected def after: Any = { schedulers.foreach(_.stop()); schedulers.clear() }

  /** [[Hooks]] with a gate awaited before each step (10 s at most, without a lock: the voters' first votes), and code
    * run before a step of a phase, committed as another request on a thread of its own before the step takes the
    * round's lock.
    */
  private class LockHooks(chunkRows: Int) extends Hooks(chunkRows) {
    @volatile var beforeStep: Option[(String, () => Unit)] = None
    @volatile var gate = new CountDownLatch(0)
    override protected def beforeEachStep(phase: String): Unit = {
      gate.await(10, TimeUnit.SECONDS)
      beforeStep.filter(_._1 == phase).foreach { case (_, f) => beforeStep = None; AnotherRequest(f()) }
    }
  }

  // ── failure, Retry, Cancel ───────────────────────────────────────────────

  "the reassign's failure, Retry and Cancel" should {

    "fail its first step, nothing changed, when every file goes to every juror and no other juror is active any more" in {
      // queued while the other juror could take the files; then, before its first step runs, that juror
      // is stopped (paused), loses their jury membership, or is removed from the round
      val changes: Seq[(String, (Long, User) => Unit)] = Seq(
        "stopped" -> ((r, a) =>
          sql"UPDATE round_user SET active = FALSE WHERE round_id = $r AND user_id = ${a.getId}".update()),
        "no membership" -> ((_, a) => sql"UPDATE user_contest SET role = 'no' WHERE user_id = ${a.getId}".update()),
        "removed" -> ((r, a) => sql"DELETE FROM round_user WHERE round_id = $r AND user_id = ${a.getId}".update()))
      changes.map { case (what, change) =>
        val (round, js, admin, _) = setUp(4, 0, jurors = 2)
        val r = round.getId
        val Seq(x, a) = js
        val xBefore = rows(r, x.getId)
        val h = new LockHooks(chunkRows = 10)
        h.beforeStep = Some(RoundRebalanceHandler.Phase.Stop -> (() => change(r, a)))
        val (service, _) = `inline`(h)
        val job = queued(service.reassign(round, x.getId, admin, service.preview(round, 0L).signature, Nil))
        val failed = JobJdbc.findById(job.id).get
        (failed.status aka what must_=== JobStatus.Failed) and
          (failed.failure.map(_.key) must beSome(RoundRebalanceHandler.AloneKey)) and
          // the juror's id, not their name, stored (and logged)
          (failed.failure.map(_.args) must beSome(Seq(x.getId.toString, round.number.toString, "0"))) and
          // the juror not stopped, their rows kept, the round released
          (roundUser(r, x.getId) must beSome(true)) and (rows(r, x.getId) === xBefore) and (flags(r) === (true -> 0))
      }.reduce(_ and _)
    }
  }

  // ── votes during the move ────────────────────────────────────────────────

  "votes cast while the reassign moves" should {

    "all be kept with their juror: the stopped juror's vote on a moved file refused, none lost or duplicated" in {
      val (round, js, admin, file) = setUp(60, 2, jurors = 4)
      val r = round.getId
      val x = js.head
      val h = new LockHooks(chunkRows = 3)
      h.sleepMs = 20
      h.gate = new CountDownLatch(js.size) // each voter's first vote
      val sched = new JobScheduler(Seq(h),
        JobScheduler.Settings(workers = 1, pollInterval = 20.millis,
          heartbeatInterval = 200.millis, lease = 60.seconds))
      schedulers += sched
      sched.start()
      val service = new RoundRebalanceService(sched)
      val job = queued(service.reassign(round, x.getId, admin, service.preview(round, 0L).signature, js.tail.map(_.getId)))
      val cast = mutable.Map.empty[(Long, Long), Int]
      // the jurors vote from before the job's first step (each has voted once: the gate) until it is done
      val finished = new AtomicBoolean(false)
      val voters = js.map { juror =>
        new Thread(() => {
          val rnd = new Random(juror.getId)
          var first = true
          while (first || !finished.get) {
            val page = file(1 + rnd.nextInt(60))
            val rate = rnd.nextInt(3) - 1
            if (TestData.rateVote(page, juror.getId, r, rate) == 1) cast.synchronized(cast((page, juror.getId)) = rate)
            if (first) { first = false; h.gate.countDown() }
          }
        })
      }
      voters.foreach(_.start())
      val done = try sched.await(job.id, 60.seconds)
      finally finished.set(true)
      voters.foreach(_.join())
      val stored =
        sql"SELECT page_id, jury_id, rate FROM vote WHERE round_id = $r".map(rs => (rs.long(1), rs.long(2)) -> rs.int(3))
          .list().toMap
      (done.status === JobStatus.Done) and (cast must not(beEmpty)) and pairsUnique(r) and
        (perPage(r).values.forall(_ == 2) must beTrue) and
        // every vote that returned success with a rate is kept with its juror (x's rated ones too)
        (cast.toSeq.filter(_._2 != 0).forall { case (k, rate) => stored.get(k).contains(rate) } must beTrue) and
        (stored.toSeq.forall { case ((_, j), rate) => j != x.getId || rate != 0 } must beTrue) and
        (roundFiles(r).size === 60) and (flags(r) === (true -> 0)) and (RoundImageInvariants.violations(r) must beEmpty)
    }
  }

  "a Stop while the reassign is queued or cancelled [F11]" should {

    "apply a Stop at once while it is queued, not yet holding the round: it is then refused as not running, and its Retry runs once started" in {
      val (round, js, admin, _) = setUp(20, 1, jurors = 3)
      val r = round.getId
      val Seq(x, a, b) = js
      val h = new LockHooks(chunkRows = 10)
      val outcomes = mutable.Buffer.empty[(Round.StartStop, (Boolean, Int))]
      // queued, before its first step locks and freezes the round: the Rounds page's Stop, committed on its own
      h.beforeStep = Some(RoundRebalanceHandler.Phase.Stop -> (() =>
        outcomes += (Round.setActiveOutcome(r, active = false, admin.id) -> flags(r))))
      implicit val (service, runner) = `inline`(h)
      val job = queued(service.reassign(round, x.getId, admin, signature(round), Seq(a.getId, b.getId)))
      val failed = JobJdbc.findById(job.id).get
      val failedState = (roundUser(r, x.getId), flags(r))
      require(Round.setActiveGuarded(r, active = true))
      runner.retry(job.id)
      val Seq((stopped, stoppedFlags)) = outcomes.toSeq
      (stopped === Round.StartStop.Done) and (stoppedFlags === (false -> 0)) and
        (failed.status === JobStatus.Failed) and
        (failed.failure.map(_.key) must beSome(RoundRebalanceHandler.ReassignNotRunningKey)) and
        // nothing changed by the refused job
        (failedState === ((Some(true), (false, 0)))) and
        (JobJdbc.findById(job.id).map(_.status) must beSome(JobStatus.Done)) and
        (roundUser(r, x.getId) must beSome(false)) and
        (flags(r) === (true -> 0))
    }
  }
}
