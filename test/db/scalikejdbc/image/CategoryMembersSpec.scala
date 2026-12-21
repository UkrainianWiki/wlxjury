package db.scalikejdbc
package image

import scalikejdbc._
import testkit.DbSpec
import testkit.TestData
import testkit.Unique

import java.sql.SQLException

/** category_members' foreign keys (V24, enforced on production since V65): a member is a file and a
  * category that exist, and goes with either. [[CategoryLinkJdbc]] relies on them, as the deletes of
  * images and categories do.
  */
class CategoryMembersSpec extends DbSpec {

  private def members(): List[(Long, Long)] =
    sql"SELECT category_id, page_id FROM category_members ORDER BY category_id, page_id"
      .map(rs => rs.long(1) -> rs.long(2)).list()

  private def exec(statement: SQLSyntax): Unit = sql"$statement".update(): Unit

  "a category member" should {

    "be refused for a file or a category that doesn't exist" in {
      val category = TestData.findOrInsertCategory(Unique.name("Category:Images from Wiki Loves Earth 2025 in Ukraine"))
      val file = Unique.pageIds(1).head
      insertImagesFor(file)
      // no such file (a page id below those Unique gives, which no example inserts) and no such category (an id below
      // the database's first, 1,000,000)
      (exec(sqls"INSERT INTO category_members (category_id, page_id) VALUES ($category, 404)") must
        throwA[SQLException]) and
        (exec(sqls"INSERT INTO category_members (category_id, page_id) VALUES (999999, $file)") must
          throwA[SQLException]) and
        (members() must beEmpty)
    }

    "go with its file and with its category" in {
      val kept = TestData.findOrInsertCategory(Unique.name("Category:Images from Wiki Loves Earth 2025"))
      val gone = TestData.findOrInsertCategory(Unique.name("Category:Images from Wiki Loves Earth 2025 in Ukraine"))
      val Seq(p1, p2) = Unique.pageIds(2)
      insertImagesFor(p1, p2)
      CategoryLinkJdbc.linkIgnore(kept, Seq(p1, p2))(AutoSession)
      CategoryLinkJdbc.linkIgnore(gone, Seq(p1, p2))(AutoSession)

      exec(sqls"DELETE FROM images WHERE page_id = $p2")
      val afterImage = members()
      exec(sqls"DELETE FROM category WHERE id = $gone")
      (afterImage === List(kept -> p1, gone -> p1)) and (members() === List(kept -> p1))
    }
  }
}
