package db.scalikejdbc
package image

import db.scalikejdbc.rewrite.ImageDbNew.SelectionQuery
import scalikejdbc._
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

/** vote.monument_id is a copy of images.monument_id that the galleries sort and
  * filter regions on: changing an image's monument id must change it too. The updates
  * run in their own transaction, so the tests commit their data.
  */
class ImageMonumentIdSyncSpec extends ScopedDbSpec {

  private def image(id: Long, monumentId: String) =
    Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some(monumentId))

  /** Two images, each rated by two jurors in two rounds. Returns (juror ids, round ids, the images' page ids). */
  private def setUp(): (Seq[Long], Seq[Long], Seq[Long]) = {
    implicit val contest: ContestJury = newContest()
    val rounds = (1 to 2).map(n => TestData.insertRound(Round(None, n, None, contest.getId, createdAt = now)).getId)
    val jurors = createUsers("jury", 1, 2).map(_.getId)
    val Seq(p1, p2) = Unique.pageIds(2)
    val images = Seq(image(p1, "07-101-0001"), image(p2, "07-101-0002"))
    TestData.insertImages(images)
    for (img <- images; r <- rounds; j <- jurors)
      TestData.insertVote(img.pageId, rate = 0, juryId = j, roundId = r, monumentId = img.monumentId)
    (jurors, rounds, images.map(_.pageId))
  }

  private def selectionMonumentIds(pageId: Long): Seq[Option[String]] =
    VoteJdbc.findAllBy(sqls.eq(VoteJdbc.defaultAlias.pageId, pageId)).map(_.monumentId)

  private def regionGallery(juror: Long, round: Long, region: String): Seq[Long] =
    SelectionQuery(userId = Some(juror), roundId = Some(round), regions = Set(region),
      order = Seq("s.page_id" -> 1)).list().map(_.image.pageId)

  "ImageJdbc.updateMonumentId" should {
    "update the image's vote rows in every round, and only its own" in {
      val (jurors, rounds, Seq(p1, p2)) = setUp()
      ImageJdbc.updateMonumentId(p1, "14-101-0001")

      (ImageJdbc.findById(p1).flatMap(_.monumentId) === Some("14-101-0001")) and
        (selectionMonumentIds(p1) === Seq.fill(4)(Some("14-101-0001"))) and
        (selectionMonumentIds(p2) === Seq.fill(4)(Some("07-101-0002"))) and
        // the region gallery and its count follow the new monument id
        (regionGallery(jurors.head, rounds.head, "14") === Seq(p1)) and
        (regionGallery(jurors.head, rounds.head, "07") === Seq(p2)) and
        (SelectionQuery(userId = Some(jurors.head), roundId = Some(rounds.head), regions = Set("14")).count() === 1)
    }
  }

  "ImageJdbc.update" should {
    "update the vote rows when the monument id changes" in {
      val (_, _, Seq(p1, p2)) = setUp()
      val changed = ImageJdbc.findById(p2).get.copy(monumentId = Some("26-101-0002"), width = 800)
      ImageJdbc.update(changed)
      (ImageJdbc.findById(p2).map(i => (i.monumentId, i.width)) === Some((Some("26-101-0002"), 800))) and
        (selectionMonumentIds(p2) === Seq.fill(4)(Some("26-101-0002"))) and
        (selectionMonumentIds(p1) === Seq.fill(4)(Some("07-101-0001")))
    }

    "clear the vote rows' copy when the image loses its monument id" in {
      val (_, _, Seq(p1, _)) = setUp()
      ImageJdbc.update(ImageJdbc.findById(p1).get.copy(monumentId = None))
      selectionMonumentIds(p1) === Seq.fill(4)(None)
    }
  }
}
