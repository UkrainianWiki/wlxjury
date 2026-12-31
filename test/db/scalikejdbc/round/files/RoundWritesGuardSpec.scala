package db.scalikejdbc
package round
package files

import scalikejdbc._
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

/** The round-first rule's run-time guard ([[RoundWrites]], W2 of
  * docs/plans/2026-11-03-write-path-simplification.md): a structural writer that hasn't
  * locked its rounds (or a file's rounds) first in its transaction fails before it writes, and
  * writes nothing; with the lock it runs.
  */
class RoundWritesGuardSpec extends ScopedDbSpec {

  /** A round, its juror, and two new page ids: the first an image with the juror's vote, the
    * second not yet in the images.
    */
  private def setUp(): (Long, Long, Long, Long) = {
    implicit val contest: ContestJury = newContest()
    val Seq(juror) = createUsers("jury", 1)
    val round = TestData.insertRound(Round(None, 1, None, contest.getId, active = true)).getId
    val Seq(p1, p2) = Unique.pageIds(2)
    TestData.insertImages(Seq(image(p1, "07-101-0001")))
    TestData.insertVote(p1, rate = 0, juryId = juror.getId, roundId = round)
    (round, juror.getId, p1, p2)
  }

  private def image(pageId: Long, monumentId: String) =
    Image(pageId, s"File:Image$pageId.jpg", None, None, 640, 480, Some(monumentId))

  private def contestOf(round: Long): Long = roundDao.findById(round).get.contestId

  private def votes(round: Long): Int = VoteJdbc.byRound(round).size

  "a vote delete" should {
    "fail without its round's lock, and delete nothing" in {
      val (round, _, p1, _) = setUp()
      (DB.localTx(implicit s => VoteJdbc.deleteVotes(sqls"v.round_id = $round")) must throwA[IllegalStateException](
        "without its round lock")) and (votes(round) === 1)
    }
    "fail with another round's lock only" in {
      val (round, _, p1, _) = setUp()
      val other = TestData.insertRound(Round(None, 2, None, contestOf(round), active = true)).getId
      DB.localTx { implicit s =>
        RoundWrites.lock(Seq(other))
        VoteJdbc.deleteVotes(sqls"v.round_id = $round")
      } must throwA[IllegalStateException]
    }
    "run with it" in {
      val (round, _, p1, _) = setUp()
      (DB.localTx { implicit s =>
        RoundWrites.lock(Seq(round)); VoteJdbc.deleteVotes(sqls"v.round_id = $round")
      } === 1) and
        (votes(round) === 0) and (RoundImageInvariants.violations(round) must beEmpty)
    }
    "not take a lock of an earlier transaction on the pool for this one's" in {
      val (round, _, p1, _) = setUp()
      DB.localTx(implicit s => RoundWrites.lock(Seq(round)))
      DB.localTx(implicit s => VoteJdbc.deleteVotes(sqls"v.round_id = $round")) must throwA[IllegalStateException]
    }
  }

  "an account join's move of a round" should {
    "fail without the round's lock, and move nothing" in {
      val (round, juror, p1, p2) = setUp()
      val kept = TestData.createAccount(
        User("Kept", Unique.email("kept.guard", "example.org"), None, Set("jury"), None, Some(contestOf(round)))).getId
      (DB.localTx(implicit s => AccountJoinJdbc.moveRound(round, kept, juror)) must throwA[IllegalStateException](
        "without its round lock")) and (VoteJdbc.byRound(round).map(_.juryId) === Seq(juror))
    }
    "run with it" in {
      val (round, juror, p1, p2) = setUp()
      val kept = TestData.createAccount(
        User("Kept", Unique.email("kept.guard", "example.org"), None, Set("jury"), None, Some(contestOf(round)))).getId
      (DB.localTx { implicit s => RoundWrites.lock(Seq(round)); AccountJoinJdbc.moveRound(round, kept, juror) }
        .map(_.votes) must beRight(1)) and (VoteJdbc.byRound(round).map(_.juryId) === Seq(kept)) and
        (RoundImageInvariants.violations(round) must beEmpty)
    }
  }

  "a monument id change" should {
    "fail without the file's rounds locked, and change nothing" in {
      val (round, _, p1, _) = setUp()
      (DB.localTx(implicit s => ImageJdbc.updateMonumentIdIn(p1, "46-101-0001")) must throwA[IllegalStateException](
        "without its round lock")) and (ImageJdbc.findById(p1).flatMap(_.monumentId) === Some("07-101-0001")) and
        (VoteJdbc.byRound(round).flatMap(_.monumentId) must beEmpty)
    }
    "run with them" in {
      val (round, _, p1, _) = setUp()
      DB.localTx { implicit s => RoundWrites.lockForFiles(Seq(p1)); ImageJdbc.updateMonumentIdIn(p1, "46-101-0001") }
      (VoteJdbc.byRound(round).flatMap(_.monumentId) === Seq("46-101-0001")) and
        (RoundImageInvariants.violations(round) must beEmpty)
    }
  }

  "round_image's sync and a move aside" should {
    "fail without the round's lock" in {
      val (round, _, p1, _) = setUp()
      (DB.localTx(implicit s => RoundImageJdbc.sync(round, Seq(p1))) must throwA[IllegalStateException]) and
        (DB.localTx(implicit s => ImageJdbc.archiveVotes(Seq(p1), Set(round))) must throwA[IllegalStateException]) and
        (votes(round) === 1)
    }
    "outside a transaction too" in {
      val (round, _, p1, _) = setUp()
      RoundImageJdbc.sync(round, Seq(p1))(AutoSession) must throwA[IllegalStateException]("outside a transaction")
    }
  }

  "an auto-commit session (DB.autoCommit)" should {
    "be refused by the round lock, and give a vote's insert a transaction of its own" in {
      val (round, juror, p1, p2) = setUp()
      TestData.insertImages(Seq(image(p2, "07-101-0002")))
      (DB.autoCommit(implicit s => RoundWrites.lock(Seq(round))) must throwA[IllegalStateException](
        "auto-commit")) and {
        DB.autoCommit(implicit s => TestData.insertVote(p2, rate = 0, juryId = juror, roundId = round))
        (votes(round) === 2) and (RoundImageJdbc.find(round, p2).map(_.status) === Some("in")) and
          (RoundImageInvariants.violations(round) must beEmpty)
      }
    }
    "not give a read-only session's vote insert a transaction elsewhere: it fails, writing nothing" in {
      val (round, juror, p1, p2) = setUp()
      TestData.insertImages(Seq(image(p2, "07-101-0002")))
      (DB.readOnly(implicit s => TestData.insertVote(p2, rate = 0, juryId = juror, roundId = round)) must
        throwA[Exception]) and (votes(round) === 1) and (RoundImageJdbc.find(round, p2) must beNone)
    }
    "not count a lock that ended with its statement for a structural write" in {
      val (round, _, p1, _) = setUp()
      // as the round locks outside RoundWrites record theirs (Round.isOpen, RoundConflicts)
      (DB.autoCommit { implicit s =>
        sql"SELECT id FROM round WHERE id = $round FOR UPDATE".map(_.long(1)).single()
        RoundWrites.recordRounds(Seq(round))
        VoteJdbc.deleteVotes(sqls"v.round_id = $round")
      } must throwA[IllegalStateException]("outside a transaction")) and (votes(round) === 1)
    }
  }

  "disqualifying and requalifying (P1b)" should {
    "fail without the round's lock, and write nothing" in {
      val (round, _, p1, _) = setUp()
      (DB.localTx(implicit s => ImageJdbc.moveVotesAsideInRound(round, Seq(p1))) must throwA[IllegalStateException]) and
        (DB.localTx(implicit s => ImageJdbc.moveVotesBackInRound(round, Seq(p1))) must throwA[
          IllegalStateException]) and
        (DB.localTx(implicit s =>
          RoundImageJdbc.disqualify(round, Map(p1 -> "x"), RoundImageJdbc.DqCode.Coi, None, Map(p1 -> "in"))) must
          throwA[IllegalStateException]) and
        (votes(round) === 1) and (RoundImageJdbc.find(round, p1).map(_.status) === Some("in"))
    }
    "run with it, and the restore from Commons leave the votes aside" in {
      val (round, _, p1, _) = setUp()
      val marked = DB.localTx { implicit s =>
        RoundWrites.lock(Seq(round))
        val prior = RoundImageJdbc.statuses(round, Seq(p1))
        ImageJdbc.moveVotesAsideInRound(round, Seq(p1))
        RoundImageJdbc.disqualify(round, Map(p1 -> "x"), RoundImageJdbc.DqCode.Coi, None, prior)
      }
      val restored = DB.localTx { implicit s =>
        ImageJdbc.lockRoundsOfArchived(Seq(p1)); ImageJdbc.lockFiles(Seq(p1)); ImageJdbc.restoreVotes(Seq(p1))
      }
      (marked === 1) and (restored must beEmpty) and (votes(round) === 0) and
        (RoundImageJdbc.find(round, p1).map(_.status) === Some("dq")) and
        (DB.localTx(implicit s => ImageJdbc.deletedOrArchived(Seq(p1))) must beEmpty) and
        (RoundImageInvariants.violations(round) must beEmpty)
    }
  }

  "a restore (W2's finding 3)" should {
    "lock a round whose votes aside its caller's lookup missed, and restore them" in {
      val (r1, juror, p1, _) = setUp()
      val contestId = contestOf(r1)
      val r2 = TestData.insertRound(Round(None, 2, None, contestId, active = true)).getId
      TestData.insertVote(p1, rate = 0, juryId = juror, roundId = r2)
      // both rounds' votes aside, as a deletion on Commons leaves them
      DB.localTx { implicit s => RoundWrites.lock(Seq(r1, r2)); ImageJdbc.archiveVotes(Seq(p1), Set(r1, r2)) }
      // the caller locked r1 only (its lookup ran before r2's rows were aside)
      val restored = DB.localTx { implicit s =>
        RoundWrites.lock(Seq(r1))
        ImageJdbc.lockFiles(Seq(p1))
        ImageJdbc.restoreVotes(Seq(p1))
      }
      (restored.sorted === Seq(r1, r2)) and (votes(r1) === 1) and (votes(r2) === 1) and
        (RoundImageInvariants.violations(r1) must beEmpty) and (RoundImageInvariants.violations(r2) must beEmpty)
    }
  }

  "a juror's vote" should {
    "need no round lock (row-level)" in {
      val (round, juror, p1, p2) = setUp()
      TestData.rateVote(p1, juror, round, 1) === 1
    }
  }
}
