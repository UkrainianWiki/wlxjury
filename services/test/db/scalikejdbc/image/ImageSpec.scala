package db.scalikejdbc
package image

import scalikejdbc.sqls
import testkit.RollbackDbSpec
import testkit.TestData
import testkit.TestData.addToContestCategory
import testkit.Unique
import ua.org.wikimedia.wlx.jury.Image

class ImageSpec extends RollbackDbSpec {
  private def image(id: Long) =
    Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some(s"12-345-$id"))

  "files" should {

    "insert image" in AutoRollbackDb { implicit session =>
      val id = Unique.pageIds(1).head
      val contestId = newContest().getId

      val image =
        Image(id, "File:Image.jpg", None, None, 640, 480, Some("12-345-6789"))
      TestData.insertImages(Seq(image))
      addToContestCategory(contestId, Seq(image))

      imageDao.findById(id) === Some(image)
      // the example's page id once, as inserted, read by it: another spec's file may have no width, which the mapper
      // can't read (testing practices §2.1a); on a fresh table: FindAllFreshTableSpec
      imageDao.findAllBy(sqls.eq(imageDao.defaultAlias.pageId, id)) === Seq(image)
    }

    "find by contest " in AutoRollbackDb { implicit session =>
      val Seq(contest1, contest2) = newContests(2).map(_.getId)

      val images1 = Unique.pageIds(9).map(id => image(id))
      val images2 = Unique.pageIds(9).map(id => image(id))

      TestData.insertImages(images1 ++ images2)
      addToContestCategory(contest1, images1)
      addToContestCategory(contest2, images2)

      imageDao.findByContestId(contest1) === images1
      imageDao.findByContestId(contest2) === images2
    }

    "contests can share images" in AutoRollbackDb { implicit session =>
      val Seq(contest1, contest2) = newContests(2).map(_.getId)

      val images1 = Unique.pageIds(9).map(id => image(id))
      val images2 = Unique.pageIds(9).map(id => image(id))
      val commonImages = Unique.pageIds(9).map(id => image(id))

      TestData.insertImages(images1 ++ images2 ++ commonImages)
      addToContestCategory(contest1, images1)
      addToContestCategory(contest2, images2)
      addToContestCategory(contest1, commonImages)
      addToContestCategory(contest2, commonImages)

      imageDao.findByContestId(contest1) === images1 ++ commonImages
      imageDao.findByContestId(contest2) === images2 ++ commonImages
    }
  }
}
