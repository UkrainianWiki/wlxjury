package db.scalikejdbc
package vote

import scalikejdbc.{DBSession, sqls}
import testkit.RollbackDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.Vote

import java.sql.SQLException
import java.time.ZonedDateTime

/** Votes through `selectionDao`, beside the other examples' and specs' votes: an example reads the votes of its own
  * files ([[Unique.pageIds]]), in `findAll()`'s order (its default ordering), by `findAllBy` its page ids, not `findAll()`
  * filtered: another spec of the fork may have committed a vote `findAll()` can't read, without a page id
  * (`RoundImageReadParitySpec`, `RoundListDbSpec`); `findAll()` itself on a fresh table: [[FindAllFreshTableSpec]].
  */
class SelectionSpec extends RollbackDbSpec {
  private val time: ZonedDateTime = TestDb.now

  private def sameTime(s: Seq[Vote]): Seq[Vote] = s.map(_.copy(createdAt = Some(time)))
  private def noIds(s: Seq[Vote]): Seq[Vote] = s.map(_.copy(id = None))
  // the vote times (V97, VoteVotedAtSpec checks them): here whether a row has one
  private def untimed(s: Seq[Vote]): Seq[Vote] = s.map(_.copy(votedAt = None))
  private def timed(s: Seq[Vote]): Seq[Boolean] = s.map(_.votedAt.isDefined)

  /** Every vote of these files, in `findAll()`'s order. */
  private def votesOf(pages: Long*)(implicit session: DBSession): Seq[Vote] =
    selectionDao.findAllBy(sqls.in(selectionDao.defaultAlias.pageId, pages))

  "votes" should {
    "insert selection" in AutoRollbackDb { implicit session =>
      val s = Vote(pageId = Unique.pageIds(1).head, juryId = 20, roundId = 0, rate = 30, id = Some(40))

      insertImagesFor(s.pageId)
      val created = TestData.insertVote(s.pageId, s.rate, s.juryId, s.roundId)
      val id = created.getId
      created === s.copy(id = Some(id))
      // read back, the rated vote has the time it was inserted at (create returns none)
      selectionDao.findById(id).map(_.copy(votedAt = None)) === Some(created)
      selectionDao.findById(id).flatMap(_.votedAt) must beSome
      untimed(votesOf(s.pageId)) === Seq(created)
    }

    "batch insert selections" in AutoRollbackDb { implicit session =>
      val Seq(p1, p2, p3) = Unique.pageIds(3)
      val s = sameTime(Seq(
        Vote(pageId = p1, juryId = 1, roundId = 0, rate = 10),
        Vote(pageId = p2, juryId = 2, roundId = 1, rate = 11),
        Vote(pageId = p3, juryId = 3, roundId = -1, rate = 12)
      ))

      insertImagesFor(s.map(_.pageId): _*)
      TestData.insertVotes(s)

      val selections = sameTime(votesOf(p1, p2, p3))
      val ids = selections.flatMap(_.id)
      ids.size === 3
      ids === ids.min.to(ids.min + 2).toList
      untimed(noIds(selections)) === s
      timed(selections) === Seq(true, true, true)
    }

    "reject a vote row whose image doesn't exist" in AutoRollbackDb { implicit session =>
      // no such file: a page id below those Unique gives, which no example inserts
      TestData.insertVote(pageId = 404, rate = 0, juryId = 10, roundId = 1) must throwA[SQLException].like {
        case e => e.getMessage must contain("vote_page_id_fk")
      }
    }

    "reject a duplicate selection for the same image, juror and round" in AutoRollbackDb { implicit session =>
      val pageId = Unique.pageIds(1).head
      insertImagesFor(pageId)
      TestData.insertVote(pageId = pageId, rate = 0, juryId = 10, roundId = 1)
      TestData.insertVote(pageId = pageId, rate = 1, juryId = 10, roundId = 1) must throwA[Exception]
    }

    "rate selections" in AutoRollbackDb { implicit session =>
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

      untimed(noIds(sameTime(votesOf(p1, p2)))) === s.head.copy(rate = 1) +: s.tail
      timed(votesOf(p1, p2)) === Seq(true, false, false, false, false)

      TestData.rateVote(pageId = p1, juryId = 10, roundId = 20, rate = -1)
      untimed(noIds(sameTime(votesOf(p1, p2)))) === s.head.copy(rate = -1) +: s.tail

      TestData.rateVote(pageId = p1, juryId = 10, roundId = 20, rate = 0)
      // cleared: no time again
      noIds(sameTime(votesOf(p1, p2))) === s
    }

    "persist and read back monumentId via create" in AutoRollbackDb { implicit session =>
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

    "persist None monumentId via create" in AutoRollbackDb { implicit session =>
      val pageId = Unique.pageIds(1).head
      insertImagesFor(pageId)
      val created = TestData.insertVote(
        pageId = pageId, rate = 0, juryId = 20L, roundId = 0L
      )
      val id = created.getId
      created.monumentId === None
      selectionDao.findById(id).map(_.monumentId) === Some(None)
    }

    "batchInsert preserves monumentId per row" in AutoRollbackDb { implicit session =>
      val Seq(p1, p2, p3) = Unique.pageIds(3)
      val selections = Seq(
        Vote(pageId = p1, juryId = 1L, roundId = 1L, rate = 1, monumentId = Some("13-001")),
        Vote(pageId = p2, juryId = 1L, roundId = 1L, rate = 0, monumentId = Some("07-101")),
        Vote(pageId = p3, juryId = 1L, roundId = 1L, rate = 1, monumentId = None)
      )
      insertImagesFor(selections.map(_.pageId): _*)
      TestData.insertVotes(selections)
      val all = votesOf(p1, p2, p3).sortBy(_.pageId)
      all.map(_.monumentId) === Seq(Some("13-001"), Some("07-101"), None)
    }
  }

}
