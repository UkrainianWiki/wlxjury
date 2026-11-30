package db.scalikejdbc

import java.time.Instant
import org.intracer.wmua.Image
import org.specs2.mutable.Specification
import org.specs2.specification.BeforeAll

class FirstUploadJdbcSpec extends Specification with BeforeAll with TestDb {
  sequential
  override def beforeAll(): Unit = SharedTestDb.init()

  "first upload metadata" should {
    "distinguish unchecked and checked-unknown, preserve the first recorded value and leave author alone" in new AutoRollbackDb {
      imageDao.batchInsert(Seq(Image(1L, "File:One.jpg", None, None, 800, 600, author = Some("Credit")),
        Image(2L, "File:Two.jpg", None, None, 800, 600)))
      val first = Instant.parse("2020-05-01T12:00:00Z")
      val before = FirstUploadJdbc.find(Seq(1L, 2L))
      val written = FirstUploadJdbc.recordIfUnchecked(1L, Some(first), Some("Uploader"))
      val unknown = FirstUploadJdbc.recordIfUnchecked(2L, None, None)
      val repeated = FirstUploadJdbc.recordIfUnchecked(1L, Some(Instant.parse("2024-01-01T00:00:00Z")), Some("Other"))
      val stored = FirstUploadJdbc.find(Seq(1L, 2L))
      (before must beEmpty) and (written must beTrue) and (unknown must beTrue) and (repeated must beFalse) and
        (stored.get(1L) must beSome(FirstUploadJdbc.Checked(Some(first), Some("Uploader")))) and
        (stored.get(2L) must beSome(FirstUploadJdbc.Checked(None, None))) and
        (ImageJdbc.findByPageIds(Seq(1L))(session)(1L).author must beSome("Credit"))
    }
  }
}
