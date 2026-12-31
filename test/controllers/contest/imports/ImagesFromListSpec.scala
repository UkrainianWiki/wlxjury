package controllers
package contest.imports

import services.TestImportServices
import services.imports.{CommonsLogin, ImportSource, MwCommonsSource}
import testkit.ScopedDbSpec
import testkit.TestData
import ua.org.wikimedia.wlx.jury.JuryTestHelpers

/** Importing a pasted list of files, over the live Commons: only with -Dintegration=true. */
class ImagesFromListSpec extends ScopedDbSpec with JuryTestHelpers {

  private val categoryName = "Category:Category Name"

  "contest" should {

    "import from list" in {
      if (!sys.props.get("integration").contains("true"))
        skipped("reads the live Wikimedia Commons: run with -Dintegration=true")
      val list = resourceAsString("ArmeniaImageList.txt")
      val uniqueNormalizedNames = ImportSource.titles(list)

      val contest = TestData.insertContest("WLE", 2020, "Armenia", Some(categoryName))

      val commons = new MwCommonsSource(Global.commons, CommonsLogin.anonymous(Global.commons))
      new TestImportServices(commons).imageService.importFiles(contest, categoryName, list)

      // the contest's own category, which the import fills (not the latest category of the database)
      val images = imageDao.findByCategory(contestDao.findById(contest.getId).flatMap(_.categoryId).get)

      // a file renamed on Commons since the list was made: imported by the title it redirects to
      val renamed = "File:-1 Բնություն S-N 01.jpg" -> "File:Մեծ Պառնի գյուղի շրջակայքը 16-05-2020.jpg"
      val missingImages = uniqueNormalizedNames.toSet -- images.map(_.title).toSet
      missingImages === Set(renamed._1)
      images.map(_.title) must contain(renamed._2)

      images.size === uniqueNormalizedNames.length
    }
  }
}
