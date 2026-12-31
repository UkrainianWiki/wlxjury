package db.scalikejdbc
package round

import scalikejdbc.DBSession
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.ContestJury

/** Tests for Round.roundUserStat and Round.selectedImageCount.
  *
  *  Both methods read committed data, so each example:
  *    1. Makes a contest, rounds, jurors and files of its own (the ids the database assigns, page ids of
  *       [[Unique.pageIds]]), beside other examples' rows ([[testkit.ScopedDbSpec]]).
  *    2. Inserts fixture data on the spec's auto session (committed immediately).
  *    3. Calls the method under test on its own rounds.
  */
class RoundUserStatSpec extends ScopedDbSpec {

  // Helpers that commit data immediately so autoSession queries can see it

  /** The example's `count` files, inserted with page ids of their own ([[Unique.pageIds]], ascending): a vote row needs
    * its image (vote_page_id_fk).
    */
  private def withFiles[A](count: Int)(body: Seq[Long] => A): A = {
    val pageIds = Unique.pageIds(count)
    insertImagesFor(pageIds: _*)
    body(pageIds)
  }

  private def mkRound(contestId: Long): Round =
    Round(id = None, number = 1, name = Some("Round 1"), contestId = contestId,
      active = true, createdAt = TestDb.now)

  /** A contest with the id the database assigns, its source set. */
  private def mkContest()(implicit s: DBSession): ContestJury = {
    val c = TestData.insertContest("contest", 2026, "country")
    TestDb.setSource(c.getId, Some(s"source${c.getId}"))
    c
  }

  // ─── roundUserStat ────────────────────────────────────────────────────────

  "roundUserStat" should {

    "return empty for a round with no selections" in {
      withFiles(0) { _ =>
        val contest = mkContest()
        val round = TestData.insertRound(mkRound(contest.getId))
        Round.roundUserStat(round.getId) must_== Seq.empty
      }
    }

    "return one row per (juror, rate)" in {
      withFiles(3) { case Seq(p1, p2, p3) =>
        implicit val contest: ContestJury = mkContest()
        val round = TestData.insertRound(mkRound(contest.getId))
        val juror = createUsers("jury", 1).head

        // juror votes select(1) twice and reject(-1) once
        TestData.insertVote(pageId = p1, rate = 1, juryId = juror.getId, roundId = round.getId)
        TestData.insertVote(pageId = p2, rate = 1, juryId = juror.getId, roundId = round.getId)
        TestData.insertVote(pageId = p3, rate = -1, juryId = juror.getId, roundId = round.getId)

        val stat = Round.roundUserStat(round.getId).sortBy(r => (r.juror, r.rate))
        stat must_== Seq(
          Round.RoundStatRow(juror.getId, -1, 1),
          Round.RoundStatRow(juror.getId, 1, 2)
        )
      }
    }

    "return rows for all jurors in the round" in {
      withFiles(3) { case Seq(p1, p2, p3) =>
        implicit val contest: ContestJury = mkContest()
        val round = TestData.insertRound(mkRound(contest.getId))
        val jurors = createUsers("jury", 1, 2)
        val juror1 = jurors(0)
        val juror2 = jurors(1)

        TestData.insertVote(pageId = p1, rate = 1, juryId = juror1.getId, roundId = round.getId)
        TestData.insertVote(pageId = p2, rate = 1, juryId = juror2.getId, roundId = round.getId)
        TestData.insertVote(pageId = p3, rate = 1, juryId = juror2.getId, roundId = round.getId)

        val stat = Round.roundUserStat(round.getId).sortBy(r => (r.juror, r.rate))
        stat must_== Seq(
          Round.RoundStatRow(juror1.getId, 1, 1),
          Round.RoundStatRow(juror2.getId, 1, 2)
        )
      }
    }

    "not include selections from other rounds" in {
      withFiles(3) { case Seq(p1, p2, p3) =>
        implicit val contest: ContestJury = mkContest()
        val round1 = TestData.insertRound(mkRound(contest.getId))
        val round2 = TestData.insertRound(mkRound(contest.getId).copy(number = 2))
        val juror = createUsers("jury", 1).head

        TestData.insertVote(pageId = p1, rate = 1, juryId = juror.getId, roundId = round1.getId)
        TestData.insertVote(pageId = p2, rate = 1, juryId = juror.getId, roundId = round2.getId)
        TestData.insertVote(pageId = p3, rate = 1, juryId = juror.getId, roundId = round2.getId)

        val stat = Round.roundUserStat(round1.getId)
        stat must_== Seq(Round.RoundStatRow(juror.getId, 1, 1))
      }
    }
  }

  // ─── selectedImageCount ───────────────────────────────────────────────────

  "selectedImageCount" should {

    "be 0 for a round with no selections" in {
      withFiles(0) { _ =>
        val contest = mkContest()
        val round = TestData.insertRound(mkRound(contest.getId))
        Round.selectedImageCount(round.getId) must_== 0
      }
    }

    "count distinct images selected by at least one juror, in this round only" in {
      withFiles(5) { case Seq(p1, p2, p3, p4, p5) =>
        implicit val contest: ContestJury = mkContest()
        val round = TestData.insertRound(mkRound(contest.getId))
        val other = TestData.insertRound(mkRound(contest.getId).copy(number = 2))
        val jurors = createUsers("jury", 1, 2)

        TestData.insertVote(pageId = p1, rate = 1, juryId = jurors(0).getId, roundId = round.getId)
        TestData.insertVote(pageId = p1, rate = 1, juryId = jurors(1).getId, roundId = round.getId)
        TestData.insertVote(pageId = p2, rate = 1, juryId = jurors(0).getId, roundId = round.getId)
        TestData.insertVote(pageId = p2, rate = -1, juryId = jurors(1).getId, roundId = round.getId)
        TestData.insertVote(pageId = p3, rate = -1, juryId = jurors(0).getId, roundId = round.getId)
        TestData.insertVote(pageId = p4, rate = 0, juryId = jurors(1).getId, roundId = round.getId)
        TestData.insertVote(pageId = p5, rate = 1, juryId = jurors(0).getId, roundId = other.getId)

        Round.selectedImageCount(round.getId) must_== 2
      }
    }
  }
}
