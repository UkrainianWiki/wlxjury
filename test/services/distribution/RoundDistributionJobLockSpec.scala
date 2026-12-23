package services.distribution

import db.scalikejdbc._
import org.specs2.specification.AfterEach
import scalikejdbc._
import services.RoundService
import services.imports.DeletedFiles
import services.jobs.{Job, JobScheduler, JobStatus}
import testkit.TestData.addContestFiles
import testkit.{AnotherRequest, CleanTablesEachExample, DbSpec, SerialGroup, TestData}

import java.util.UUID
import scala.collection.mutable
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future, Promise}

/** The distribution's examples with other work at once ([[RoundDistributionJobSpec]] has the others): another
  * request's writes on a thread of their own while a chunk's transaction is open (a file deleted on Commons, restored,
  * or gone from the round), and several rounds distributed at once by a started scheduler's workers, which poll every
  * job.
  */
class RoundDistributionJobLockSpec extends DbSpec with RoundDistributionJobFixture with AfterEach with SerialGroup
    with CleanTablesEachExample {
  override protected def serialReason: String =
    "runs another request and futures on threads of their own while a chunk's transaction is open, and starts a job scheduler, which polls every job"

  override protected def cleanTablesReason: String =
    "the scheduler polls the whole job table: it would claim the round distributions that other specs leave queued, and a running one whose heartbeat went stale"

  private val schedulers = mutable.Buffer.empty[JobScheduler]
  override protected def after: Any = { schedulers.foreach(_.stop()); schedulers.clear() }

  /** The hook of chunk `n`, run as another request: on a thread of its own, with its own connection, waited for. */
  private def inAnotherRequest(at: (Int, () => Unit)): Option[(Int, () => Unit)] =
    Some(at._1 -> (() => AnotherRequest(at._2())))

  private def backgroundService(h: RoundDistributionHandler, workers: Int): (RoundService, JobScheduler) = {
    val s = new JobScheduler(Seq(h),
      JobScheduler.Settings(workers = workers,
        kindLimits = Map(RoundDistributionHandler.Kind -> workers),
        pollInterval = 50.millis, heartbeatInterval = 200.millis, lease = 60.seconds))
    schedulers += s
    s.start()
    (new RoundService(Round, s, h, PoolTxRunner), s)
  }

  /** Waits, with a background scheduler, for the round's jobs: its fill and the distribute it queues. */
  private def settled(scheduler: JobScheduler, roundId: Long): Job = {
    var job = scheduler.await(jobOf(roundId).id, 30.seconds)
    while (jobOf(roundId).id != job.id) job = scheduler.await(jobOf(roundId).id, 30.seconds)
    job
  }

  "a round distribution job" should {

    "move aside the votes of a file deleted on Commons while it ran, and still pass its count check" in {
      val (contest, imgs, jurors) = setUp(20, 3)
      val h = new TestHandler(chunkRows = 3) // image 1 is in chunk 1
      val deletion = Promise[Seq[Long]]()
      // In its own transaction, as CommonsFileCheck does, while chunk 2 or 3 runs: either way
      // the result is the same
      h.atChunk = inAnotherRequest(2 -> (() =>
        deletion.completeWith(Future(DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(imgs.head.pageId))))(
          ExecutionContext.global))))
      val created = inlineService(h).createNewRound(newRound(contest, "R1"), jurors.map(_.getId))
      Await.result(deletion.future, 60.seconds)

      jobOf(created.getId).status === JobStatus.Done
      created.active must beTrue
      pageIds(created.getId) === imgs.map(_.pageId).toSet - imgs.head.pageId
      // deleted while the fill ran: marked deleted with no votes (P3-1), never given to a juror
      sql"SELECT COUNT(*) FROM vote_aside WHERE page_id = ${imgs.head.pageId}".map(_.int(1)).single() ===
        Some(0)
      RoundImageJdbc.find(created.getId, imgs.head.pageId).map(_.status) === Some("deleted")
      VoteJdbc.byRound(created.getId).map(_.pageId).toSet === imgs.map(_.pageId).toSet - imgs.head.pageId
      RoundImageCounts.get(Seq(created.getId))(ImageJdbc.imageCountByRounds)(created.getId) === 19
    }

    "move aside at its end the votes of a file it added as the file was marked deleted" in {
      val (contest, imgs, jurors) = setUp(20, 3)
      val h = new TestHandler(chunkRows = 3) // image 1 is in chunk 1
      // After chunk 1 read its candidates, before it inserts them: the file has no votes yet
      h.atChunk = inAnotherRequest(1 -> (() =>
        Await.result(
          Future(DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(imgs.head.pageId))))(
            ExecutionContext.global),
          60.seconds)))
      val created = inlineService(h).createNewRound(newRound(contest, "R1"), jurors.map(_.getId))

      jobOf(created.getId).status === JobStatus.Done
      pageIds(created.getId) === imgs.map(_.pageId).toSet - imgs.head.pageId
      // added with no votes as it was marked deleted: marked deleted at the fill's end, never given out
      sql"SELECT COUNT(*) FROM vote_aside WHERE page_id = ${imgs.head.pageId}".map(_.int(1)).single() ===
        Some(0)
      RoundImageJdbc.find(created.getId, imgs.head.pageId).map(_.status) === Some("deleted")
      RoundImageCounts.get(Seq(created.getId))(ImageJdbc.imageCountByRounds)(created.getId) === 19
    }

    "give a file restored on Commons while it ran its votes back, not new jurors" in {
      val (contest, imgs, jurors) = setUp(20, 3)
      val roundId =
        inlineService(new TestHandler(chunkRows = 4)).createNewRound(newRound(contest, "R1"), jurors.map(_.getId)).getId
      val last = imgs.last.pageId
      val voted = VoteJdbc.byRound(roundId).find(_.pageId == last).get
      TestData.rateVote(last, voted.juryId, roundId, 1)
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(last)))
      val extra = images(26, from = 21)
      addContestFiles(contest.getId, extra)

      val h = new TestHandler(chunkRows = 3) // image 20 is in chunk 7
      val restore = Promise[Seq[Long]]()
      // In its own transaction, as an import does, while the chunks run
      h.atChunk = inAnotherRequest(1 -> (() =>
        restore.completeWith(Future(DB.localTx(implicit s => DeletedFiles.restore(Seq(last))))(
          ExecutionContext.global))))
      inlineService(h).distributeNewImages(roundId) === 6
      Await.result(restore.future, 60.seconds)

      jobOf(roundId).status === JobStatus.Done
      pageIds(roundId) === (imgs ++ extra).map(_.pageId).toSet
      VoteJdbc.byRound(roundId).filter(_.pageId == last).map(s => (s.juryId, s.rate)) === Seq((voted.juryId, 1))
      sql"SELECT COUNT(*) FROM vote_aside WHERE round_id = $roundId OR page_id = $last".map(_.int(1)).single() === Some(
        0)
      RoundImageCounts.get(Seq(roundId))(ImageJdbc.imageCountByRounds)(roundId) === 26
    }

    "not take the images it added that went missing before it failed as never added, on a retry" in {
      val (contest, imgs, jurors) = setUp(20, 3)
      val h = new TestHandler(chunkRows = 3)
      // Committed with chunk 2: an image chunk 1 added goes missing
      // (its votes and its round_image row, V84, as VoteJdbc.removeImage takes them)
      h.atChunk = inAnotherRequest(2 -> (() => {
        sql"DELETE FROM vote WHERE page_id = ${imgs.head.pageId}".update()
        sql"DELETE FROM round_image WHERE page_id = ${imgs.head.pageId}".update()
      }))
      h.failBeforeChunk = Some(3)
      val service = inlineService(h)
      val roundId = service.submit(newRound(contest, "R1"), jurors.map(_.getId), None, review = false).round.getId
      jobOf(roundId).status === JobStatus.Failed
      pageIds(roundId) === imgs.slice(1, 6).map(_.pageId).toSet

      service.distributeNewImages(roundId) must throwA[RoundService.RoundDistributionFailed]
      // the check's own words: the round's number, its files and the files expected (no longer the fill's "N of M" with
      // the round's id)
      jobOf(roundId).failure must beSome(_root_.services.jobs.JobError(_root_.services.jobs.JobError.CountTotalKey,
        Seq(Round.findById(roundId).get.number.toString, "19", "20")))
      service.distributeNewImages(roundId) // the retry after a failed count check rescans
      jobOf(roundId).status === JobStatus.Done
      pageIds(roundId) === imgs.map(_.pageId).toSet
    }

    "pass its count check on a retry after files were deleted while it ran and while it was failed" in {
      val (contest, imgs, jurors) = setUp(20, 3)
      val h = new TestHandler(chunkRows = 3) // image 1 is in chunk 1
      val deletion = Promise[Seq[Long]]()
      // Waits for chunk 2 to commit, then runs before chunk 3, which fails
      h.atChunk = inAnotherRequest(2 -> (() =>
        deletion.completeWith(Future(DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(imgs.head.pageId))))(
          ExecutionContext.global))))
      h.failBeforeChunk = Some(3)
      val service = inlineService(h)
      val submitted = service.submit(newRound(contest, "R1"), jurors.map(_.getId),
        Some(UUID.randomUUID().toString), review = false)
      Await.result(deletion.future, 60.seconds)
      val roundId = submitted.round.getId

      jobOf(roundId).status === JobStatus.Failed
      pageIds(roundId) === imgs.map(_.pageId).take(6).toSet - imgs.head.pageId // moved aside at once: a round being created is open
      val deletedWhileFailed = pageIds(roundId).min
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(deletedWhileFailed))) must contain(roundId)

      service.distributeNewImages(roundId) // resumes the failed job
      jobOf(roundId).status === JobStatus.Done
      pageIds(roundId) === imgs.map(_.pageId).toSet - imgs.head.pageId - deletedWhileFailed
      roundDao.findById(roundId).get.active must beTrue
    }
  }

  "in the background, a round distribution" should {

    "complete several rounds distributed at once, each exactly" in {
      val (contest, imgs, jurors) = setUp(40, 4)
      val (service, scheduler) = backgroundService(new TestHandler(chunkRows = 10), workers = 2)
      val submitted = Seq(
        newRound(contest, "All", distribution = 2),
        newRound(contest, "Region 12", distribution = 1).copy(regions = Some("12")),
        newRound(contest, "Every juror", distribution = 0),
        newRound(contest, "Videos", distribution = 1).copy(mediaType = Some("video"))
      ).map(r => service.submit(r, jurors.map(_.getId), None, review = false))
      submitted.map(s => settled(scheduler, s.round.getId).status).toSet === Set(JobStatus.Done)
      val ids = submitted.map(_.round.getId)
      VoteJdbc.byRound(ids(0)).size === 80
      pageIds(ids(1)) === imgs.filter(_.monumentId.exists(_.startsWith("12"))).map(_.pageId).toSet
      VoteJdbc.byRound(ids(2)).size === 160
      pageIds(ids(3)) === imgs.filter(_.isVideo).map(_.pageId).toSet
      // balanced: per-juror counts differ by at most one
      val perJuror = VoteJdbc.byRound(ids(0)).groupBy(_.juryId).values.map(_.size)
      (perJuror.max - perJuror.min) must beLessThanOrEqualTo(1)
    }
  }
}
