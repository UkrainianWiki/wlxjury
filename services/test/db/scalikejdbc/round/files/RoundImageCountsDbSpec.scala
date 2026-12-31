package db.scalikejdbc
package round
package files

import services.RoundService
import services.TestRoundServices
import testkit.DbSpec
import testkit.SerialGroup
import testkit.TestData
import testkit.TestData.addToContestCategory
import testkit.Unique
import ua.org.wikimedia.wlx.jury.cmd.DistributeImages
import ua.org.wikimedia.wlx.jury.cmd.InMemoryDistribution._
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

/** The cached per-round image counts follow every write that changes a round's
  * images, without the cache being cleared by hand. The writes and the counts use
  * autoSession, so the examples commit, each on its own rows (testing practices §2.1a).
  *
  * In the serial group, its examples one at a time: the cache ([[RoundImageCounts]]) is the JVM's, and every other
  * example's start empties it (`SharedTestDb.resetCaches`), so beside another example a write that no longer
  * invalidates its round's count would pass whenever a neighbour's start emptied the cache before the read.
  */
class RoundImageCountsDbSpec extends DbSpec with SerialGroup {

  override protected def serialReason: String =
    "checks that writes invalidate RoundImageCounts, the JVM's cache, which every other example's start empties"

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
      (ImageJdbc.imageCountByRounds(Seq(round.getId, empty.getId)) === Map(round.getId -> 3)) and
        (ImageJdbc.imageCountByRounds(Nil) === Map.empty)
    }
  }

  "RoundImageCounts" should {

    "follow image distribution" in {
      val (_, round, images, jurors) = setUp(3)
      val before = count(round.getId)
      distributor.distributeImages(round, images.take(2), jurors)
      val two = count(round.getId)
      distributor.distributeImages(round, images.drop(2), jurors)
      (before === 0) and (two === 2) and (count(round.getId) === 3)
    }

    "follow distributing new files to a round" in {
      val (contest, _, images, jurors) = setUp(4)
      addToContestCategory(contest.getId, images.take(2))
      val created = roundService.createNewRound(
        Round(None, 0, Some("R2"), contest.getId, distribution = 1, active = true, createdAt = now),
        jurors.map(_.getId))
      val first = count(created.getId)

      addToContestCategory(contest.getId, images.drop(2))
      val distributed = roundService.distributeNewImages(created.getId)
      (first === 2) and (distributed === 2) and (count(created.getId) === 4)
    }

    "keep the files whose votes go (removing an image, the unrated votes): their rows stay (P3-1)" in {
      val (_, round, images, jurors) = setUp(3)
      distributor.distributeImages(round, images, jurors)
      val distributed = count(round.getId)
      TestVoteWrites.removeImage(images.head.pageId, round.getId)
      val afterRemove = count(round.getId)
      TestData.rateVote(images(1).pageId, jurors.head.getId, round.getId, 1)
      TestVoteWrites.removeUnrated(round.getId)
      (distributed === 3) and (afterRemove === 3) and (count(round.getId) === 3)
    }

    "follow moving an image to another round" in {
      val (contest, round, images, jurors) = setUp(2)
      val other = TestData.insertRound(Round(None, 2, None, contest.getId, createdAt = now))
      distributor.distributeImages(round, images, jurors)
      val before = (count(round.getId), count(other.getId))
      TestVoteWrites.setRound(images.head.pageId, round.getId, other.getId)
      // the source round keeps the file's row, with no votes (P3-1)
      (before === ((2, 0))) and (count(round.getId) === 2) and (count(other.getId) === 1)
    }

    "not change on a vote" in {
      val (_, round, images, jurors) = setUp(2)
      distributor.distributeImages(round, images, jurors)
      val before = count(round.getId)
      TestData.rateVote(images.head.pageId, jurors.head.getId, round.getId, 1)
      (before === 2) and (count(round.getId) === ImageJdbc.imageCountByRounds(Seq(round.getId)).apply(round.getId))
    }
  }
}
