package db.scalikejdbc
package image

import org.intracer.wmua.Image
import testkit.CleanTablesEachExample
import testkit.RollbackDbSpec
import testkit.SerialGroup
import testkit.TestData
import testkit.TestData.addToContestCategory
import testkit.Unique

class ImageSpec extends RollbackDbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "empties the tables before each example (CleanTablesEachExample)"

  override protected def cleanTablesReason: String =
    "imageDao.findAll() is under test: the fresh table empty, then exactly the image inserted"

  private def image(id: Long) =
    Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some(s"12-345-$id"))

  "fresh database" should {

    "be empty" in new AutoRollbackDb {
      imageDao.findAll() === Nil
    }

    "insert image" in new AutoRollbackDb {
      val id = Unique.pageIds(1).head
      val contestId = newContest().getId

      val image =
        Image(id, "File:Image.jpg", None, None, 640, 480, Some("12-345-6789"))
      TestData.insertImages(Seq(image))
      addToContestCategory(contestId, Seq(image))

      imageDao.findById(id) === Some(image)
      imageDao.findAll() === Seq(image)
    }

    "find by contest " in new AutoRollbackDb {
      val Seq(contest1, contest2) = newContests(2).map(_.getId)

      val images1 = Unique.pageIds(9).map(id => image(id))
      val images2 = Unique.pageIds(9).map(id => image(id))

      TestData.insertImages(images1 ++ images2)
      addToContestCategory(contest1, images1)
      addToContestCategory(contest2, images2)

      imageDao.findByContestId(contest1) === images1
      imageDao.findByContestId(contest2) === images2
    }

    "contests can share images" in new AutoRollbackDb {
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
