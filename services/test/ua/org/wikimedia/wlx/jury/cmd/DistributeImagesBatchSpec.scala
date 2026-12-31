package ua.org.wikimedia.wlx.jury.cmd

import db.scalikejdbc._
import scalikejdbc._
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.cmd.InMemoryDistribution._
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

/** A distribution writes images x jurors vote rows. The driver doesn't split one
  * JDBC batch to fit the server's max_allowed_packet, so a single batch of them fails
  * with "Socket error" once it outgrows it. The test container keeps testcontainers'
  * max_allowed_packet of 1M, where that happens between 20k and 30k rows (production's
  * 16M: roughly 400k rows, e.g. 40k images x 10 jurors).
  */
class DistributeImagesBatchSpec extends ScopedDbSpec {

  private lazy val distributor = new DistributeImages(ImageJdbc)

  "distributeImages" should {

    "insert a distribution larger than max_allowed_packet in one batch" in {
      implicit val contest: ContestJury = newContest()
      val packet = sql"SELECT @@max_allowed_packet".map(_.long(1)).single().get
      val round = TestData.insertRound(Round(None, 1, None, contest.getId, distribution = 0, createdAt = now))
      val jurors = createUsers("jury", (1 to 10): _*)
      val images = Unique.pageIds(4000).zip(1 to 4000).map { case (id, i) =>
        Image(id, s"File:Image$i.jpg", None, None, 640, 480, Some(s"12-345-$i"))
      }
      TestData.insertImages(images)

      distributor.distributeImages(round, images, jurors) === 40000
      ImageJdbc.imageCountByRounds(Seq(round.getId)).values.sum === 4000
      sql"SELECT COUNT(*) FROM vote WHERE round_id = ${round.getId}".map(_.int(1)).single().get === 40000
      packet must be_<=(1024L * 1024) // the container's limit the batch must fit
    }

    "insert nothing when a chunk fails" in {
      implicit val contest: ContestJury = newContest()
      val round = TestData.insertRound(Round(None, 1, None, contest.getId, distribution = 0, createdAt = now))
      val jurors = createUsers("jury", (1 to 2): _*)
      val images = Unique.pageIds(6000).zip(1 to 6000).map { case (id, i) =>
        Image(id, s"File:Image$i.jpg", None, None, 640, 480, None)
      }
      TestData.insertImages(images)
      // a row already there makes the last chunk violate the unique index
      TestData.insertVote(images.last.pageId, rate = 0, juryId = jurors.sorted.last.getId, roundId = round.getId)

      distributor.distributeImages(round, images, jurors) must throwA[Exception]
      sql"SELECT COUNT(*) FROM vote WHERE round_id = ${round.getId}".map(_.int(1)).single().get === 1
    }
  }
}
