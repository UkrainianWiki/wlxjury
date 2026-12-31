package db.scalikejdbc
package round
package files

import db.scalikejdbc.RoundCounts.{Counts, RecountStep}
import scalikejdbc._
import services.counts.RoundCountsRecompute
import services.distribution.RoundDistributionHandler
import testkit.CleanTablesEachExample
import testkit.TestData
import testkit.Unique
import testkit.{DbSpec, SerialGroup}
import ua.org.wikimedia.wlx.jury.{ContestJury, CriteriaRate, Image, Vote}

import java.time.ZonedDateTime
import scala.concurrent.duration.{Duration, DurationInt}

/** round_image's counts (V89, P2a; docs/plans/2026-11-02-round-images-two-step.md §16): the
  * marks a juror's vote and a bulk writer leave, and the background recompute that brings the
  * counts in line with the votes (invariant 5), its windows and its generation logic.
  */
class RoundCountsSpec extends DbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "swaps the JVM's default pool"

  override protected def cleanTablesReason: String =
    "the recount takes every dirty round of the database: its summary (rounds recounted, skipped) and roundsToRecount() count them all"

  /** Two files per window: a round of a few files takes several. */
  private def recompute = new RoundCountsRecompute(RoundCountsRecompute.Settings(background = false, window = 2))

  private def images(ids: Long*): Seq[Image] = {
    val imgs = ids.map(i => Image(i, s"File:Image$i.jpg", None, None, 640, 480, Some(s"07-101-000$i")))
    TestData.insertImages(imgs)
    imgs
  }

  /** `n` new page ids, ascending, as file 1..n of an example. */
  private def files(n: Int): Int => Long = {
    val ids = Unique.pageIds(n)
    i => ids(i - 1)
  }

  private def entries(roundId: Long): Seq[Long] =
    sql"SELECT page_id FROM round_image_dirty WHERE round_id = $roundId ORDER BY page_id"
      .map(_.long(1)).list()

  private def gen(roundId: Long): (Long, Long) = RoundCounts.state(roundId).map(s => s.gen -> s.genDone).get

  private def counts(roundId: Long, pageId: Long): Counts = RoundCounts.of(roundId, pageId).get

  /** Jurors with new emails (email<i>): unique in the database across the rounds of a test. */
  private var lastJuror = 0
  private def newJurors(n: Int)(implicit contest: ContestJury): Seq[User] = {
    val ids = (lastJuror + 1) to (lastJuror + n)
    lastJuror += n
    createUsers("jury", ids: _*)
  }

  /** A round with `jurors` jurors' votes (`rates(page)(juror)`) on the files. */
  private def round(rates: Map[Long, Seq[Int]], ratesOf: Rates = Round.binaryRound, criteria: Seq[Long] = Nil,
      halfStar: Boolean = false)(implicit contest: ContestJury): (Long, Seq[User]) = {
    val jurorCount = rates.values.map(_.size).max
    val jurors = newJurors(jurorCount)
    val r = TestData.insertRound(Round(None, 1, None, contest.getId, rates = ratesOf, active = true,
      criterionIds = criteria, halfStar = halfStar))
      .getId
    images(rates.keys.toSeq.sorted: _*)
    TestData.insertVotes(rates.toSeq.flatMap { case (p, rs) =>
      rs.zip(jurors).map { case (rate, j) => Vote(p, j.getId, r, rate) }
    })
    (r, jurors)
  }

  "a new round" should {
    "be dirty until its first recount (V89's defaults)" in {
      implicit val contest: ContestJury = newContest()
      val r = TestData.insertRound(Round(None, 1, None, contest.getId)).getId
      (gen(r) === (1L -> 0L)) and (RoundCounts.roundsToRecount() === Seq(r)) and (RoundCounts.isClean(r) must beFalse)
    }
  }

  "a juror's vote" should {
    "mark its file, not the round, when its rate changes" in {
      implicit val contest: ContestJury = newContest()
      val f = files(2)
      val (r, Seq(j1, j2)) = round(Map(f(1) -> Seq(0, 0), f(2) -> Seq(0, 0)))
      recompute.untilClean()
      val before = gen(r)
      (TestData.rateVote(f(1), j1.getId, r, 1) === 1) and (entries(r) === Seq(f(1))) and (gen(r) === before) and
        // the same rate again changes no count: no mark (the entry above cleared first)
        { recompute.untilClean(); entries(r) must beEmpty } and
        (TestData.rateVote(f(1), j1.getId, r, 1) === 1) and (entries(r) must beEmpty) and
        // a second juror's vote on the file: one entry
        (TestData.rateVote(f(2), j1.getId, r, -1) === 1) and (TestData.rateVote(f(2), j2.getId, r, 1) === 1) and
        (entries(r) === Seq(f(2))) and (gen(r) === before)
    }

    "mark nothing when it is refused (a juror stopped on the round, a file not assigned)" in {
      implicit val contest: ContestJury = newContest()
      val f = files(1)
      val (r, Seq(j1)) = round(Map(f(1) -> Seq(0)))
      recompute.untilClean()
      sql"INSERT INTO round_user (round_id, user_id, role, active) VALUES ($r, ${j1.getId}, 'jury', 0)".update()
      // 404: a file not in the round (below the test database's ids)
      (TestData.rateVote(f(1), j1.getId, r, 1) === 0) and (TestData.rateVote(404L, j1.getId, r, 1) === 0) and
        (entries(r) must beEmpty)
    }

    "of a criterion mark its file only once the vote's rate changes (all its criteria rated, U5)" in {
      implicit val contest: ContestJury = newContest()
      val f = files(1)
      val (r, Seq(j1)) = round(Map(f(1) -> Seq(0)), ratesOf = Round.ratesById(10), criteria = Seq(1L, 2L))
      recompute.untilClean()
      val vote = VoteJdbc.findBy(f(1), j1.getId, r).get.getId
      (CriteriaRate.updateRate(vote, 1L, 4) must beTrue) and (entries(r) must beEmpty) and
        (CriteriaRate.updateRate(vote, 2L, 6) must beTrue) and (entries(r) === Seq(f(1))) and {
          recompute.untilClean()
          counts(r, f(1)) === Counts(1, 1, 1, 0, 10)
        } and
        // back to partly rated: rate 0, unrated again
        (CriteriaRate.updateRate(vote, 2L, 0) must beTrue) and (entries(r) === Seq(f(1))) and {
          recompute.untilClean()
          (counts(r, f(1)) === Counts(1, 0, 0, 0, 0)) and (RoundImageInvariants.violations(r) must beEmpty)
        }
    }
  }

  "the recount of one round" should {
    "do that round's work only, every other round's recount and marked files left as they were" in {
      implicit val contest: ContestJury = newContest()
      val (f, g) = (files(1), files(1))
      val (r1, Seq(j1)) = round(Map(f(1) -> Seq(0)))
      val (r2, Seq(j2)) = round(Map(g(1) -> Seq(0)))
      // both new: a full recount due on each
      val first = recompute.untilClean(r1)
      val fullLeft = (RoundCounts.isClean(r1) must beTrue) and (first.roundsRecounted === 1) and
        (RoundCounts.roundsToRecount() === Seq(r2))
      recompute.runOnce(r2)
      // both recounted: a juror's vote marks a file in each
      TestData.rateVote(f(1), j1.getId, r1, 1)
      TestData.rateVote(g(1), j2.getId, r2, 1)
      recompute.untilClean(r2)
      fullLeft and (RoundCounts.isClean(r2) must beTrue) and (entries(r2) must beEmpty) and
        (counts(r2, g(1)) === Counts(1, 1, 1, 0, 1)) and (entries(r1) === Seq(f(1))) and
        (RoundCounts.isClean(r1) must beFalse)
    }
  }

  "a bulk writer" should {
    "bump its round's generation in its own transaction, the round's created_at kept" in {
      implicit val contest: ContestJury = newContest()
      val f = files(2)
      val created = ZonedDateTime.now.minusDays(3).withNano(0)
      val jurors = newJurors(2)
      val r1 = TestData.insertRound(Round(None, 1, None, contest.getId, createdAt = created)).getId
      val r2 = TestData.insertRound(Round(None, 2, None, contest.getId, createdAt = created)).getId
      images(f(1), f(2))
      def createdAt(r: Long) = sql"SELECT created_at FROM round WHERE id = $r"
        .map(_.timestamp(1).toInstant).single().get
      val at = createdAt(r1)
      TestData.insertVotes(Seq(f(1), f(2)).flatMap(p => jurors.map(j => Vote(p, j.getId, r1, 0))))
      val afterInsert = gen(r1)._1
      TestVoteWrites.removeImage(f(2), r1)
      val afterRemove = gen(r1)._1
      TestVoteWrites.setRound(f(1), r1, r2)
      (afterInsert === 2L) and (afterRemove === 3L) and (gen(r1)._1 === 4L) and (gen(r2)._1 === 2L) and
        (createdAt(r1) === at) and (createdAt(r2) === at) and (entries(r1) must beEmpty)
    }

    "be refused the bump without its round lock" in {
      implicit val contest: ContestJury = newContest()
      val r = TestData.insertRound(Round(None, 1, None, contest.getId)).getId
      DB.localTx(implicit s => RoundCounts.markRounds(Seq(r))) must throwA[IllegalStateException]
    }
  }

  "the recompute" should {
    "give every row its votes' counts (invariant 5): binary, rated, half stars, criteria, files aside" in {
      implicit val contest: ContestJury = newContest()
      val f = files(32)
      val (binary, _) =
        round(Map(f(1) -> Seq(1, 1, -1), f(2) -> Seq(-1, 0, 0), f(3) -> Seq(0, 0, 0), f(4) -> Seq(1, 0, 1),
          f(5) -> Seq(-1, -1, -1)))
      val (rated, _) =
        round(Map(f(11) -> Seq(5, 3, 0), f(12) -> Seq(1, 0, 0), f(13) -> Seq(0, 0, 0)), ratesOf = Round.ratesById(5))
      val (half, _) =
        round(Map(f(21) -> Seq(7, 10, 0), f(22) -> Seq(1, 1, 3)), ratesOf = Round.ratesById(10), halfStar = true)
      val (criteria, _) =
        round(Map(f(31) -> Seq(9, 0), f(32) -> Seq(0, 0)), ratesOf = Round.ratesById(10), criteria = Seq(1L, 2L))
      // a file deleted on Commons in the binary round: its votes aside, its row `deleted`
      DB.localTx { implicit s =>
        sql"UPDATE images SET deleted_at = NOW() WHERE page_id = ${f(5)}".update()
        RoundWrites.lock(Seq(binary))
        ImageJdbc.archiveVotes(Seq(f(5)), Set(binary))
      }
      val summary = recompute.untilClean()
      forall(Seq(binary, rated, half, criteria)) { r =>
        (RoundCounts.isClean(r) must beTrue) and (RoundCounts.drift(r) must beEmpty) and
          (RoundImageInvariants.violations(r) must beEmpty)
      } and (summary.roundsRecounted === 4) and (summary.windows must be_>(4)) and
        (counts(binary, f(1)) === Counts(3, 3, 2, 1, 1)) and (counts(binary, f(2)) === Counts(3, 1, 0, 1, -1)) and
        (counts(binary, f(3)) === Counts(3, 0, 0, 0, 0)) and (counts(binary, f(4)) === Counts(3, 2, 2, 0, 2)) and
        (RoundImageJdbc.find(binary, f(5)).map(_.status) === Some("deleted")) and (counts(binary,
          f(5)) === Counts.Zero) and
        (counts(rated, f(11)) === Counts(3, 2, 2, 0, 8)) and (counts(rated, f(13)) === Counts(3, 0, 0, 0, 0)) and
        (counts(half, f(21)) === Counts(3, 2, 2, 0, 17)) and (counts(half, f(22)) === Counts(3, 3, 3, 0, 5)) and
        (counts(criteria, f(31)) === Counts(2, 1, 1, 0, 9)) and (RoundCounts.roundsToRecount() must beEmpty)
    }

    "report a count changed by hand once the round is clean (invariant 5), and repair it at the next recount" in {
      implicit val contest: ContestJury = newContest()
      val f = files(2)
      val (r, _) = round(Map(f(1) -> Seq(1, 0), f(2) -> Seq(0, 0)))
      recompute.untilClean()
      sql"UPDATE round_image SET assigned = 9 WHERE round_id = $r AND page_id = ${f(2)}".update()
      val reported = RoundImageInvariants.violations(r)
      DB.localTx { implicit s => RoundWrites.lock(Seq(r)); RoundCounts.markRounds(Seq(r)) }
      val whileDirty = RoundImageInvariants.violations(r)
      recompute.untilClean()
      (reported === Seq(RoundImageInvariants.Violation(5, r, f(2)))) and (whileDirty must beEmpty) and
        (counts(r, f(2)) === Counts(2, 0, 0, 0, 0)) and (RoundImageInvariants.violations(r) must beEmpty)
    }

    "leave the round dirty when a bulk write lands between two windows of its recount, and recount it again" in {
      implicit val contest: ContestJury = newContest()
      val f = files(4)
      val (r, _) = round(Map(f(1) -> Seq(1, 0), f(2) -> Seq(0, 0), f(3) -> Seq(0, 1), f(4) -> Seq(0, 0)))
      val key = RoundDistributionHandler.dedupeKey(r)
      val first = WriteTx.write(implicit s => RoundCounts.roundWindow(r, None, None, key, limit = 2))
      val RecountStep.Ran(w1, from) = first: @unchecked
      // a third juror's vote inserted on file 1, already counted, and on file 4, not yet
      val j3 = newJurors(1).head
      TestData.insertVotes(Seq(Vote(f(1), j3.getId, r, 1), Vote(f(4), j3.getId, r, -1)))
      var step = WriteTx.write(implicit s => RoundCounts.roundWindow(r, Some(from), w1.next, key, limit = 2))
      while (step.isInstanceOf[RecountStep.Ran] && step.asInstanceOf[RecountStep.Ran].window.next.isDefined) {
        val RecountStep.Ran(w, g) = step: @unchecked
        step = WriteTx.write(implicit s => RoundCounts.roundWindow(r, Some(g), w.next, key, limit = 2))
      }
      val afterPass = gen(r)
      val staleFile1 = counts(r, f(1))
      val file4 = counts(r, f(4))
      recompute.untilClean()
      // the insert of round() bumped the generation to 2; the third juror's to 3
      (from === 2L) and (w1.next === Some(f(2))) and (afterPass === (3L -> 2L)) and
        (RoundCounts.isClean(r) must beTrue) and
        // file 1 was counted before the insert; file 4 after it
        (staleFile1 === Counts(2, 1, 1, 0, 1)) and (file4 === Counts(3, 1, 0, 1, -1)) and
        (counts(r, f(1)) === Counts(3, 2, 2, 0, 2)) and (RoundCounts.drift(r) must beEmpty)
    }

    "not lose a vote cast between two windows of a recount: its file stays marked" in {
      implicit val contest: ContestJury = newContest()
      val f = files(3)
      val (r, Seq(j1, _)) = round(Map(f(1) -> Seq(0, 0), f(2) -> Seq(0, 0), f(3) -> Seq(0, 0)))
      val key = RoundDistributionHandler.dedupeKey(r)
      val RecountStep.Ran(w1, from) =
        WriteTx.write(implicit s => RoundCounts.roundWindow(r, None, None, key, limit = 2)): @unchecked
      TestData.rateVote(f(1), j1.getId, r, 1) === 1
      val RecountStep.Ran(w2, _) =
        WriteTx.write(implicit s => RoundCounts.roundWindow(r, Some(from), w1.next, key, limit = 2)): @unchecked
      val afterPass = (counts(r, f(1)), entries(r), RoundCounts.isClean(r))
      recompute.untilClean()
      (w2.next must beNone) and (afterPass === ((Counts(2, 0, 0, 0, 0), Seq(f(1)), false))) and
        (counts(r, f(1)) === Counts(2, 1, 1, 0, 1)) and (entries(r) must beEmpty) and (RoundCounts.isClean(
          r) must beTrue)
    }

    "wait for a round being distributed, keeping the files marked by votes for its end" in {
      implicit val contest: ContestJury = newContest()
      val f = files(2)
      val (r, Seq(j1)) = round(Map(f(1) -> Seq(0), f(2) -> Seq(0)))
      sql"UPDATE round SET distributing = 1 WHERE id = $r".update()
      TestData.rateVote(f(1), j1.getId, r, 1)
      val summary = recompute.untilClean()
      val whileDistributing = (gen(r), counts(r, f(1)), counts(r, f(2)), entries(r))
      sql"UPDATE round SET distributing = 0 WHERE id = $r".update()
      recompute.untilClean()
      (summary.skipped === 2) and (whileDistributing === ((2L -> 0L, Counts.Zero, Counts.Zero, Seq(f(1))))) and
        (counts(r, f(2)) === Counts(1, 0, 0, 0, 0)) and (RoundCounts.isClean(r) must beTrue)
    }

    "drop the entries of a round that no longer exists, and recount an empty round" in {
      implicit val contest: ContestJury = newContest()
      val f = files(2)
      val empty = TestData.insertRound(Round(None, 1, None, contest.getId)).getId
      // round 999: no such round (below the test database's ids)
      sql"INSERT INTO round_image_dirty (round_id, page_id) VALUES (999, ${f(1)}), (999, ${f(2)})".update()
      recompute.untilClean()
      (entries(999L) must beEmpty) and (RoundCounts.isClean(empty) must beTrue) and (gen(empty) === (1L -> 1L))
    }

    "take its budget: a tick stops between windows, the next goes on from there" in {
      implicit val contest: ContestJury = newContest()
      val f = files(9)
      val (r, _) = round((1 to 9).map(f(_) -> Seq(1)).toMap)
      val slow = new RoundCountsRecompute(RoundCountsRecompute.Settings(background = false, window = 2,
        budget = Duration.Zero))
      val firstTick = slow.runOnce()
      val dirtyAfterFirst = RoundCounts.isClean(r)
      var ticks = 1
      while (!RoundCounts.isClean(r) && ticks < 20) { slow.runOnce(); ticks += 1 }
      // a zero budget still starts nothing: every tick runs no window
      (firstTick.windows === 0) and (dirtyAfterFirst must beFalse) and
        (new RoundCountsRecompute(RoundCountsRecompute.Settings(background = false, window = 2,
          budget = DurationInt(1).minute))
          .runOnce().roundsRecounted === 1) and
        (RoundCounts.drift(r) must beEmpty)
    }

    "refuse to run on a connection that isn't READ COMMITTED, writing nothing and keeping the marks" in {
      implicit val contest: ContestJury = newContest()
      val f = files(1)
      val (r, Seq(j1)) = round(Map(f(1) -> Seq(0)))
      recompute.untilClean()
      TestData.rateVote(f(1), j1.getId, r, 1)
      DB.localTx { implicit s => RoundWrites.lock(Seq(r)); RoundCounts.markRounds(Seq(r)) }
      // the pool at REPEATABLE READ, as a misconfigured production pool would be
      ConnectionPool.singleton(HikariTestPool(SharedTestDb.jdbcUrl, SharedTestDb.username, SharedTestDb.password,
        name = "counts-repeatable-read", minimumIdle = 1, maximumPoolSize = 4,
        isolation = Some("TRANSACTION_REPEATABLE_READ"), refuseNested = true))
      val refused = try recompute.untilClean()
      finally SharedTestDb.reregisterDefault()
      val kept = (entries(r), gen(r), counts(r, f(1)))
      val fixed = recompute.untilClean()
      (refused.refusedIsolation === Some("REPEATABLE-READ")) and (refused.windows === 0) and
        (kept === ((Seq(f(1)), 3L -> 2L, Counts(1, 0, 0, 0, 0)))) and (fixed.refusedIsolation must beNone) and
        (counts(r, f(1)) === Counts(1, 1, 1, 0, 1)) and (RoundCounts.isClean(r) must beTrue)
    }
  }
}
