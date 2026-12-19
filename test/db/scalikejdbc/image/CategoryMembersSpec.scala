package db.scalikejdbc
package image

import scalikejdbc._
import testkit.DbSpec
import testkit.TestData

import java.sql.SQLException

/** category_members' foreign keys (V24, enforced on production since V65): a member is a file and a
  * category that exist, and goes with either. [[CategoryLinkJdbc]] relies on them, as the deletes of
  * images and categories do.
  */
class CategoryMembersSpec extends DbSpec {

  private def members(): List[(Long, Long)] = DB.readOnly { implicit s =>
    sql"SELECT category_id, page_id FROM category_members ORDER BY category_id, page_id"
      .map(rs => rs.long(1) -> rs.long(2)).list()
  }

  private def exec(statement: SQLSyntax): Unit = DB.autoCommit(implicit s => sql"$statement".update(): Unit)

  "a category member" should {

    "be refused for a file or a category that doesn't exist" in {
      val category = TestData.findOrInsertCategory("Category:Images from Wiki Loves Earth 2025 in Ukraine")
      insertImagesFor(100L)
      (exec(sqls"INSERT INTO category_members (category_id, page_id) VALUES ($category, 404)") must
        throwA[SQLException]) and
        (exec(sqls"INSERT INTO category_members (category_id, page_id) VALUES (${category + 1000}, 100)") must
          throwA[SQLException]) and
        (members() must beEmpty)
    }

    "go with its file and with its category" in {
      val kept = TestData.findOrInsertCategory("Category:Images from Wiki Loves Earth 2025")
      val gone = TestData.findOrInsertCategory("Category:Images from Wiki Loves Earth 2025 in Ukraine")
      insertImagesFor(100L, 101L)
      CategoryLinkJdbc.linkIgnore(kept, Seq(100L, 101L))(AutoSession)
      CategoryLinkJdbc.linkIgnore(gone, Seq(100L, 101L))(AutoSession)

      exec(sqls"DELETE FROM images WHERE page_id = 101")
      val afterImage = members()
      exec(sqls"DELETE FROM category WHERE id = $gone")
      (afterImage === List(kept -> 100L, gone -> 100L)) and (members() === List(kept -> 100L))
    }
  }
}
