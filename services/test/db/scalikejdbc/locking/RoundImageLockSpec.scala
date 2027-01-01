package db.scalikejdbc
package locking

import db.scalikejdbc.RoundImageJdbc.{AddedHow, Origin}
import scalikejdbc._
import testkit.TestData
import testkit.Unique
import testkit.{DbSpec, SerialGroup}
import ua.org.wikimedia.wlx.jury.{ContestJury, Image, Vote}

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/** round_image's writers in the lock order (`round → images → vote → criteria_rate →
  * vote_aside → round_image`) against the transactions that take a round or an image first:
  * each pair ends with both committed, one having waited for the other, no deadlock. With the
  * order broken (the round or the image locked after the votes) each pair deadlocked.
  */
class RoundImageLockSpec extends DbSpec with SerialGroup {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root and runs its work on threads of its own"

  private def withPool[A](body: ExecutionContext => A): A = {
    val pool = Executors.newFixedThreadPool(2)
    try body(ExecutionContext.fromExecutor(pool))
    finally pool.shutdownNow(): Unit
  }

  /** Files of the page ids given, the n-th of monument `07-101-000<n>`, from 1. */
  private def images(ids: Long*): Seq[Image] = {
    val imgs = ids.zipWithIndex.map { case (id, i) =>
      Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some(s"07-101-000${i + 1}"))
    }
    TestData.insertImages(imgs)
    imgs
  }

  "a distribution chunk's vote insert" should {
    "wait for a change of the round's criteria holding the round, and both commit" in withPool { implicit ec =>
      implicit val contest: ContestJury = newContest()
      val jurors = createUsers("jury", 1, 2)
      val round = TestData.insertRound(Round(None, 1, Some("Criteria"), contest.getId, rates = Round.ratesById(10),
        criterionIds = Seq(1L, 2L), active = false))
      val pageIds = Unique.pageIds(3)
      val votes = images(pageIds: _*).flatMap(i => jurors.map(j => Vote(i.pageId, j.getId, round.getId, 0)))
      val held = new CountDownLatch(1)
      val go = new CountDownLatch(1)
      // RoundCriterion.update: the round for update, then (here once the chunk waits) its votes
      val change = Future(DB.localTx { implicit s =>
        sql"SELECT id FROM round WHERE id = ${round.getId} FOR UPDATE".map(_.long(1)).single()
        held.countDown()
        go.await(30, TimeUnit.SECONDS)
        RoundCriterion.updateIn(round.getId, Seq(2L, 1L))
      })
      held.await(30, TimeUnit.SECONDS) must beTrue
      val chunk = Future(TestData.insertVotes(votes, Origin(AddedHow.Fill, Some(1L))))
      (LockWaits.rowLockWaits("round", round.getId, Seq("X"), chunk) === "LOCK WAIT") and {
        go.countDown()
        (Await.result(change, 30.seconds) must beRight(true)) and
          (Await.result(chunk, 30.seconds) === (())) and
          (RoundCriterion.idsOf(round.getId) === Seq(2L, 1L)) and
          (RoundImageJdbc.byRound(round.getId).map(_.pageId) === pageIds) and
          (RoundImageInvariants.violations(round.getId) must beEmpty)
      }
    }
  }

  "moving a file to another round" should {
    "wait for a monument id change holding the file's round (round-first), and both commit" in withPool { implicit ec =>
      implicit val contest: ContestJury = newContest()
      val jurors = createUsers("jury", 1, 2)
      val r1 = TestData.insertRound(Round(None, 1, None, contest.getId, active = true)).getId
      val r2 = TestData.insertRound(Round(None, 2, None, contest.getId, active = true)).getId
      val file = Unique.pageIds(1).head
      images(file)
      jurors.foreach(j => TestData.insertVote(file, rate = 0, juryId = j.getId, roundId = r1))
      val held = new CountDownLatch(1)
      val go = new CountDownLatch(1)
      // updateMonumentIdIn: the image's row, then (here once the move waits) its votes
      val change = Future(DB.localTx { implicit s =>
        RoundWrites.lockForFiles(Seq(file)) // the round-first rule (RoundWrites): the file's rounds, then its image
        sql"UPDATE images SET monument_id = '46-101-0001' WHERE page_id = $file".update()
        held.countDown()
        go.await(30, TimeUnit.SECONDS)
        ImageJdbc.updateMonumentIdIn(file, "46-101-0001")
      })
      held.await(30, TimeUnit.SECONDS) must beTrue
      val move = Future(TestVoteWrites.setRound(file, r1, r2))
      (LockWaits.rowLockWaits("round", r1, Seq("X"), move) === "LOCK WAIT") and {
        go.countDown()
        (Await.result(change, 30.seconds) === (())) and (Await.result(move, 30.seconds) === (())) and
          // its row kept in r1, with no votes (P3-1)
          (RoundImageJdbc.find(r1, file).map(_.status) === Some("in")) and
          (RoundImageJdbc.find(r2, file).flatMap(_.monumentId) === Some("46-101-0001")) and
          (RoundImageInvariants.violations(r1) must beEmpty) and (RoundImageInvariants.violations(r2) must beEmpty)
      }
    }
  }
}
