package db.scalikejdbc
package round
package files

import org.intracer.wmua.cmd.DistributeImages
import org.intracer.wmua.cmd.InMemoryDistribution._
import org.intracer.wmua.{ContestJury, Image}
import services.RoundService
import services.TestRoundServices
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.TestData.addToContestCategory
import testkit.Unique

/** The cached per-round image counts follow every write that changes a round's
  * images, without the cache being cleared by hand. The writes and the counts use
  * autoSession, so the tests commit their data (emptying the database before each).
  */
class RoundImageCountsDbSpec extends ScopedDbSpec {

  private lazy val distributor = new DistributeImages(ImageJdbc)
  private lazy val roundService = TestRoundServices.roundService()

  private def count(roundId: Long): Int =
    RoundImageCounts.get(Seq(roundId))(ImageJdbc.imageCountByRounds)(roundId)

  private def image(id: Long) = Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some(s"12-345-$id"))

  private def setUp(images: Int, jurors: Int = 2): (ContestJury, Round, Seq[Image], Seq[User]) = {
    implicit val contest: ContestJury = newContest()
    val round = TestData.insertRound(
      Round(None, 1, Some("R1"), contest.getId, distribution = 0, active = true, createdAt = now))
    val imgs = Unique.pageIds(images).map(image)
    TestData.insertImages(imgs)
    (contest, round, imgs, createUsers("jury", (1 to jurors): _*))
  }

  "imageCountByRounds" should {
    "count distinct images per round and leave out rounds without images" in {
      val (contest, round, images, jurors) = setUp(3)
      val empty = TestData.insertRound(Round(None, 2, None, contest.getId, createdAt = now))
      distributor.distributeImages(round, images, jurors)
      ImageJdbc.imageCountByRounds(Seq(round.getId, empty.getId)) === Map(round.getId -> 3)
      ImageJdbc.imageCountByRounds(Nil) === Map.empty
    }
  }

  "RoundImageCounts" should {

    "follow image distribution" in {
      val (_, round, images, jurors) = setUp(3)
      count(round.getId) === 0
      distributor.distributeImages(round, images.take(2), jurors)
      count(round.getId) === 2
      distributor.distributeImages(round, images.drop(2), jurors)
      count(round.getId) === 3
    }

    "follow distributing new files to a round" in {
      val (contest, _, images, jurors) = setUp(4)
      addToContestCategory(contest.getId, images.take(2))
      val created = roundService.createNewRound(
        Round(None, 0, Some("R2"), contest.getId, distribution = 1, active = true, createdAt = now),
        jurors.map(_.getId))
      count(created.getId) === 2

      addToContestCategory(contest.getId, images.drop(2))
      roundService.distributeNewImages(created.getId) === 2
      count(created.getId) === 4
    }

    "keep the files whose votes go (removing an image, the unrated votes): their rows stay (P3-1)" in {
      val (_, round, images, jurors) = setUp(3)
      distributor.distributeImages(round, images, jurors)
      count(round.getId) === 3
      TestVoteWrites.removeImage(images.head.pageId, round.getId)
      count(round.getId) === 3
      TestData.rateVote(images(1).pageId, jurors.head.getId, round.getId, 1)
      TestVoteWrites.removeUnrated(round.getId)
      count(round.getId) === 3
    }

    "follow moving an image to another round" in {
      val (contest, round, images, jurors) = setUp(2)
      val other = TestData.insertRound(Round(None, 2, None, contest.getId, createdAt = now))
      distributor.distributeImages(round, images, jurors)
      count(round.getId) === 2
      count(other.getId) === 0
      TestVoteWrites.setRound(images.head.pageId, round.getId, other.getId)
      // the source round keeps the file's row, with no votes (P3-1)
      count(round.getId) === 2
      count(other.getId) === 1
    }

    "not change on a vote" in {
      val (_, round, images, jurors) = setUp(2)
      distributor.distributeImages(round, images, jurors)
      count(round.getId) === 2
      TestData.rateVote(images.head.pageId, jurors.head.getId, round.getId, 1)
      count(round.getId) === ImageJdbc.imageCountByRounds(Seq(round.getId)).apply(round.getId)
    }
  }
}
