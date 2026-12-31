package services
package distribution
package source

import db.scalikejdbc._
import scalikejdbc._
import services.counts.RoundCountsRecompute
import services.jobs._
import testkit.{AnotherRequest, DbSpec, SerialGroup, TestData}

import java.util.concurrent.{CountDownLatch, Executors}
import scala.collection.mutable
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/** The apply's examples with another transaction at once ([[RoundMembershipHandlerSpec]] has the others): a vote in
  * progress at the pause, waited for as root; a vote racing a window's read and its lock and a request during a remove
  * window, each made as another request on a thread of its own; and the statements of a remove window, counted with
  * ScalikeJDBC's JVM-wide listener.
  */
class RoundMembershipHandlerLockSpec extends DbSpec with RoundMembershipHandlerFixture with SerialGroup {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root, runs another request on a thread of its own, runs its work on threads of its own, empties the tables inside an example and sets ScalikeJDBC's JVM-wide statement listener"

  "applying a previewed change" should {

    "hold its pause back while a vote is in progress, which commits first; refuse a vote once the round is paused " +
      "(the airtight pause, the maintainer's decision of 2026-12-01)" in {
        implicit val files: ExamplePages = new ExamplePages
        val fx = new Setup()
        val (contest, jurors, admin) = contestOf()
        val r = openRound(fx, contest, jurors)
        val pv = previewOf(fx, r, minSize, by = admin)
        val pool = Executors.newFixedThreadPool(2)
        implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(pool)
        try {
          // after the pause's commit, the round frozen: a vote on file 8 (it stays) is refused, paused
          @volatile var afterPause: Option[Either[Round.VoteGate, Int]] = None
          fx.membership.afterPhases(RoundMembershipHandler.Phase.Pause) = () =>
            afterPause = Some(VoteJdbc.rateIfOpen(files(8), jurors(1).getId, r, 1, PageRates))
          // a vote on file 7 (it stays), past its gate (the round share-locked) when the apply is confirmed
          val ready = new CountDownLatch(1)
          val go = new CountDownLatch(1)
          val voting = Future(DB.localTx { tx =>
            Round.voteGate(r, PageRates)(tx) must_=== Round.VoteGate.Open
            ready.countDown()
            go.await(30, SECONDS)
            TestData.rateVote(files(7), jurors.head.getId, r, 1)(tx)
          })
          ready.await(30, SECONDS) must beTrue
          val applying = Future(started(fx.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "Why")))
          (LockWaits.lockWait(applying) === "LOCK WAIT") and {
            go.countDown()
            val voted = Await.result(voting, 30.seconds)
            val job = Await.result(applying, 60.seconds)
            (voted === 1) and (job.status === JobStatus.Done) and
              (afterPause must beSome(Left(Round.VoteGate.Paused))) and
              (votes(r).collect { case (_, 7L, j, rate) if j == jurors.head.getId => rate } === Seq(1)) and
              (votes(r).collect { case (_, 8L, j, rate) if j == jurors(1).getId => rate } === Seq(0)) and
              (roundState(r) === OpenState)
          }
        } finally pool.shutdownNow(): Unit
      }

    "never lose a vote that lands between a window's read and its lock: kept whatever the voted choice, listed (Q1)" in {
      implicit val files: ExamplePages = new ExamplePages
      Seq("keep", "disqualify").map { voted =>
        SharedTestDb.truncateAll()
        val fx = new Setup()
        val (contest, jurors, admin) = contestOf()
        val r = openRound(fx, contest, jurors)
        // a voted removal (file 2), so that the voted choice applies
        TestData.rateVote(files(2), jurors.head.getId, r, 1)
        val pv = previewOf(fx, r, minSize, by = admin)
        fx.membership.atLock =
          Some(ids => AnotherRequest(if (ids.contains(files(3))) { fx.membership.atLock = None; cast(r, 3, jurors(2)) }))
        val job = started(fx.edits.applySourceEdit(admin, r, pv.id, Some(voted), "Why"))
        val st = RoundMembershipHandler.stateOf(job)
        val kept = voted == "keep"
        (job.status aka voted must_== JobStatus.Done) and (st.counts.votedAfterCheck === 1L) and
          (st.votedAfter.ids.map(files.index) === Seq(3L)) and
          // file 2, voted at the check, as chosen; file 3 stays either way, its vote in the round
          (st.counts.keptVoted === (if (kept) 1L else 0L)) and (st.counts.voted === (if (kept) 0L else 1L)) and
          (rows(r).find(_._1 == 3L).map(_._2) must beSome(RoundImageJdbc.Status.In)) and
          (votes(r).exists(v => v._2 == 3L && v._3 == jurors(2).getId && v._4 == 1) must beTrue) and
          (sourceDq(r) === (if (kept) Seq(1L, 4L) else Seq(1L, 2L, 4L))) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }.reduce(_ and _)
    }
  }

  "an interrupted job" should {

    "release the round on a failure in its second remove window; Retry, the round paused again while it removes, " +
      "finishes it with every count right" in {
        implicit val files: ExamplePages = new ExamplePages
        val fx = new Setup(chunkRows = 3)
        val (contest, jurors, admin) = contestOf()
        val r = openRound(fx, contest, jurors)
        TestData.rateVote(files(2), jurors.head.getId, r, 1)
        val pv = previewOf(fx, r, minSize, by = admin)
        val inBefore = ins(r).size
        fx.membership.failAtRemove = Some(2)
        val failed = started(fx.edits.applySourceEdit(admin, r, pv.id, Some("disqualify"), "Why"))
        val atFailure = (failed.status === JobStatus.Failed) and (roundState(r) === OpenState) and
          (RoundMembershipHandler.stateOf(failed).committed must beTrue) and
          // Cancel refused once the change is saved; the job as it was
          (fx.scheduler.cancelOrRefuse(failed.id).left.map(_.messageKey) must beLeft(
            RoundMembershipHandler.CommittedKey)) and
          (JobJdbc.findById(failed.id).map(_.status) must beSome(JobStatus.Failed)) and
          (RoundMembershipHandler.cancellable(JobJdbc.findById(failed.id).get) must beFalse)
        // the Retry's first "remove" window, read on other connections: the round paused again for its jurors
        val juror = User.findInContest(jurors(1).getId, contest.getId).get
        val seenInRetry = mutable.Buffer.empty[(Boolean, Boolean)]
        fx.membership.duringRemove = Some(() =>
          AnotherRequest(
            if (seenInRetry.isEmpty) seenInRetry += ((Round.isPaused(r), new GalleryService().pausedFor(juror, round(r))))))
        val retried = fx.scheduler.retry(failed.id).toOption.get
        val st = RoundMembershipHandler.stateOf(retried)
        new RoundCountsRecompute(
          RoundCountsRecompute.Settings(background = false, window = 2))
          .untilClean()
        atFailure and (retried.status === JobStatus.Done) and (seenInRetry.toSeq === Seq((true, true))) and
          (sourceDq(r) === Seq(1L, 2L, 3L, 4L)) and
          (st.counts.left === 4L) and (ins(r).size === inBefore - 4) and (roundState(r) === OpenState) and
          (RoundImageInvariants.violations(r) must beEmpty) and (RoundCounts.drift(r) must beEmpty)
      }
  }

  "a change of the round's upload dates (design D, step 5, part 3)" should {

    "read in its remove windows no statement for the files outside the dates, which only the preview's counts need" in {
      implicit val files: ExamplePages = new ExamplePages
      // one window of the round's rows: "commit" removes it in its own step
      val (s, r, admin, _) = dated(chunkRows = 100)
      val pv = previewOf(s, r, _.copy(uploadWindow = Some(may)), by = admin)
      val seen = mutable.Buffer.empty[String]
      val previous = GlobalSettings.queryCompletionListener
      s.membership.afterPhases(RoundMembershipHandler.Phase.Members) = () =>
        GlobalSettings.queryCompletionListener = (sql, params, ms) => {
          synchronized(seen += sql.replaceAll("\\s+", " ").take(60)); previous(sql, params, ms)
        }
      s.membership.afterPhases(RoundMembershipHandler.Phase.Commit) =
        () => GlobalSettings.queryCompletionListener = previous
      val job = try started(s.edits.applySourceEdit(admin, r, pv.id, Some("keep"), "May only"))
      finally GlobalSettings.queryCompletionListener = previous
      println(
        s"RoundMembershipHandlerSpec statements of the commit step and its remove window (12 files, 5 outside the " +
          s"dates): ${seen.size}: ${seen.mkString(" | ")}")
      // the window's candidates read twice (the rules, and the files not checked), first uploads three times (the rules'
      // date rule, the files not checked, their candidates'): with the files outside the dates computed, 3 and 4 (52
      // statements of the step then 54)
      (job.status === JobStatus.Done) and (sourceDq(r) === Seq(2L, 5L, 7L, 9L)) and
        (seen.count(_.startsWith("SELECT i.page_id as pi_on_i")) === 2) and
        (seen.count(_.startsWith("SELECT page_id, first_upload_ms FROM images")) === 3)
    }
  }
}
