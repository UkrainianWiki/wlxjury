package db.scalikejdbc
package image

import testkit.DbSpec

/** A category saved with underscores is found by its normalised title (#111): no second row. */
class CategoryFindOrInsertSpec extends DbSpec {

  "CategoryJdbc.findOrInsert" should {

    "reuse the row saved with underscores for the spaced title" in {
      val saved = CategoryJdbc.findOrInsert("Category:Images_from_Wiki_Loves_Earth")
      CategoryJdbc.findOrInsert("Category:Images from Wiki Loves Earth") === saved
      CategoryJdbc.findAll().size === 1
    }

    "reuse the row of the exact title, and insert a title it has none of" in {
      val saved = CategoryJdbc.findOrInsert("Category:Foo bar")
      CategoryJdbc.findOrInsert("Category:Foo bar") === saved
      CategoryJdbc.findOrInsert("Category:Other") !== saved
      CategoryJdbc.findAll().size === 2
    }
  }
}
