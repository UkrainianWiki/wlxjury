package db.scalikejdbc
package image

import scalikejdbc._
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique

/** A category saved with underscores is found by its normalised title (#111): no second row. Each example's
  * titles carry a suffix of its own (a title is a unique key, and other examples' rows stay: testing
  * practices §2.1a), and it counts the rows of its titles.
  */
class CategoryFindOrInsertSpec extends ScopedDbSpec {

  private def rows(titles: String*): Int =
    sql"SELECT COUNT(*) FROM category WHERE title IN ($titles)".map(_.int(1)).single().getOrElse(0)

  "CategoryJdbc.findOrInsert" should {

    "reuse the row saved with underscores for the spaced title" in {
      val tag = Unique.tag()
      val (underscored, spaced) =
        (s"Category:Images_from_Wiki_Loves_Earth$tag", s"Category:Images from Wiki Loves Earth$tag")
      val saved = TestData.findOrInsertCategory(underscored)
      (TestData.findOrInsertCategory(spaced) === saved) and (rows(underscored, spaced) === 1)
    }

    "reuse the row of the exact title, and insert a title it has none of" in {
      val tag = Unique.tag()
      val (foo, other) = (s"Category:Foo bar$tag", s"Category:Other$tag")
      val saved = TestData.findOrInsertCategory(foo)
      (TestData.findOrInsertCategory(foo) === saved) and (TestData.findOrInsertCategory(other) !== saved) and
        (rows(foo, other) === 2)
    }
  }
}
