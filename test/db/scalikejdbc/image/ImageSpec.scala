package db.scalikejdbc
package image

import org.intracer.wmua.Image
import testkit.RollbackDbSpec
import testkit.TestData
import testkit.TestData.addToContestCategory

class ImageSpec extends RollbackDbSpec {

  private def image(id: Long) =
    Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some(s"12-345-$id"))

  "fresh database" should {

    "be empty" in new AutoRollbackDb {
      imageDao.findAll() === Nil
    }

    "insert image" in new AutoRollbackDb {
      val id = 10
      val contestId = 20
      createContests(contestId)

      val image =
        Image(id, "File:Image.jpg", None, None, 640, 480, Some("12-345-6789"))
      TestData.insertImages(Seq(image))
      addToContestCategory(contestId, Seq(image))

      imageDao.findById(id) === Some(image)
      imageDao.findAll() === Seq(image)
    }

    "find by contest " in new AutoRollbackDb {
      val (contest1, contest2) = (10, 20)
      createContests(contest1, contest2)

      val images1 = (11 to 19).map(id => image(id))
      val images2 = (21 to 29).map(id => image(id))

      TestData.insertImages(images1 ++ images2)
      addToContestCategory(contest1, images1)
      addToContestCategory(contest2, images2)

      imageDao.findByContestId(10) === images1
      imageDao.findByContestId(20) === images2
    }

    "contests can share images" in new AutoRollbackDb {
      val (contest1, contest2) = (10, 20)
      createContests(contest1, contest2)

      val images1 = (11 to 19).map(id => image(id))
      val images2 = (21 to 29).map(id => image(id))
      val commonImages = (31 to 39).map(id => image(id))

      TestData.insertImages(images1 ++ images2 ++ commonImages)
      addToContestCategory(contest1, images1)
      addToContestCategory(contest2, images2)
      addToContestCategory(contest1, commonImages)
      addToContestCategory(contest2, commonImages)

      imageDao.findByContestId(10) === images1 ++ commonImages
      imageDao.findByContestId(20) === images2 ++ commonImages
    }
  }
}
