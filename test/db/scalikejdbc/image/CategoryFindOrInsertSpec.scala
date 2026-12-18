package db.scalikejdbc
package image

import testkit.DbSpec
import testkit.TestData

/** A category saved with underscores is found by its normalised title (#111): no second row. */
class CategoryFindOrInsertSpec extends DbSpec {

  "CategoryJdbc.findOrInsert" should {

    "reuse the row saved with underscores for the spaced title" in {
      val saved = TestData.findOrInsertCategory("Category:Images_from_Wiki_Loves_Earth")
      TestData.findOrInsertCategory("Category:Images from Wiki Loves Earth") === saved
      CategoryJdbc.findAll().size === 1
    }

    "reuse the row of the exact title, and insert a title it has none of" in {
      val saved = TestData.findOrInsertCategory("Category:Foo bar")
      TestData.findOrInsertCategory("Category:Foo bar") === saved
      TestData.findOrInsertCategory("Category:Other") !== saved
      CategoryJdbc.findAll().size === 2
    }
  }
}
