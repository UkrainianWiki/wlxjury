package services.imports

import db.scalikejdbc.{FirstUploadJdbc, SharedTestDb, TestDb, User}
import java.time.Instant
import org.intracer.wmua.Image
import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAll, BeforeEach}
import scalikejdbc._
import services.TestRoundServices
import services.jobs.{JobJdbc, JobStatus}

class FirstUploadBackfillSpec extends Specification with TestDb with BeforeAll with BeforeEach {
  sequential
  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()

  private val first = Instant.parse("2020-05-01T12:00:00Z")
  private def answered(id: Long) =
    FakeFile(Image(id, s"File:$id.jpg", None, None, 640, 480), firstUpload = Some(CommonsSource.FirstUpload(Some(first), Some("Uploader"))))
  private val root = User("root", "root@example.com", id = Some(1L))

  "first upload backfill" should {
    "fail a step Commons didn't answer, resume it on Retry, and leave a file with no history unchecked" in {
      imageDao.batchInsert((1L to 5L).map(id => Image(id, s"File:$id.jpg", None, None, 640, 480, author = Some("Credit"))))
      DB.localTx(implicit s => FirstUploadJdbc.recordIfUnchecked(4L, Some(first), Some("Previous")))
      // 5: marked deleted on Commons, never asked
      DB.autoCommit(implicit s => sql"UPDATE images SET deleted_at = CURRENT_TIMESTAMP(3) WHERE page_id = 5".update())
      // 3: Commons answers no history for it (deleted there meanwhile, or a page it can't give)
      val commons = new FakeCommonsSource(Seq(answered(1L), answered(2L), FakeFile(Image(3L, "File:3.jpg", None, None, 640, 480))))
      commons.failFirstUploadBatches = Set(2) // the step of file 2
      val scheduler = TestRoundServices.inlineScheduler(new FirstUploadBackfillHandler(commons, 1))
      val queued = DB.localTx(implicit s => scheduler.enqueue(FirstUploadBackfillHandler.newJob(root))).toOption.get
      scheduler.started(queued.id)
      val failed = JobJdbc.findById(queued.id).get
      val partial = FirstUploadJdbc.find(Seq(1L, 2L, 3L))
      val retried = scheduler.retry(queued.id).toOption.get
      val stored = FirstUploadJdbc.find(Seq(1L, 2L, 3L, 5L))
      val state = FirstUploadBackfillHandler.stateOf(retried)
      scheduler.stop()
      (failed.status === JobStatus.Failed) and (failed.failure.map(_.key) must beSome(FirstUploadBackfillHandler.FailedKey)) and
        (failed.failure.flatMap(_.reference) must beSome("fakeref")) and
        (partial.keySet === Set(1L)) and (retried.status === JobStatus.Done) and
        (stored.keySet === Set(1L, 2L)) and (stored(2L).at must beSome(first)) and
        (state.firstUploadsUnanswered === 1L) and (state.firstUploadsRecorded === 2L) and
        (state.coverage must beSome(FirstUploadCoverage(known = 3L, unknown = 0L, unchecked = 1L))) and
        (FirstUploadJdbc.find(Seq(4L)).get(4L).flatMap(_.uploader) must beSome("Previous")) and
        (imageDao.findByPageIds(Seq(1L)).apply(1L).author must beSome("Credit")) and
        (commons.firstUploadBatches.get === 4)
    }

    "record a history without a time as checked, unknown" in {
      imageDao.batchInsert(Seq(Image(1L, "File:1.jpg", None, None, 640, 480)))
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(1L, "File:1.jpg", None, None, 640, 480),
        firstUpload = Some(CommonsSource.FirstUpload(None, None)))))
      val scheduler = TestRoundServices.inlineScheduler(new FirstUploadBackfillHandler(commons))
      val queued = DB.localTx(implicit s => scheduler.enqueue(FirstUploadBackfillHandler.newJob(root))).toOption.get
      scheduler.started(queued.id)
      val done = JobJdbc.findById(queued.id).get
      scheduler.stop()
      (done.status === JobStatus.Done) and
        (FirstUploadJdbc.find(Seq(1L)) === Map(1L -> FirstUploadJdbc.Checked(None, None))) and
        (FirstUploadBackfillHandler.stateOf(done).coverage must beSome(FirstUploadCoverage(0L, 1L, 0L)))
    }
  }
}
