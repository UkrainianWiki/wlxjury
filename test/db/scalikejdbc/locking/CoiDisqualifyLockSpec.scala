package db.scalikejdbc
package locking

import db.scalikejdbc.RoundImageJdbc.{AddedHow, Origin}
import play.api.Configuration
import scalikejdbc._
import services.distribution.RoundDistributionHandler
import services.distribution.{RoundConflictsHandler, RoundConflictsService}
import services.imports.DeletedFiles
import services.jobs.{Job, JobScheduler, JobStatus, StepContext, StepResult}
import services.jobs.{JobJdbc, NewJob}
import services.{TestConflicts, TestRoundServices}
import testkit.TestData
import testkit.Unique
import testkit.{DbSpec, SerialGroup}
import ua.org.wikimedia.wlx.jury.{ContestJury, Image, Vote}

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/** Disqualifying conflicts of interest (P1b, [[RoundConflicts]]) against the writers it meets
  * on a stopped round: a juror's vote already in flight (row-level, never the round) and a
  * distribution chunk (the round first). On an open round (part 3 of
  * docs/plans/2026-12-06-disqualify-open-round.md): a juror's vote holding the round in share mode
  * (its gate, [[Round.voteGate]]) when the job's "pause" runs, and one that comes while "pause" holds
  * it. Each pair ends with both committed and the round's rows consistent, one having waited for
  * the other (INNODB_TRX's LOCK WAIT, no sleeps).
  */
class CoiDisqualifyLockSpec extends DbSpec with SerialGroup {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root and runs its work on threads of its own"

  /** The rating a vote's page showed, which every vote names: its round's, a yes/no round here (`Round`'s default). */
  private val PageRates = Round.binaryRound.id

  private def withPool[A](body: ExecutionContext => A): A = {
    val pool = Executors.newFixedThreadPool(2)
    try body(ExecutionContext.fromExecutor(pool))
    finally pool.shutdownNow(): Unit
  }

  /** Files 1, 2 and 4 by the board member, 3 by nobody; a stopped round with a juror's
    * votes on 1-3: the round, the juror, the admin, and the page id of file `n` ([[Unique.pageIds]], ascending).
    */
  private def setUp(): (Long, User, User, Int => Long) = {
    implicit val contest: ContestJury = newContest()
    val pageIds = Unique.pageIds(4)
    val f = (n: Int) => pageIds(n - 1)
    val board = Unique.wikiName("Board member")
    TestData.insertImages((1 to 4).map(i =>
      Image(f(i), s"File:Image$i.jpg", None, None, 640, 480, Some(s"07-101-000$i"),
        author = Option.when(i != 3)(board))))
    val juror = TestData.createAccount(User("Juror", Unique.email("juror"), None, Set("jury"), Some("h"), contest.id))
    val admin = TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), Some("h"), contest.id))
    TestData.createAccount(
      User("Board", "", None, Set(User.BOARD_ROLE), Some("h"), contest.id, wikiAccount = Some(board)))
    val round = TestData.insertRound(Round(None, 1, Some("R"), contest.getId, active = false)).getId
    (1 to 3).foreach(n => TestData.insertVote(f(n), rate = 0, juryId = juror.getId, roundId = round))
    (round, juror, admin, f)
  }

  private def key(round: Long) = RoundDistributionHandler.dedupeKey(round)

  private def asideRate(round: Long, pageId: Long): Option[Int] =
    sql"SELECT rate FROM vote_aside WHERE round_id = $round AND page_id = $pageId".map(_.int(1)).single()

  /** The conflicts job with its "pause" held open, in its transaction after its writes (the round locked and frozen),
    * while `hold` is set: until the spec lets it go.
    */
  private final class HeldPause()
      extends RoundConflictsHandler(Configuration.empty) {
    @volatile var hold: Option[(CountDownLatch, CountDownLatch)] = None
    override def step(job: Job, ctx: StepContext): StepResult = {
      val result = super.step(job, ctx)
      if (RoundConflictsHandler.stateOf(
          job).phase == RoundConflictsHandler.Phase.Pause)
        hold.foreach { case (held, go) => held.countDown(); go.await(30, TimeUnit.SECONDS) }
      result
    }
  }

  /** The job of disqualifying `round`'s conflicts, queued (committed) and not run, with its handler and scheduler. */
  private def queued(round: Long, admin: User): (Job, HeldPause, JobScheduler) = {
    val distribution = TestRoundServices.handler()
    val handler = new HeldPause()
    val scheduler = TestRoundServices.inlineScheduler(distribution, handler)
    val job = WriteTx.write(implicit s =>
      new RoundConflictsService(scheduler).queueIn(admin,
        Round.findById(round).get, RoundConflictsHandler.Action.Disqualify,
        RoundConflictsService.Selection.All, None,
        RoundConflictsHandler.Source.Tab))
    (job.toOption.get, handler, scheduler)
  }

  private def roundFlags(round: Long): (Boolean, Int) =
    Round.findById(round).map(r => (r.active, r.freezeCount)).get

  "the job on an open round [part 3]" should {

    "wait at its pause for a juror's vote holding the round in share mode (its gate); the vote commits, its row moved aside with the file" in
      withPool { implicit ec =>
        val (round, juror, admin, f) = setUp()
        require(Round.setActiveGuarded(round, active = true))
        val (job, _, scheduler) = queued(round, admin)
        val held = new CountDownLatch(1)
        val go = new CountDownLatch(1)
        // the gallery's vote (VoteJdbc.rateIfOpen) in its transaction: the gate's shared lock on the round, then the rate
        val vote = Future(DB.localTx { implicit s =>
          val gate = Round.voteGate(round, PageRates)
          val rated = TestData.rateVote(f(1), juror.getId, round, 1)
          held.countDown()
          go.await(30, TimeUnit.SECONDS)
          gate -> rated
        })
        held.await(30, TimeUnit.SECONDS) must beTrue
        val run = Future(scheduler.started(job.id))
        // "pause" locks the round for update first: it waits for the vote's shared lock
        (LockWaits.rowLockWaits("round", round, Seq("X"), run) === "LOCK WAIT") and {
          go.countDown()
          Await.result(run, 30.seconds)
          (Await.result(vote, 30.seconds) === (Round.VoteGate.Open -> 1)) and
            (JobJdbc.findById(job.id).map(_.status) must beSome(JobStatus.Done)) and
            // the vote that committed first moved aside with its file in the window after the pause
            (asideRate(round, f(1)) === Some(1)) and (VoteJdbc.findBy(f(1), juror.getId, round) must beNone) and
            (roundFlags(round) === ((true, 0))) and (RoundImageInvariants.violations(round) must beEmpty)
        }
      }

    "make a vote that comes while its pause holds the round wait for the freeze, then answer round_paused, writing nothing" in
      withPool { implicit ec =>
        val (round, juror, admin, f) = setUp()
        require(Round.setActiveGuarded(round, active = true))
        val (job, handler, scheduler) = queued(round, admin)
        val held = new CountDownLatch(1)
        val go = new CountDownLatch(1)
        handler.hold = Some(held -> go)
        val run = Future(scheduler.started(job.id))
        held.await(30, TimeUnit.SECONDS) must beTrue
        // "pause" has frozen the round in its open transaction: the vote's gate waits for its commit
        val vote = Future(VoteJdbc.rateIfOpen(f(1), juror.getId, round, 1, PageRates))
        (LockWaits.rowLockWaits("round", round, Seq("S"), vote) === "LOCK WAIT") and {
          go.countDown()
          // Paused once the freeze has committed, or Busy if that commit came after the gate's own wait
          // (Round.VoteGateWait): both answered round_paused to the juror, nothing written. The lock order is the
          // LOCK WAIT above, not this answer's timing (CodeRabbit, PR #352)
          (Await.result(vote, 30.seconds) must beOneOf(Left(Round.VoteGate.Paused), Left(Round.VoteGate.Busy))) and {
            handler.hold = None
            Await.result(run, 30.seconds)
            (JobJdbc.findById(job.id).map(_.status) must beSome(JobStatus.Done)) and
              // nothing written: the row moved aside as it was, unrated
              (asideRate(round, f(1)) === Some(0)) and (roundFlags(round) === ((true, 0))) and
              (RoundImageInvariants.violations(round) must beEmpty)
          }
        }
      }
  }

  "a requalify" should {

    "wait for a restore from Commons holding the file (round → images → vote), and both commit" in withPool {
      implicit ec =>
        val (round, juror, admin, f) = setUp()
        TestConflicts.disqualify(round, admin)
        // file 1 deleted on Commons, then found again by an import
        DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(f(1))))
        val held = new CountDownLatch(1)
        val go = new CountDownLatch(1)
        // DeletedFiles.restore in an import step: the file's row for update, its votes locked
        val restore = Future(DB.localTx { implicit s =>
          val restored = DeletedFiles.restore(Seq(f(1)))
          held.countDown()
          go.await(30, TimeUnit.SECONDS)
          restored
        })
        held.await(30, TimeUnit.SECONDS) must beTrue
        val back =
          Future(TestConflicts.requalify(round, Seq(f(1)), admin, RoundConflicts.RequalifyReason.ConflictEnded))
        (LockWaits.rowLockWaits("images", f(1), Seq("X"), back) === "LOCK WAIT") and {
          go.countDown()
          (Await.result(restore, 30.seconds) must beEmpty) and
            (Await.result(back, 30.seconds) === Right(Seq(f(1)))) and
            (ImageJdbc.isDeleted(f(1)) must beFalse) and
            (VoteJdbc.findBy(f(1), juror.getId, round).map(_.rate) === Some(0)) and
            (RoundImageJdbc.find(round, f(1)).map(_.status) === Some("in")) and
            (RoundImageInvariants.violations(round) must beEmpty)
        }
    }
  }

  "a disqualify" should {

    "wait for a juror's vote in flight on the file, move the voted row aside, and a requalify bring the rate back" in
      withPool { implicit ec =>
        val (round, juror, admin, f) = setUp()
        val held = new CountDownLatch(1)
        val go = new CountDownLatch(1)
        // the round is closed (a disqualify moves rows only then): the gallery's vote (VoteJdbc.rateIfOpen) is refused
        // by its gate, so in production no vote is in flight here; the data-level race below, with the ungated
        // writer in its transaction (the vote row by its primary key, then the rate), stays as robustness
        val gated = VoteJdbc.rateIfOpen(f(1), juror.getId, round, 5, PageRates)
        // the vote's rate is in an index of vote: the voter holds its entries there too
        val voter = new LockWaits.Connection
        val vote = Future(DB.localTx { implicit s =>
          voter.record()
          val rated = TestData.rateVote(f(1), juror.getId, round, 5)
          held.countDown()
          go.await(30, TimeUnit.SECONDS)
          rated
        })
        held.await(30, TimeUnit.SECONDS) must beTrue
        val dq = Future(TestConflicts.disqualify(round, admin))
        (gated === Left(Round.VoteGate.Closed)) and (LockWaits.waitsFor(voter, "vote", "X", dq) === "LOCK WAIT") and {
          go.countDown()
          (Await.result(vote, 30.seconds) === 1) and
            (Await.result(dq, 30.seconds) must beLike {
              case Right(files) => files === Seq(f(1), f(2))
            }) and
            (asideRate(round, f(1)) === Some(5)) and (RoundImageInvariants.violations(round) must beEmpty) and
            // the event (V88), in the disqualify's transaction after the rows: was `in`
            (RoundImageEventJdbc.ofFile(round, f(1)).map(e => (e.action, e.priorStatus, e.newStatus, e.by)) ===
              Seq(("disqualify", "in", Some("dq"), admin.id))) and
            (TestConflicts.requalify(round, Seq(f(1)), admin) ===
              Right(Seq(f(1)))) and
            (VoteJdbc.findBy(f(1), juror.getId, round).map(_.rate) === Some(5)) and
            (RoundImageEventJdbc.ofFile(round, f(1)).map(e => (e.action, e.code, e.newStatus)) ===
              Seq(("disqualify", "coi", Some("dq")), ("requalify", "mistaken_match", Some("in")))) and
            (RoundImageInvariants.violations(round) must beEmpty)
        }
      }

    "leave a juror's vote that comes after it nothing to change" in {
      val (round, juror, admin, f) = setUp()
      TestConflicts.disqualify(round, admin)
      // the gallery's vote, refused in the closed round by its gate; the ungated writer finds nothing to change
      (VoteJdbc.rateIfOpen(f(1), juror.getId, round, 5, PageRates) === Left(Round.VoteGate.Closed)) and
        (TestData.rateVote(f(1), juror.getId, round, 5) === 0) and (asideRate(round, f(1)) === Some(0)) and
        (RoundImageInvariants.violations(round) must beEmpty)
    }

    "wait for a distribution chunk holding the round, then see its file: disqualified with the others" in
      withPool { implicit ec =>
        val (round, juror, admin, f) = setUp()
        val held = new CountDownLatch(1)
        val go = new CountDownLatch(1)
        // a chunk's vote insert: the round for update first (RoundWrites), then the votes, then round_image
        val chunk = Future(DB.localTx { implicit s =>
          TestData.insertVotes(Seq(Vote(f(4), juror.getId, round, 0)), Origin(AddedHow.NewFiles, Some(1L)))
          held.countDown()
          go.await(30, TimeUnit.SECONDS)
        })
        held.await(30, TimeUnit.SECONDS) must beTrue
        val dq = Future(TestConflicts.disqualify(round, admin))
        (LockWaits.rowLockWaits("round", round, Seq("X"), dq) === "LOCK WAIT") and {
          go.countDown()
          Await.result(chunk, 30.seconds)
          (Await.result(dq, 30.seconds) must beLike {
            case Right(files) => files === Seq(f(1), f(2), f(4))
          }) and
            (RoundImageJdbc.byRound(round).map(r => r.pageId -> r.status) ===
              Seq(f(1) -> "dq", f(2) -> "dq", f(3) -> "in", f(4) -> "dq")) and
            // the chunk's file too, recorded as `in` before
            (RoundImageEventJdbc.byRound(round).map(e => e.pageId -> e.priorStatus).sorted ===
              Seq(f(1) -> "in", f(2) -> "in", f(4) -> "in")) and
            (RoundImageInvariants.violations(round) must beEmpty)
        }
      }

    "wait for a distribution chunk whose job is active, then refuse, writing nothing" in withPool { implicit ec =>
      val (round, juror, admin, f) = setUp()
      JobJdbc.insert(
        NewJob(RoundDistributionHandler.Kind, Some(Round.findById(round).get.contestId),
          Some(RoundDistributionHandler.SubjectType),
          Some(round), Some(key(round))),
        owner = None)
      val held = new CountDownLatch(1)
      val go = new CountDownLatch(1)
      val chunk = Future(DB.localTx { implicit s =>
        TestData.insertVotes(Seq(Vote(f(4), juror.getId, round, 0)), Origin(AddedHow.NewFiles, Some(1L)))
        held.countDown()
        go.await(30, TimeUnit.SECONDS)
      })
      held.await(30, TimeUnit.SECONDS) must beTrue
      val dq = Future(TestConflicts.disqualify(round, admin))
      (LockWaits.rowLockWaits("round", round, Seq("X"), dq) === "LOCK WAIT") and {
        go.countDown()
        Await.result(chunk, 30.seconds)
        (Await.result(dq, 30.seconds) === Left("coi.action.busy")) and
          (RoundImageJdbc.disqualified(round) must beEmpty) and (RoundImageEventJdbc.byRound(round) must beEmpty) and
          (VoteJdbc.byRound(round).map(_.pageId).toSet === Set(f(1), f(2), f(3), f(4))) and
          (RoundImageInvariants.violations(round) must beEmpty)
      }
    }
  }
}
