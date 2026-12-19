package controllers
package gallery.votes

import db.scalikejdbc._
import db.scalikejdbc.rewrite.ImageDbNew.Limit
import org.intracer.wmua.{ContestJury, Image, Vote}
import scalikejdbc._
import testkit.DbSpec
import testkit.TestData

import java.time.{ZoneId, ZonedDateTime}

/** A juror's list by vote time ([[ListOrder.LatestVote]], [[ListOrder.OldestVote]], V97's `vote.voted_at`) on the
  * database: the timed votes by their time, the untimed ones (voted before V97) older than any timed one, the unrated
  * last, ties in file order; the same order on every page and in the large view's places; a new vote's move. The
  * gallery pages, through the router, are [[VoteTimeOrderSpec]]'s.
  */
class VoteTimeOrderDbSpec extends DbSpec {

  import VoteTimeOrderFixture.{Fixture, binaryRates, fixture, starRates}

  private def list(f: Fixture, order: ListOrder, filter: VoteFilter = VoteFilter.All) =
    RoundList(f.round, f.juror.getId, filter = filter, order = order)

  private def ids(l: RoundList): Seq[Long] = l.query.list().map(_.pageId)

  /** The list read a page of 3 at a time, as the gallery's pager reads it. */
  private def paged(l: RoundList): Seq[Long] =
    (0 until 3).flatMap(p => l.query.copy(limit = Some(Limit(Some(3), Some(p * 3)))).list().map(_.pageId))

  "a juror's files by vote time" should {

    "be the latest first, the untimed after the timed, the unrated last, ties in file order" in {
      val f = fixture(Round.ratesById(5), starRates)
      val expected = Seq(1L, 5L, 8L, 3L, 4L, 7L, 2L, 6L)
      val l = list(f, ListOrder.LatestVote)
      (ids(l) === expected) and (paged(l) === expected) and
        (expected.map(l.position) === expected.indices.map(Some(_))) and
        (expected.flatMap(p => l.around(p).map(_.file.pageId)) === expected)
    }

    "be the oldest first: the untimed first, the unrated still last" in {
      val f = fixture(Round.ratesById(5), starRates)
      val expected = Seq(4L, 7L, 3L, 8L, 1L, 5L, 2L, 6L)
      val l = list(f, ListOrder.OldestVote)
      (ids(l) === expected) and (paged(l) === expected) and
        (expected.map(l.position) === expected.indices.map(Some(_)))
    }

    "order a rated round's rated tab and a yes/no round's selected and rejected tabs the same way" in {
      val rated = fixture(Round.ratesById(5), starRates)
      val ratedTab = ids(list(rated, ListOrder.LatestVote, VoteFilter.Rated))
      SharedTestDb.truncateAll()
      val f = fixture(Round.binaryRound, binaryRates)
      (ratedTab === Seq(1L, 5L, 8L, 3L, 4L, 7L)) and
        (ids(list(f, ListOrder.LatestVote, VoteFilter.Rate(1))) === Seq(1L, 8L, 3L, 4L)) and
        (ids(list(f, ListOrder.OldestVote, VoteFilter.Rate(1))) === Seq(4L, 3L, 8L, 1L)) and
        (ids(list(f, ListOrder.LatestVote, VoteFilter.Rate(-1))) === Seq(5L, 7L)) and
        (ids(list(f, ListOrder.OldestVote, VoteFilter.Rate(-1))) === Seq(7L, 5L)) and
        // the unrated tab: file order whatever the order
        (ids(list(f, ListOrder.LatestVote, VoteFilter.Unrated)) === Seq(2L, 6L)) and
        (ids(list(f, ListOrder.LatestVote)) === Seq(1L, 5L, 8L, 3L, 4L, 7L, 2L, 6L))
    }

    "move a file voted on now to the top of the latest first" in {
      val f = fixture(Round.ratesById(5), starRates)
      val l = list(f, ListOrder.LatestVote)
      val before = l.position(7L).get
      TestData.rateVote(7L, f.juror.getId, f.round.getId, 4)
      // the same rate again keeps its time and place
      TestData.rateVote(1L, f.juror.getId, f.round.getId, 3)
      (ids(l).take(3) === Seq(7L, 1L, 5L)) and
        (l.voteMoved(7L, before, 4) === Some(MovedVote(7L, out = false, 4))) and
        (l.voteMoved(1L, 1, 3) must beNone)
    }
  }
}

/** The juror's round and votes that [[VoteTimeOrderSpec]] and [[VoteTimeOrderDbSpec]] read. */
private[votes] object VoteTimeOrderFixture extends TestDb {
  case class Fixture(contest: ContestJury, juror: User, round: Round)

  def time(seconds: Int) = Some(ZonedDateTime.of(2026, 11, 1, 10, 0, seconds, 250000000, ZoneId.systemDefault()))

  /** Files 1..8 in file order (monument ids ascending), the juror's votes:
    * 1 timed +5 s, 2 unrated, 3 timed +1 s, 4 untimed, 5 timed +5 s (a tie with 1), 6 unrated,
    * 7 untimed, 8 timed +3 s. `rate(i)` is file i's rate.
    */
  def fixture(rates: Rates, rate: Int => Int): Fixture = {
    val contest = TestData.insertContest(None, "Wiki Loves Monuments", 2026, "Ukraine")
    val juror = TestData.createAccount(User("Juror", "juror@example.com", None, Set("jury"), contestId = contest.id))
    val round = TestData.insertRound(Round(None, 1, None, contest.getId, rates = rates, active = true))
    TestData.addRoundUsers(round, Seq(RoundUser(round.getId, juror.getId, "jury", active = true)))
    val images = (1 to 8).map(i => Image(i.toLong, s"File:Image$i.jpg", None, None, 640, 480, Some(f"80-361-$i%04d")))
    TestData.insertImages(images)
    val times = Map(1 -> time(5), 3 -> time(1), 5 -> time(5), 8 -> time(3))
    TestData.insertVotes(images.map(image =>
      Vote(image, juror, round, rate(image.pageId.toInt)).copy(votedAt = times.get(image.pageId.toInt).flatten)))
    // the untimed votes: rated before V97
    DB.autoCommit { implicit s =>
      sql"UPDATE vote SET voted_at = NULL WHERE round_id = ${round.getId} AND page_id IN (4, 7)".update()
    }
    Fixture(contest, juror, round)
  }

  val starRates: Int => Int = Map(1 -> 3, 2 -> 0, 3 -> 5, 4 -> 2, 5 -> 4, 6 -> 0, 7 -> 1, 8 -> 5)

  /** Yes: 1, 3, 4, 8; no: 5, 7; unrated: 2, 6. */
  val binaryRates: Int => Int = Map(1 -> 1, 2 -> 0, 3 -> 1, 4 -> 1, 5 -> -1, 6 -> 0, 7 -> -1, 8 -> 1)
}
