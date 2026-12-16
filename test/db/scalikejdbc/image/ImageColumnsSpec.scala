package db.scalikejdbc
package image

import org.specs2.mutable.Specification
import org.specs2.specification.BeforeAll
import scalikejdbc._

/** [[ImageJdbc]] lists the columns an image is read from (`ImageJdbc.ImageColumns`) instead of loading
  * them from the table: this guard keeps that list equal to the table's columns, in the table's order,
  * but for the ones other readers own (V118's first-upload facts, [[FirstUploadJdbc]]). A column added
  * to `images` fails it until it is listed here or there.
  */
class ImageColumnsSpec extends Specification with TestDb with BeforeAll {
  sequential
  override def beforeAll(): Unit = SharedTestDb.init()

  /** The `images` columns not read into an Image, each with its reader. */
  private val ReadElsewhere: Map[String, String] = Map(
    "first_upload_ms"      -> "FirstUploadJdbc (V118)",
    "original_uploader"    -> "FirstUploadJdbc (V118)",
    "first_upload_checked" -> "FirstUploadJdbc (V118)"
  )

  "ImageJdbc's column list" should {
    "be the images table's columns, in order, but for those read elsewhere" in {
      val table = DB.readOnly { implicit s =>
        sql"""SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'images' ORDER BY ORDINAL_POSITION""".map(_.string(1).toLowerCase).list()
      }
      (table must containAllOf(ReadElsewhere.keys.toSeq)) and
        (table.filterNot(ReadElsewhere.contains) === ImageJdbc.ImageColumns) and
        (ImageJdbc.columns.toSeq === ImageJdbc.ImageColumns)
    }
  }
}
