package db.scalikejdbc
package vote

import org.intracer.wmua.Vote
import testkit.CleanTablesEachExample
import testkit.RollbackDbSpec
import testkit.SerialGroup
import testkit.TestData
import testkit.Unique

import java.sql.SQLException
import java.time.ZonedDateTime

class SelectionSpec extends RollbackDbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "empties the tables before each example (CleanTablesEachExample)"

  override protected def cleanTablesReason: String =
    "selectionDao.findAll() is under test: the fresh table empty, then exactly the votes inserted, in their order"

  private val time: ZonedDateTime = TestDb.now

  private def sameTime(s: Seq[Vote]): Seq[Vote] = s.map(_.copy(createdAt = Some(time)))
  private def noIds(s: Seq[Vote]): Seq[Vote] = s.map(_.copy(id = None))
  // the vote times (V97, VoteVotedAtSpec checks them): here whether a row has one
  private def untimed(s: Seq[Vote]): Seq[Vote] = s.map(_.copy(votedAt = None))
  private def timed(s: Seq[Vote]): Seq[Boolean] = s.map(_.votedAt.isDefined)

  "fresh database" should {
    "be empty" in new AutoRollbackDb {
      selectionDao.findAll() === Nil
    }

    "insert selection" in new AutoRollbackDb {
      val s = Vote(pageId = Unique.pageIds(1).head, juryId = 20, roundId = 0, rate = 30, id = Some(40))

      insertImagesFor(s.pageId)
      val created = TestData.insertVote(s.pageId, s.rate, s.juryId, s.roundId)
      val id = created.getId
      created === s.copy(id = Some(id))
      // read back, the rated vote has the time it was inserted at (create returns none)
      selectionDao.findById(id).map(_.copy(votedAt = None)) === Some(created)
      selectionDao.findById(id).flatMap(_.votedAt) must beSome
      untimed(selectionDao.findAll()) === Seq(created)
    }

    "batch insert selections" in new AutoRollbackDb {
      val Seq(p1, p2, p3) = Unique.pageIds(3)
      val s = sameTime(Seq(
        Vote(pageId = p1, juryId = 1, roundId = 0, rate = 10),
        Vote(pageId = p2, juryId = 2, roundId = 1, rate = 11),
        Vote(pageId = p3, juryId = 3, roundId = -1, rate = 12)
      ))

      insertImagesFor(s.map(_.pageId): _*)
      TestData.insertVotes(s)

      val selections = sameTime(selectionDao.findAll())
      val ids = selections.flatMap(_.id)
      ids.size === 3
      ids === ids.min.to(ids.min + 2).toList
      untimed(noIds(selections)) === s
      timed(selections) === Seq(true, true, true)
    }

    "reject a vote row whose image doesn't exist" in new AutoRollbackDb {
      // no such file: a page id below those Unique gives, which no example inserts
      TestData.insertVote(pageId = 404, rate = 0, juryId = 10, roundId = 1) must throwA[SQLException].like {
        case e => e.getMessage must contain("vote_page_id_fk")
      }
    }

    "reject a duplicate selection for the same image, juror and round" in new AutoRollbackDb {
      val pageId = Unique.pageIds(1).head
      insertImagesFor(pageId)
      TestData.insertVote(pageId = pageId, rate = 0, juryId = 10, roundId = 1)
      TestData.insertVote(pageId = pageId, rate = 1, juryId = 10, roundId = 1) must throwA[Exception]
    }

    "rate selections" in new AutoRollbackDb {
      val Seq(p1, p2) = Unique.pageIds(2)
      val s = sameTime(Seq(
        Vote(pageId = p1, roundId = 20, juryId = 10),
        Vote(pageId = p1, roundId = 20, juryId = 11),
        Vote(pageId = p2, roundId = 20, juryId = 10),
        Vote(pageId = p2, roundId = 20, juryId = 11),
        Vote(pageId = p1, roundId = 21, juryId = 10)
      ))

      insertImagesFor(s.map(_.pageId): _*)
      TestData.insertVotes(s)

      TestData.rateVote(pageId = p1, juryId = 10, roundId = 20, rate = 1)

      untimed(noIds(sameTime(selectionDao.findAll()))) === s.head.copy(rate = 1) +: s.tail
      timed(selectionDao.findAll()) === Seq(true, false, false, false, false)

      TestData.rateVote(pageId = p1, juryId = 10, roundId = 20, rate = -1)
      untimed(noIds(sameTime(selectionDao.findAll()))) === s.head.copy(rate = -1) +: s.tail

      TestData.rateVote(pageId = p1, juryId = 10, roundId = 20, rate = 0)
      // cleared: no time again
      noIds(sameTime(selectionDao.findAll())) === s
    }

    "persist and read back monumentId via create" in new AutoRollbackDb {
      val pageId = Unique.pageIds(1).head
      insertImagesFor(pageId)
      val created = TestData.insertVote(
        pageId = pageId, rate = 1, juryId = 20L, roundId = 0L,
        monumentId = Some("13-220")
      )
      val id = created.getId
      created.monumentId === Some("13-220")
      selectionDao.findById(id).map(_.monumentId) === Some(Some("13-220"))
    }

    "persist None monumentId via create" in new AutoRollbackDb {
      val pageId = Unique.pageIds(1).head
      insertImagesFor(pageId)
      val created = TestData.insertVote(
        pageId = pageId, rate = 0, juryId = 20L, roundId = 0L
      )
      val id = created.getId
      created.monumentId === None
      selectionDao.findById(id).map(_.monumentId) === Some(None)
    }

    "batchInsert preserves monumentId per row" in new AutoRollbackDb {
      val Seq(p1, p2, p3) = Unique.pageIds(3)
      val selections = Seq(
        Vote(pageId = p1, juryId = 1L, roundId = 1L, rate = 1, monumentId = Some("13-001")),
        Vote(pageId = p2, juryId = 1L, roundId = 1L, rate = 0, monumentId = Some("07-101")),
        Vote(pageId = p3, juryId = 1L, roundId = 1L, rate = 1, monumentId = None)
      )
      insertImagesFor(selections.map(_.pageId): _*)
      TestData.insertVotes(selections)
      val all = selectionDao.findAll().sortBy(_.pageId)
      all.map(_.monumentId) === Seq(Some("13-001"), Some("07-101"), None)
    }
  }

}
