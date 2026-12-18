package controllers
package contest.imports

import db.scalikejdbc.CategoryJdbc
import org.intracer.wmua.JuryTestHelpers
import services.TestImportServices
import services.imports.{CommonsLogin, ImportSource, MwCommonsSource}
import testkit.DbSpec
import testkit.TestData

/** Importing a pasted list of files, over the live Commons: only with -Dintegration=true. */
class ImagesFromListSpec extends DbSpec with JuryTestHelpers {

  private val categoryDao = CategoryJdbc

  private val categoryName = "Category:Category Name"
  private val contestId = 10

  "contest" should {

    "import from list" in {
      if (!sys.props.get("integration").contains("true"))
        skipped("reads the live Wikimedia Commons: run with -Dintegration=true")
      val list = resourceAsString("ArmeniaImageList.txt")
      val uniqueNormalizedNames = ImportSource.titles(list)

      val contest = TestData.insertContest(Some(contestId), "WLE", 2020, "Armenia", Some(categoryName))

      val commons = new MwCommonsSource(Global.commons, CommonsLogin.anonymous(Global.commons))
      new TestImportServices(commons).imageService.importFiles(contest, categoryName, list)

      val dbCategories = categoryDao.findAll()

      val images = imageDao.findByCategory(dbCategories.last.id)

      // a file renamed on Commons since the list was made: imported by the title it redirects to
      val renamed = "File:-1 Բնություն S-N 01.jpg" -> "File:Մեծ Պառնի գյուղի շրջակայքը 16-05-2020.jpg"
      val missingImages = uniqueNormalizedNames.toSet -- images.map(_.title).toSet
      missingImages === Set(renamed._1)
      images.map(_.title) must contain(renamed._2)

      images.size === uniqueNormalizedNames.length
    }
  }
}
