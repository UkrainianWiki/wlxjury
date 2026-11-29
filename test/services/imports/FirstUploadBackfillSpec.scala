package services.imports

import db.scalikejdbc.{FirstUploadJdbc, SharedTestDb, TestDb, User}
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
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

  "first upload backfill" should {
    "resume after a fetch failure and record unknown metadata without changing credits" in {
      imageDao.batchInsert((1L to 4L).map(id => Image(id, s"File:$id.jpg", None, None, 640, 480, author = Some("Credit"))))
      val first = Instant.parse("2020-05-01T12:00:00Z")
      DB.localTx(implicit s => FirstUploadJdbc.recordIfUnchecked(4L, Some(first), Some("Previous")))
      val calls = new AtomicInteger()
      val commons = new FakeCommonsSource(Nil) {
        override def firstUploads(ids: Seq[Long]): Map[Long, CommonsSource.FirstUpload] = {
          if (calls.incrementAndGet() == 2) throw new RuntimeException("simulated failure")
          ids.filterNot(_ == 3L).map(id => id -> CommonsSource.FirstUpload(Some(first), Some("Uploader"))).toMap
        }
      }
      val handler = new FirstUploadBackfillHandler(commons, 1)
      val scheduler = TestRoundServices.inlineScheduler(handler)
      val queued = DB.localTx(implicit s => scheduler.enqueue(FirstUploadBackfillHandler.newJob(User("root", "root@example.com", id = Some(1L))))).toOption.get
      scheduler.started(queued.id)
      val failed = JobJdbc.findById(queued.id).get
      val partial = FirstUploadJdbc.find(Seq(1L, 2L, 3L))
      val retried = scheduler.retry(queued.id).toOption.get
      val stored = FirstUploadJdbc.find(Seq(1L, 2L, 3L))
      val coverage = FirstUploadBackfillHandler.stateOf(retried).coverage
      scheduler.stop()
      (failed.status === JobStatus.Failed) and (partial.keySet === Set(1L)) and (retried.status === JobStatus.Done) and
        (stored.keySet === Set(1L, 2L, 3L)) and (stored(3L) === FirstUploadJdbc.Checked(None, None)) and
        (stored(1L).at must beSome(first)) and
        (coverage must beSome(FirstUploadCoverage(3L, 1L, 0L))) and
        (imageDao.findByPageIds(Seq(1L)).apply(1L).author must beSome("Credit"))
    }
  }
}
