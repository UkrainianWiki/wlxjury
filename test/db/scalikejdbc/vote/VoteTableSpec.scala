package db.scalikejdbc
package vote

import org.intracer.wmua.{ContestJury, Image}
import scalikejdbc._
import testkit.DbSpec
import testkit.TestData

import java.sql.SQLException

/** The vote table's own guards, which the writers rely on: a vote row is of an image that exists
  * and goes with it (V58's foreign key, ON DELETE CASCADE), and `vote_aside` has `vote`'s columns
  * in `vote`'s order, since a move aside copies the rows by `SELECT s.*` ([[ImageJdbc]]).
  */
class VoteTableSpec extends DbSpec {

  "the vote table" should {

    "delete an image's vote rows with the image" in {
      implicit val contest: ContestJury = createContests(10).head
      val juror = createUsers("jury", 1).head
      TestData.insertImages(Seq(1L, 2L).map(id => Image(id, s"File:$id.jpg", None, None, 1, 1, None)))
      Seq(1L, 2L).foreach(p => TestData.insertVote(p, rate = 0, juryId = juror.getId, roundId = 1L))
      Seq(1L, 2L).foreach(p => TestData.insertVote(p, rate = 1, juryId = juror.getId, roundId = 2L))

      DB.autoCommit(implicit s => sql"DELETE FROM images WHERE page_id = 1".execute.apply())

      selectionDao.findAll().map(_.pageId).toSet === Set(2L)
    }

    "refuse a vote row for an image that doesn't exist" in {
      (TestData.insertVote(404L, rate = 0, juryId = 1L, roundId = 1L) must throwA[SQLException]) and
        (selectionDao.findAll() must beEmpty)
    }

    "have the same columns as vote_aside, in the same order" in {
      def columns(table: String): List[String] = DB.readOnly { implicit s =>
        sql"""SELECT COLUMN_NAME FROM information_schema.COLUMNS
              WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = $table ORDER BY ORDINAL_POSITION"""
          .map(_.string(1)).list()
      }
      (columns("vote") must not(beEmpty)) and (columns("vote_aside") === columns("vote"))
    }
  }
}
