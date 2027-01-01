package db.scalikejdbc
package image

import db.scalikejdbc.rewrite.ImageDbNew.SelectionQuery
import org.scalawiki.wlx.dto.Monument
import scalikejdbc._
import testkit.ScopedRollbackDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{Image, Vote}

class RegionStatSpec extends ScopedRollbackDbSpec {

  private def image(pageId: Long, monumentId: String): Image =
    Image(pageId, s"File:Image$pageId.jpg", None, None, 640, 480, Some(monumentId))

  private def monument(id: String): Monument =
    new Monument(id = id, name = s"Monument $id", page = "Test")

  /** A monument id of the example's own in `region`, `<region>-<n>-0001` ([[Unique.next]]): the id is the monument
    * table's key, and an upsert of one another example holds waits for it.
    */
  private def inRegion(region: String): String = s"$region-${Unique.next()}-0001"

  private def insertImages(images: Seq[Image])(implicit session: DBSession): Unit =
    TestData.insertImages(images)

  private def insertMonuments(monuments: Seq[Monument])(implicit session: DBSession): Unit =
    TestData.insertMonuments(monuments)

  /** A round of a contest of its own: a vote adds its file to its round (round_image, V84) only if the round exists,
    * and the whole round's regions are read from those rows.
    */
  private def newRound()(implicit session: DBSession): Long =
    TestData.insertRound(Round(None, 1, None, newContest().getId)).getId

  /** The votes, in their rounds ([[newRound]]). */
  private def insertSelections(selections: Seq[Vote])(implicit session: DBSession): Unit =
    TestData.insertVotes(selections)

  private def selection(pageId: Long, userId: Long, roundId: Long, monumentId: Option[String]): Vote =
    Vote(pageId = pageId, juryId = userId, roundId = roundId, rate = 1, monumentId = monumentId)

  "byRegionStat" should {

    "return empty when no selections exist for the round" in AutoRollbackDb { implicit session =>
      // no such round: an id below the database's first, 1,000,000
      val regions = SelectionQuery(roundId = Some(999L)).byRegionStat()
      regions must_== Map.empty
    }

    "return one region code for images all from the same region" in AutoRollbackDb { implicit session =>
      val Seq(p1, p2, p3) = Unique.pageIds(3)
      val roundId = newRound()
      val Seq(userId) = newJurorIds(1)
      val imgs = Seq(
        image(p1, inRegion("07")),
        image(p2, inRegion("07")),
        image(p3, inRegion("07"))
      )
      insertMonuments(imgs.map(i => monument(i.monumentId.get)))
      insertImages(imgs)
      insertSelections(imgs.map(i => selection(i.pageId, userId, roundId, i.monumentId)))

      val result = SelectionQuery(roundId = Some(roundId)).byRegionStat()
      result.keys.toSeq.sorted must_== Seq("07")
    }

    "return two distinct region codes for images from different regions" in AutoRollbackDb { implicit session =>
      val Seq(p1, p2) = Unique.pageIds(2)
      val roundId = newRound()
      val Seq(userId) = newJurorIds(1)
      val imgs = Seq(
        image(p1, inRegion("07")),
        image(p2, inRegion("14"))
      )
      insertMonuments(imgs.map(i => monument(i.monumentId.get)))
      insertImages(imgs)
      insertSelections(imgs.map(i => selection(i.pageId, userId, roundId, i.monumentId)))

      val result = SelectionQuery(roundId = Some(roundId)).byRegionStat()
      result.keys.toSeq.sorted must_== Seq("07", "14")
    }

    "return the regions when the monument list was never loaded" in AutoRollbackDb { implicit session =>
      val Seq(p1, p2, p3) = Unique.pageIds(3)
      val roundId = newRound()
      val Seq(userId) = newJurorIds(1)
      val imgs = Seq(
        image(p1, inRegion("07")),
        image(p2, inRegion("14"))
      )
      // and an image without a monument id (a vote row needs its image)
      insertImages(imgs :+ image(p3, "").copy(monumentId = None))
      insertSelections(imgs.map(i => selection(i.pageId, userId, roundId, i.monumentId)) :+
        selection(p3, userId, roundId, None))

      val result = SelectionQuery(roundId = Some(roundId)).byRegionStat()
      result.keys.toSeq.sorted must_== Seq("07", "14")
    }

    "filter by userId — juror sees only their own regions" in AutoRollbackDb { implicit session =>
      val Seq(p1, p2) = Unique.pageIds(2)
      val roundId = newRound()
      val Seq(userId3, userId4) = newJurorIds(2)
      val imgRegion07 = image(p1, inRegion("07"))
      val imgRegion14 = image(p2, inRegion("14"))
      insertMonuments(Seq(imgRegion07, imgRegion14).map(i => monument(i.monumentId.get)))
      insertImages(Seq(imgRegion07, imgRegion14))
      insertSelections(Seq(
        selection(imgRegion07.pageId, userId3, roundId, imgRegion07.monumentId),
        selection(imgRegion14.pageId, userId4, roundId, imgRegion14.monumentId)
      ))

      val resultUser3 = SelectionQuery(userId = Some(userId3), roundId = Some(roundId)).byRegionStat()
      resultUser3.keys.toSeq must_== Seq("07")

      val resultUser4 = SelectionQuery(userId = Some(userId4), roundId = Some(roundId)).byRegionStat()
      resultUser4.keys.toSeq must_== Seq("14")
    }

    "not include regions from a different round" in AutoRollbackDb { implicit session =>
      val Seq(p1, p2) = Unique.pageIds(2)
      val round1 = newRound()
      val round2 = newRound()
      val Seq(userId) = newJurorIds(1)
      val imgRound1 = image(p1, inRegion("07"))
      val imgRound2 = image(p2, inRegion("14"))
      insertMonuments(Seq(imgRound1, imgRound2).map(i => monument(i.monumentId.get)))
      insertImages(Seq(imgRound1, imgRound2))
      insertSelections(Seq(
        selection(imgRound1.pageId, userId, round1, imgRound1.monumentId),
        selection(imgRound2.pageId, userId, round2, imgRound2.monumentId)
      ))

      val resultRound1 = SelectionQuery(roundId = Some(round1)).byRegionStat()
      resultRound1.keys.toSeq must_== Seq("07")

      val resultRound2 = SelectionQuery(roundId = Some(round2)).byRegionStat()
      resultRound2.keys.toSeq must_== Seq("14")
    }
  }
}
