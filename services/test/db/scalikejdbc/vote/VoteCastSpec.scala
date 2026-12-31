package db.scalikejdbc
package vote

import scalikejdbc._
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

/** [[VoteJdbc.castIn]]: a cast vote is a rate other than 0, or a criterion's mark (a criteria rate above 0) on a vote
  * whose own rate is 0, in `vote` or aside in `vote_aside`; the rows of rate 0 a distribution adds, and a mark cleared
  * back to 0, are not (docs/plans/2026-12-01-rating-lock-new-rounds.md, Q2 (b)). The rating's rule reads it
  * (`services.RoundService.ratingChangeRefusal`).
  *
  * Service-level: the vote writes open their own transactions, so the examples commit, each on its own rows
  * (testing practices §2.1a).
  */
class VoteCastSpec extends ScopedDbSpec {

  private case class Fixture(contest: ContestJury, juror: User, criteria: Seq[Long], pageId: Long)

  private def fixture(): Fixture = {
    val contest = TestData.insertContest("WLM", 2026, "Ukraine")
    val juror =
      TestData.createAccount(
        User("Juror", Unique.email("juror", "example.org"), None, Set("jury"), contestId = contest.id))
    val images = Unique.pageIds(3).map(id => Image(id, s"File:Image$id.jpg", None, None, 640, 480, None))
    TestData.insertImages(images)
    Fixture(contest, juror, CriterionJdbc.all().take(2).map(_.id), images.head.pageId)
  }

  /** A round with one vote row of `rate`; `criteria`: a rated round with two criteria. Its number is one no other
    * call has ([[Unique.next]]): the examples run at once, so no counter of the spec's.
    */
  private def round(f: Fixture, rate: Int, criteria: Boolean = false): Round = {
    val r = TestData.insertRound(
      Round(None, Unique.next(), contestId = f.contest.getId, rates = Round.ratesById(5), active = true))
    if (criteria) DB.localTx { implicit s => RoundCriterion.insert(r.getId, f.criteria) }
    TestData.insertVote(f.pageId, rate, f.juror.getId, r.getId)
    r
  }

  private def voteId(r: Round): Long =
    sql"SELECT id FROM vote WHERE round_id = ${r.getId}".map(_.long(1)).single().get

  /** A mark of the round's first criterion on its vote, of `rate`. */
  private def mark(f: Fixture, r: Round, rate: Int): Round = {
    sql"INSERT INTO criteria_rate (vote_id, criterion_id, rate) VALUES (${voteId(r)}, ${f.criteria.head}, $rate)".update(): Unit
    r
  }

  /** Its vote moved aside, as a file deleted on Commons moves its votes (with its id). */
  private def aside(r: Round): Round = {
    val id = voteId(r)
    DB.localTx { implicit s =>
      sql"INSERT INTO vote_aside SELECT * FROM vote WHERE id = $id".update()
      sql"DELETE FROM vote WHERE id = $id".update(): Unit
    }
    r
  }

  private def cast(r: Round, criteria: Boolean): Boolean = VoteJdbc.castIn(r.getId, criteria)(AutoSession)

  "castIn" should {

    "count a rate other than 0, not a row of rate 0, in vote" in {
      val f = fixture()
      (cast(round(f, 0), criteria = false) must beFalse) and
        (cast(round(f, 3), criteria = false) must beTrue) and
        (cast(round(f, -1), criteria = false) must beTrue)
    }

    "count a criterion's mark on a vote of rate 0 in a round with criteria, not a mark cleared to 0" in {
      val f = fixture()
      val marked = mark(f, round(f, 0, criteria = true), 3)
      val cleared = mark(f, round(f, 0, criteria = true), 0)
      (cast(marked, criteria = true) must beTrue) and
        // read as a round without criteria: no marks read
        (cast(marked, criteria = false) must beFalse) and
        (cast(cleared, criteria = true) must beFalse)
    }

    "count the same aside, in vote_aside: a rate other than 0, or a mark on a vote of rate 0" in {
      val f = fixture()
      (cast(aside(round(f, 2)), criteria = false) must beTrue) and
        (cast(aside(round(f, 0)), criteria = false) must beFalse) and
        (cast(aside(mark(f, round(f, 0, criteria = true), 4)), criteria = true) must beTrue) and
        (cast(aside(mark(f, round(f, 0, criteria = true), 0)), criteria = true) must beFalse)
    }

    "be none for a round with no vote row" in {
      val f = fixture()
      val empty = TestData.insertRound(Round(None, Unique.next(), contestId = f.contest.getId, active = true))
      cast(empty, criteria = true) must beFalse
    }
  }
}
