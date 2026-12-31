package services.imports

import db.scalikejdbc.{FirstUploadJdbc, User}
import scalikejdbc._
import services.TestRoundServices
import services.jobs.{JobJdbc, JobStatus}
import testkit.CleanTablesEachExample
import testkit.TestData
import testkit.Unique
import testkit.{DbSpec, SerialGroup}
import ua.org.wikimedia.wlx.jury.Image

import java.time.Instant

class FirstUploadBackfillSpec extends DbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "runs the first-upload backfill, a root-wide job over every file, under its one global dedupe key"

  override protected def cleanTablesReason: String =
    "the backfill (one root-wide job) asks Commons for every file of the database: its steps, batches and coverage count them all"

  private val first = Instant.parse("2020-05-01T12:00:00Z")
  private def answered(id: Long) =
    FakeFile(Image(id, s"File:$id.jpg", None, None, 640, 480),
      firstUpload = Some(CommonsSource.FirstUpload(Some(first), Some("Uploader"))))

  /** A root account of its own, who starts the job. */
  private def root: User = TestData.createRoot()

  "first upload backfill" should {
    "fail a step Commons didn't answer, resume it on Retry, and leave a file with no history unchecked" in {
      // files 1 to 5, their page ids ascending
      val ids @ Seq(p1, p2, p3, p4, p5) = Unique.pageIds(5)
      TestData.insertImages(ids.map(id => Image(id, s"File:$id.jpg", None, None, 640, 480, author = Some("Credit"))))
      DB.localTx(implicit s => FirstUploadJdbc.recordIfUnchecked(p4, Some(first), Some("Previous")))
      // 5: marked deleted on Commons, never asked
      sql"UPDATE images SET deleted_at = CURRENT_TIMESTAMP(3) WHERE page_id = $p5".update()
      // 3: Commons answers no history for it (deleted there meanwhile, or a page it can't give)
      val commons =
        new FakeCommonsSource(Seq(answered(p1), answered(p2), FakeFile(Image(p3, s"File:$p3.jpg", None, None, 640, 480))))
      commons.failFirstUploadBatches = Set(2) // the step of file 2
      val scheduler = TestRoundServices.inlineScheduler(new FirstUploadBackfillHandler(commons, 1))
      val by = root
      val queued = DB.localTx(implicit s => scheduler.enqueue(FirstUploadBackfillHandler.newJob(by))).toOption.get
      scheduler.started(queued.id)
      val failed = JobJdbc.findById(queued.id).get
      val partial = FirstUploadJdbc.find(Seq(p1, p2, p3))
      val retried = scheduler.retry(queued.id).toOption.get
      val stored = FirstUploadJdbc.find(Seq(p1, p2, p3, p5))
      val state = FirstUploadBackfillHandler.stateOf(retried)
      scheduler.stop()
      (failed.status === JobStatus.Failed) and
        (failed.failure.map(_.key) must beSome(FirstUploadBackfillHandler.FailedKey)) and
        (failed.failure.flatMap(_.reference) must beSome("fakeref")) and
        (partial.keySet === Set(p1)) and (retried.status === JobStatus.Done) and
        (stored.keySet === Set(p1, p2)) and (stored(p2).at must beSome(first)) and
        (state.firstUploadsUnanswered === 1L) and (state.firstUploadsRecorded === 2L) and
        (state.coverage must beSome(FirstUploadCoverage(known = 3L, unknown = 0L, unchecked = 1L))) and
        (FirstUploadJdbc.find(Seq(p4)).get(p4).flatMap(_.uploader) must beSome("Previous")) and
        (imageDao.findByPageIds(Seq(p1)).apply(p1).author must beSome("Credit")) and
        (commons.firstUploadBatches.get === 4)
    }

    "record a history without a time as checked, unknown" in {
      val image = Image(Unique.pageIds(1).head, "File:1.jpg", None, None, 640, 480)
      TestData.insertImages(Seq(image))
      val commons = new FakeCommonsSource(Seq(FakeFile(image,
        firstUpload = Some(CommonsSource.FirstUpload(None, None)))))
      val scheduler = TestRoundServices.inlineScheduler(new FirstUploadBackfillHandler(commons))
      val by = root
      val queued = DB.localTx(implicit s => scheduler.enqueue(FirstUploadBackfillHandler.newJob(by))).toOption.get
      scheduler.started(queued.id)
      val done = JobJdbc.findById(queued.id).get
      scheduler.stop()
      (done.status === JobStatus.Done) and
        (FirstUploadJdbc.find(Seq(image.pageId)) === Map(image.pageId -> FirstUploadJdbc.Checked(None, None))) and
        (FirstUploadBackfillHandler.stateOf(done).coverage must beSome(FirstUploadCoverage(0L, 1L, 0L)))
    }
  }
}
