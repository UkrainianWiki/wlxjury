package controllers
package gallery.votes

import db.scalikejdbc._
import db.scalikejdbc.rewrite.ImageDbNew.Limit
import org.intracer.wmua.{ContestJury, Image, Vote}
import scalikejdbc._
import testkit.TestData
import testkit.Unique
import testkit.{DbSpec, SerialGroup}

import java.time.{ZoneId, ZonedDateTime}

/** A juror's list by vote time ([[ListOrder.LatestVote]], [[ListOrder.OldestVote]], V97's `vote.voted_at`) on the
  * database: the timed votes by their time, the untimed ones (voted before V97) older than any timed one, the unrated
  * last, ties in file order; the same order on every page and in the large view's places; a new vote's move. The
  * gallery pages, through the router, are [[VoteTimeOrderSpec]]'s.
  */
class VoteTimeOrderDbSpec extends DbSpec with SerialGroup {
  override protected def serialReason: String =
    "empties the tables inside an example or a fixture"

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
      val expected = f.ps(1, 5, 8, 3, 4, 7, 2, 6)
      val l = list(f, ListOrder.LatestVote)
      (ids(l) === expected) and (paged(l) === expected) and
        (expected.map(l.position) === expected.indices.map(Some(_))) and
        (expected.flatMap(p => l.around(p).map(_.file.pageId)) === expected)
    }

    "be the oldest first: the untimed first, the unrated still last" in {
      val f = fixture(Round.ratesById(5), starRates)
      val expected = f.ps(4, 7, 3, 8, 1, 5, 2, 6)
      val l = list(f, ListOrder.OldestVote)
      (ids(l) === expected) and (paged(l) === expected) and
        (expected.map(l.position) === expected.indices.map(Some(_)))
    }

    "order a rated round's rated tab and a yes/no round's selected and rejected tabs the same way" in {
      val rated = fixture(Round.ratesById(5), starRates)
      val ratedTab = ids(list(rated, ListOrder.LatestVote, VoteFilter.Rated))
      SharedTestDb.truncateAll()
      val f = fixture(Round.binaryRound, binaryRates)
      (ratedTab === rated.ps(1, 5, 8, 3, 4, 7)) and
        (ids(list(f, ListOrder.LatestVote, VoteFilter.Rate(1))) === f.ps(1, 8, 3, 4)) and
        (ids(list(f, ListOrder.OldestVote, VoteFilter.Rate(1))) === f.ps(4, 3, 8, 1)) and
        (ids(list(f, ListOrder.LatestVote, VoteFilter.Rate(-1))) === f.ps(5, 7)) and
        (ids(list(f, ListOrder.OldestVote, VoteFilter.Rate(-1))) === f.ps(7, 5)) and
        // the unrated tab: file order whatever the order
        (ids(list(f, ListOrder.LatestVote, VoteFilter.Unrated)) === f.ps(2, 6)) and
        (ids(list(f, ListOrder.LatestVote)) === f.ps(1, 5, 8, 3, 4, 7, 2, 6))
    }

    "move a file voted on now to the top of the latest first" in {
      val f = fixture(Round.ratesById(5), starRates)
      val l = list(f, ListOrder.LatestVote)
      val before = l.position(f.p(7)).get
      TestData.rateVote(f.p(7), f.juror.getId, f.round.getId, 4)
      // the same rate again keeps its time and place
      TestData.rateVote(f.p(1), f.juror.getId, f.round.getId, 3)
      (ids(l).take(3) === f.ps(7, 1, 5)) and
        (l.voteMoved(f.p(7), before, 4) === Some(MovedVote(f.p(7), out = false, 4))) and
        (l.voteMoved(f.p(1), 1, 3) must beNone)
    }
  }
}

/** The juror's round and votes that [[VoteTimeOrderSpec]] and [[VoteTimeOrderDbSpec]] read. */
private[votes] object VoteTimeOrderFixture extends TestDb {
  case class Fixture(contest: ContestJury, juror: User, round: Round, pages: Seq[Long]) {

    /** The page id of file `n` (1-8), allocated per example ([[testkit.Unique.pageIds]]). */
    def p(n: Int): Long = pages(n - 1)

    /** The page ids of files `ns`, in that order. */
    def ps(ns: Int*): Seq[Long] = ns.map(p)
  }

  def time(seconds: Int) = Some(ZonedDateTime.of(2026, 11, 1, 10, 0, seconds, 250000000, ZoneId.systemDefault()))

  /** Files 1..8 in file order (monument ids ascending), the juror's votes:
    * 1 timed +5 s, 2 unrated, 3 timed +1 s, 4 untimed, 5 timed +5 s (a tie with 1), 6 unrated,
    * 7 untimed, 8 timed +3 s. `rate(i)` is file i's rate.
    */
  def fixture(rates: Rates, rate: Int => Int): Fixture = {
    val contest = TestData.insertContest("Wiki Loves Monuments", 2026, "Ukraine")
    val juror = TestData.createAccount(User("Juror", Unique.email("juror"), None, Set("jury"), contestId = contest.id))
    val round = TestData.insertRound(Round(None, 1, None, contest.getId, rates = rates, active = true))
    TestData.addRoundUsers(round, Seq(RoundUser(round.getId, juror.getId, "jury", active = true)))
    val images = Unique.pageIds(8).zip(1 to 8).map { case (id, i) =>
      Image(id, s"File:Image$i.jpg", None, None, 640, 480, Some(f"80-361-$i%04d"))
    }
    TestData.insertImages(images)
    val times = Map(1 -> time(5), 3 -> time(1), 5 -> time(5), 8 -> time(3))
    TestData.insertVotes(images.zip(1 to 8).map { case (image, i) =>
      Vote(image, juror, round, rate(i)).copy(votedAt = times.get(i).flatten)
    })
    def p(n: Int): Long = images(n - 1).pageId
    // the untimed votes: rated before V97
    DB.autoCommit { implicit s =>
      sql"UPDATE vote SET voted_at = NULL WHERE round_id = ${round.getId} AND page_id IN (${p(4)}, ${p(7)})".update()
    }
    Fixture(contest, juror, round, images.map(_.pageId))
  }

  val starRates: Int => Int = Map(1 -> 3, 2 -> 0, 3 -> 5, 4 -> 2, 5 -> 4, 6 -> 0, 7 -> 1, 8 -> 5)

  /** Yes: 1, 3, 4, 8; no: 5, 7; unrated: 2, 6. */
  val binaryRates: Int => Int = Map(1 -> 1, 2 -> 0, 3 -> 1, 4 -> 1, 5 -> -1, 6 -> 0, 7 -> -1, 8 -> 1)
}
