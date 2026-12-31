package db.scalikejdbc
package locking

import scalikejdbc._
import services.TestRoundServices
import testkit.TestData
import testkit.TestData.addToContestCategory
import testkit.Unique
import testkit.{DbSpec, SerialGroup}
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/** The write-path robustness batch (docs/plans/2026-11-03-write-path-simplification.md): the
  * juror vote by primary key and its locked checks (W1, h4), a round's activation against a
  * restore (h5), a distribution chunk's monument id copies against a monument change (h6), at
  * READ COMMITTED (the pools' level). Each pair ends with both committed, one having waited for
  * the other (`INNODB_TRX` `LOCK WAIT`), and the data right.
  */
class WritePathLockSpec extends DbSpec with SerialGroup {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root and runs its work on threads of its own"

  /** The rating a vote's page showed, which every vote names: its round's, a yes/no round here (`Round`'s default). */
  private val PageRates = Round.binaryRound.id

  private def withPool[A](body: ExecutionContext => A): A = {
    val pool = Executors.newFixedThreadPool(2)
    try body(ExecutionContext.fromExecutor(pool))
    finally pool.shutdownNow(): Unit
  }

  /** A transaction that runs `first`, waits for `go`, runs `then`, and commits. */
  private def held[A](first: DBSession => Unit, go: CountDownLatch, ready: CountDownLatch)(andThen: DBSession => A)(
      implicit
      ec: ExecutionContext
  ): Future[A] =
    Future(DB.localTx { implicit s =>
      first(s)
      ready.countDown()
      go.await(30, TimeUnit.SECONDS)
      andThen(s)
    })

  private def image(id: Long, monument: String = "07-101-0001") =
    Image(id, s"File:Image$id.jpg", Some(s"url$id"), None, 640, 480, Some(monument))

  "a juror's vote (W1, h4; as the gallery casts it, VoteJdbc.rateIfOpen)" should {

    "wait for a writer holding its row by primary key, and see the vote gone" in withPool { implicit ec =>
      implicit val contest: ContestJury = newContest()
      val file = Unique.pageIds(1).head
      val Seq(juror) = createUsers("jury", 1)
      val round = TestData.insertRound(Round(None, 1, None, contest.getId, active = true)).getId
      TestData.insertImages(Seq(image(file)))
      val vote = TestData.insertVote(file, rate = 0, juryId = juror.getId, roundId = round)
      val ready = new CountDownLatch(1)
      val go = new CountDownLatch(1)
      // a delete of the vote as the bulk writers do it: the clustered row first (by a range
      // of another index), then the delete, which needs its unique secondary entry
      val deleter = held({ implicit s => sql"SELECT id FROM vote WHERE round_id = $round FOR UPDATE".map(_.long(1)).list(); () },
        go, ready) {
        implicit s => sql"DELETE FROM vote WHERE id = ${vote.getId}".update()
      }
      ready.await(30, TimeUnit.SECONDS) must beTrue
      val voting = Future(VoteJdbc.rateIfOpen(file, juror.getId, round, 1, PageRates))
      (LockWaits.rowLockWaits("vote", vote.getId, Seq("X"), voting) === "LOCK WAIT") and {
        go.countDown()
        (Await.result(deleter, 30.seconds) === 1) and (Await.result(voting, 30.seconds) === Right(0)) and
          (VoteJdbc.findBy(file, juror.getId, round) must beNone)
      }
    }

    "rate the row that replaced its vote while it waited (a restore's moved-back vote)" in withPool { implicit ec =>
      implicit val contest: ContestJury = newContest()
      val file = Unique.pageIds(1).head
      val Seq(juror) = createUsers("jury", 1)
      val round = TestData.insertRound(Round(None, 1, None, contest.getId, active = true)).getId
      TestData.insertImages(Seq(image(file)))
      val vote = TestData.insertVote(file, rate = 0, juryId = juror.getId, roundId = round)
      val ready = new CountDownLatch(1)
      val go = new CountDownLatch(1)
      // as ImageJdbc.moveVotesBack replaces an unrated new vote by the rated one moved back:
      // the row locked, deleted, and the moved row inserted with its own id
      val restorer = held(
        { implicit s => sql"SELECT id FROM vote WHERE round_id = $round FOR UPDATE".map(_.long(1)).list(); () }, go,
        ready) {
        implicit s =>
          sql"DELETE FROM vote WHERE id = ${vote.getId}".update()
          sql"""INSERT INTO vote (page_id, jury_id, round_id, rate) VALUES ($file, ${juror.getId}, $round, 3)"""
            .updateAndReturnGeneratedKey()
      }
      ready.await(30, TimeUnit.SECONDS) must beTrue
      val voting = Future(VoteJdbc.rateIfOpen(file, juror.getId, round, 1, PageRates))
      (LockWaits.rowLockWaits("vote", vote.getId, Seq("X"), voting) === "LOCK WAIT") and {
        go.countDown()
        val restored = Await.result(restorer, 30.seconds)
        (restored !== vote.getId) and (Await.result(voting, 30.seconds) === Right(1)) and
          (VoteJdbc.findBy(file, juror.getId, round).map(v => v.getId -> v.rate) === Some(restored -> 1))
      }
    }

    "wait for the juror's stop on the round, and be refused" in withPool { implicit ec =>
      implicit val contest: ContestJury = newContest()
      val file = Unique.pageIds(1).head
      val Seq(juror) = createUsers("jury", 1)
      val round = TestData.insertRound(Round(None, 1, None, contest.getId, active = true)).getId
      TestData.insertImages(Seq(image(file)))
      TestData.insertVote(file, rate = 0, juryId = juror.getId, roundId = round)
      sql"INSERT INTO round_user (round_id, user_id, role, active) VALUES ($round, ${juror.getId}, 'jury', TRUE)"
        .update.apply()(AutoSession)
      val ready = new CountDownLatch(1)
      val go = new CountDownLatch(1)
      val stop = held({ implicit s => sql"UPDATE round_user SET active = FALSE WHERE round_id = $round".update(); () },
        go, ready)(_ => ())
      ready.await(30, TimeUnit.SECONDS) must beTrue
      val voting = Future(VoteJdbc.rateIfOpen(file, juror.getId, round, 1, PageRates))
      (LockWaits.lockWait(voting) === "LOCK WAIT") and {
        go.countDown()
        Await.result(stop, 30.seconds)
        (Await.result(voting, 30.seconds) === Right(0)) and
          (VoteJdbc.findBy(file, juror.getId, round).map(_.rate) === Some(0))
      }
    }
  }

  "a round's activation (h5)" should {
    "wait for a restore of a deleted file, and leave its votes in the round" in withPool { implicit ec =>
      implicit val contest: ContestJury = newContest()
      val file = Unique.pageIds(1).head
      val jurors = createUsers("jury", 1, 2)
      val round = TestData.insertRound(Round(None, 1, None, contest.getId, active = false)).getId
      TestData.insertImages(Seq(image(file)))
      jurors.foreach(j => TestData.insertVote(file, rate = 0, juryId = j.getId, roundId = round))
      // deleted on Commons while the round was closed: its votes stay until the round opens
      sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id = $file".update.apply()(AutoSession)
      val ready = new CountDownLatch(1)
      val go = new CountDownLatch(1)
      // DeletedFiles.restore's lock and clear, held (deleted_at is indexed: its index's entries held too)
      val restorer = new LockWaits.Connection
      val restore = held(
        { implicit s =>
          restorer.record(); ImageJdbc.lockFiles(Seq(file)); ImageJdbc.clearDeleted(Seq(file))
        },
        go, ready)(_ => ())
      ready.await(30, TimeUnit.SECONDS) must beTrue
      val opening = Future(Round.setActiveGuarded(round, active = true))
      (LockWaits.waitsFor(restorer, "images", "S", opening) === "LOCK WAIT") and {
        go.countDown()
        Await.result(restore, 30.seconds)
        (Await.result(opening, 30.seconds) must beTrue) and
          (VoteJdbc.byRound(round).size === 2) and
          (RoundImageJdbc.find(round, file).map(_.status) === Some(RoundImageJdbc.Status.In)) and
          (RoundImageInvariants.violations(round) must beEmpty)
      }
    }
  }

  "a distribution chunk (h6)" should {
    "wait for a monument id change of its file, and copy the new id" in withPool { implicit ec =>
      implicit val contest: ContestJury = newContest()
      val jurors = createUsers("jury", 1, 2)
      val Seq(p1, p2, p3) = Unique.pageIds(3)
      val images = Seq(p1, p2, p3).map(i => image(i))
      TestData.insertImages(images)
      addToContestCategory(contest.getId, images.filter(_.pageId != p2))
      val service = TestRoundServices.roundService()
      val round = service.createNewRound(Round(None, 1, Some("R"), contest.getId, distribution = 0, active = true),
        jurors.map(_.getId)).getId
      addToContestCategory(contest.getId, images.filter(_.pageId == p2)) // "Distribute new files" adds it
      val ready = new CountDownLatch(1)
      val go = new CountDownLatch(1)
      // ImageJdbc.updateMonumentIdIn on file 2 (in no round now), held after the image's update
      val changer = new LockWaits.Connection
      val change = held(
        { implicit s =>
          changer.record()
          RoundWrites.lockForFiles(Seq(p2))
          sql"UPDATE images SET monument_id = '46-101-0002' WHERE page_id = $p2".update(); ()
        },
        go, ready)(implicit s => ImageJdbc.updateMonumentIdIn(p2, "46-101-0002"))
      ready.await(30, TimeUnit.SECONDS) must beTrue
      val distribute = Future(service.distributeNewImages(round))
      (LockWaits.waitsFor(changer, "images", "S", distribute) === "LOCK WAIT") and {
        go.countDown()
        Await.result(change, 30.seconds)
        (Await.result(distribute, 60.seconds) === 1) and
          (VoteJdbc.byRound(round).filter(_.pageId == p2).map(_.monumentId).distinct === Seq(Some("46-101-0002"))) and
          (RoundImageInvariants.violations(round) must beEmpty)
      }
    }
  }
}
