package db.scalikejdbc
package vote

import org.intracer.wmua.{ContestJury, Image}
import scalikejdbc._
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique

import java.sql.SQLException

/** The vote table's own guards, which the writers rely on: a vote row is of an image that exists
  * and goes with it (V58's foreign key, ON DELETE CASCADE), and `vote_aside` has `vote`'s columns
  * in `vote`'s order, since a move aside copies the rows by `SELECT s.*` ([[ImageJdbc]]).
  */
class VoteTableSpec extends ScopedDbSpec {

  "the vote table" should {

    "delete an image's vote rows with the image" in {
      implicit val contest: ContestJury = newContest()
      val juror = createUsers("jury", 1).head
      val Seq(r1, r2) = (1 to 2).map(n => TestData.insertRound(Round(None, n, None, contest.getId)).getId)
      val Seq(p1, p2) = Unique.pageIds(2)
      TestData.insertImages(Seq(p1, p2).map(id => Image(id, s"File:$id.jpg", None, None, 1, 1, None)))
      Seq(p1, p2).foreach(p => TestData.insertVote(p, rate = 0, juryId = juror.getId, roundId = r1))
      Seq(p1, p2).foreach(p => TestData.insertVote(p, rate = 1, juryId = juror.getId, roundId = r2))

      sql"DELETE FROM images WHERE page_id = $p1".execute.apply()

      // the juror's votes: other examples' rows stay (testing practices §2.1a)
      VoteJdbc.findAllBy(sqls.eq(VoteJdbc.defaultAlias.juryId, juror.getId)).map(_.pageId).toSet === Set(p2)
    }

    "refuse a vote row for an image that doesn't exist" in {
      // no such file: a page id below those Unique gives, which no example inserts
      (TestData.insertVote(404L, rate = 0, juryId = 1L, roundId = 1L) must throwA[SQLException]) and
        (VoteJdbc.findAllBy(sqls.eq(VoteJdbc.defaultAlias.pageId, 404L)) must beEmpty)
    }

    "have the same columns as vote_aside, in the same order" in {
      def columns(table: String): List[String] = sql"""SELECT COLUMN_NAME FROM information_schema.COLUMNS
              WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = $table ORDER BY ORDINAL_POSITION"""
        .map(_.string(1)).list()
      (columns("vote") must not(beEmpty)) and (columns("vote_aside") === columns("vote"))
    }
  }
}
