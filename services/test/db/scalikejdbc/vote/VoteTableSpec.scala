package db.scalikejdbc
package vote

import scalikejdbc._
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

import java.sql.SQLException

/** The vote table's own guards, which the writers rely on: a vote row is of an image that exists
  * and goes with it (V58's foreign key, ON DELETE CASCADE), a rate is never NULL (V91: `0`, unrated,
  * by default), and `vote_aside` has `vote`'s columns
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

    "store a vote written without a rate as unrated, and refuse a NULL rate (NOT NULL in vote_aside too, V91)" in {
      implicit val contest: ContestJury = newContest()
      val juror = createUsers("jury", 1).head
      val r = TestData.insertRound(Round(None, 1, None, contest.getId)).getId
      val Seq(p) = Unique.pageIds(1)
      TestData.insertImages(Seq(Image(p, s"File:$p.jpg", None, None, 1, 1, None)))
      sql"INSERT INTO vote (page_id, jury_id, round_id) VALUES ($p, ${juror.getId}, $r)".update.apply()
      val rate = sql"SELECT rate FROM vote WHERE page_id = $p AND round_id = $r".map(_.intOpt(1)).list()
      val columns = sql"""SELECT TABLE_NAME, IS_NULLABLE, COLUMN_DEFAULT FROM information_schema.COLUMNS
              WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN ('vote', 'vote_aside') AND COLUMN_NAME = 'rate'
              ORDER BY TABLE_NAME""".map(rs => (rs.string(1), rs.string(2), rs.string(3))).list()
      val nullRate = sql"UPDATE vote SET rate = NULL WHERE page_id = $p AND round_id = $r".update.apply() must
        throwA[SQLException]
      // the probe vote goes again: written raw, it has no round_image row (testing practices §3.2)
      sql"DELETE FROM vote WHERE page_id = $p AND round_id = $r".update.apply()
      (rate === List(Some(0))) and nullRate and
        (columns === List(("vote", "NO", "0"), ("vote_aside", "NO", "0"))) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "have the same columns as vote_aside, in the same order" in {
      def columns(table: String): List[String] = sql"""SELECT COLUMN_NAME FROM information_schema.COLUMNS
              WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = $table ORDER BY ORDINAL_POSITION"""
        .map(_.string(1)).list()
      (columns("vote") must not(beEmpty)) and (columns("vote_aside") === columns("vote"))
    }
  }
}
