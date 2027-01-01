package services
package images

import com.typesafe.config.ConfigFactory
import db.scalikejdbc.{ContestJuryJdbc, Round, User}
import org.apache.pekko.actor.ActorSystem
import org.specs2.specification.AfterAll
import play.api.Configuration
import testkit.{ScopedDbSpec, TestData, Unique}
import ua.org.wikimedia.wlx.jury.{Image, ThumbSizes}

import java.nio.file.Files
import scala.concurrent.Await
import scala.concurrent.duration._

/** "Download images locally" reads its files with their contest's size scheme, which it fills them at and never
  * changes (the own-gallery plan's Q8): for the contest's files and for a round's.
  */
class DownloadSizesSpec extends ScopedDbSpec with AfterAll {

  private implicit val system: ActorSystem = ActorSystem("DownloadSizesSpec")

  override def afterAll(): Unit = { val _ = Await.result(system.terminate(), 10.seconds) }

  /** A service over an empty cache of its own; nothing listens at its Wikimedia (port 1). */
  private def service() = {
    val dir = Files.createTempDirectory("download-sizes").toFile
    dir.deleteOnExit()
    new LocalImageCacheService(
      Configuration(ConfigFactory.parseString(
        s"""wlxjury.thumbs.local-path = "${dir.getAbsolutePath.replace("\\", "/")}"
         |wlxjury.thumbs.wiki-base-url = "http://127.0.0.1:1"
         |""".stripMargin)),
      system)(system.dispatcher)
  }

  /** A contest in `sizes` with two files of its own, and a round of it with the first. */
  private def contest(sizes: ThumbSizes) = {
    val contest = TestData.insertContest(s"WLE ${Unique.next()}", 2026, "Ukraine")
    val images = Unique.pageIds(2).map(id =>
      Image(id, s"File:Download sizes $id.jpg", Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/D$id.jpg"),
        None, 1600, 1200))
    TestData.addContestFiles(contest.getId, images)
    val round = TestData.insertRound(Round(None, 1, Some("R1"), contest.getId))
    val juror = TestData.createAccount(
      User("Juror", Unique.email("juror", "example.org"), None, Set("jury"), contestId = contest.id))
    TestData.insertVote(images.head.pageId, rate = 0, juryId = juror.getId, roundId = round.getId)
    ContestJuryJdbc.setThumbSizes(contest.getId, sizes)
    (contest.getId, round.getId, images.map(_.pageId))
  }

  "a download's files" should {

    "come with their contest's scheme, for the contest and for a round, standard or legacy" in {
      val svc = service()
      val seen = Seq(ThumbSizes.Standard, ThumbSizes.Legacy).map { sizes =>
        val (contestId, roundId, pageIds) = contest(sizes)
        val all = svc.contestDownload(contestId)
        val ofRound = svc.roundDownload(contestId, roundId)
        (all.sizes, all.images.map(_.pageId).sorted == pageIds.sorted, ofRound.sizes,
          ofRound.images.map(_.pageId) == pageIds.take(1), ContestJuryJdbc.thumbSizes(contestId))
      }
      seen === Seq((ThumbSizes.Standard, true, ThumbSizes.Standard, true, ThumbSizes.Standard),
        (ThumbSizes.Legacy, true, ThumbSizes.Legacy, true, ThumbSizes.Legacy))
    }
  }
}
