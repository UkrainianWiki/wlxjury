package db.scalikejdbc
package authors

import testkit.ScopedRollbackDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.Image

import java.time.Instant

class FirstUploadJdbcSpec extends ScopedRollbackDbSpec {

  "first upload metadata" should {
    "distinguish unchecked and checked-unknown, preserve the first recorded value and leave author alone" in AutoRollbackDb {
      implicit session =>
        val Seq(p1, p2) = Unique.pageIds(2)
        TestData.insertImages(Seq(Image(p1, "File:One.jpg", None, None, 800, 600, author = Some("Credit")),
          Image(p2, "File:Two.jpg", None, None, 800, 600)))
        val first = Instant.parse("2020-05-01T12:00:00Z")
        val before = FirstUploadJdbc.find(Seq(p1, p2))
        val written = FirstUploadJdbc.recordIfUnchecked(p1, Some(first), Some("Uploader"))
        val unknown = FirstUploadJdbc.recordIfUnchecked(p2, None, None)
        val repeated = FirstUploadJdbc.recordIfUnchecked(p1, Some(Instant.parse("2024-01-01T00:00:00Z")), Some("Other"))
        val stored = FirstUploadJdbc.find(Seq(p1, p2))
        (before must beEmpty) and (written must beTrue) and (unknown must beTrue) and (repeated must beFalse) and
          (stored.get(p1) must beSome(FirstUploadJdbc.Checked(Some(first), Some("Uploader")))) and
          (stored.get(p2) must beSome(FirstUploadJdbc.Checked(None, None))) and
          (ImageJdbc.findByPageIds(Seq(p1))(session)(p1).author must beSome("Credit"))
    }
  }
}
