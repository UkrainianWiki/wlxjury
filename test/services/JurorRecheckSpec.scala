package services

import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, Image}
import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAll, BeforeEach}
import play.api.Configuration
import scalikejdbc._
import services.distribution.{RoundQuorum, RoundRebalanceHandler, RoundRebalanceService}
import services.jobs.JobError

import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

/** A juror set to "No role" between a page and its POST gets no new tasks (the remove-member plan's PR 1,
  * docs/plans/2026-12-10-remove-contest-member.md, "Gaps found while reading"): every path that gives a juror files
  * re-checks, under a shared lock on the juror's users row and then their membership ([[User.lockLiveJurors]]), that
  * they are still a juror of the contest, as it re-checks that the account isn't retired. Each path's plain read sees
  * the juror as committed before the role change; the role change, held open as Edit user's save takes its locks
  * (the account's row, then the membership), makes the path wait, and once it commits the path leaves the juror out
  * or refuses, as it does for a retired account: round creation (left out), the review's Distribute (its jurors, chosen
  * or the round's own, refused as changed, also with no race), add juror to a running round and to one in review (refused), reassign to a receiver (refused), and
  * jurors per file's fill (no task given). Jobs run inline; truncation, not AutoRollback.
  */
class JurorRecheckSpec extends Specification with TestDb with BeforeAll with BeforeEach {

  sequential

  private implicit val autoSession: DBSession = AutoSession

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()

  private val roundService: RoundService = TestRoundServices.roundService()

  private def rebalance: RoundRebalanceService = new RoundRebalanceService(TestRoundServices.inlineScheduler(
    new RoundRebalanceHandler(Configuration("jobs.roundRebalance.chunkRows" -> 100))))

  /** A contest of `n` files in its category, three jurors, `extra` (a juror of the contest in no round) and an admin. */
  private def setUp(n: Int = 4): (ContestJury, Seq[User], User, User) = {
    implicit val contest: ContestJury = createContests(10).head
    val imgs = (1 to n).map(i => Image(i.toLong, s"File:Image$i.jpg", None, None, 640, 480, monumentId = Some(s"12-345-$i")))
    imageDao.batchInsert(imgs)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, imgs)
    val js = createUsers("jury", 1 to 3).sortBy(_.getId)
    val extra = createUsers("jury", 100).head
    val admin = createUsers("admin", 200).head
    (contest, js, extra, admin)
  }

  private def newRound(contest: ContestJury, perFile: Int) =
    Round(None, 0, Some("R"), contest.getId, distribution = perFile, rates = Round.binaryRound, active = true)

  private def roundUsers(roundId: Long): Seq[Long] =
    sql"SELECT user_id FROM round_user WHERE round_id = $roundId ORDER BY user_id".map(_.long(1)).list()

  private def tasks(roundId: Long, jurorId: Long): Long =
    sql"SELECT COUNT(*) FROM vote WHERE round_id = $roundId AND jury_id = $jurorId".map(_.long(1)).single().getOrElse(0L)

  /** `op` run while the juror's role in contest 10 is set to "No role" by a transaction held open as Edit user's save
    * takes its locks (the account's row for update, then the membership); the role change committed, `op`'s result
    * and whether it waited for that transaction.
    */
  private def whileSetToNoRole[A](juror: User)(op: => A): (A, String) = {
    val (release, held) = (new CountDownLatch(1), new CountDownLatch(1))
    val change = Future {
      DB.localTx { s =>
        User.lockRow(juror.getId)(s)
        UserContestJdbc.updateRole(juror.getId, 10, User.NO_ROLE)(s)
        held.countDown()
        release.await(60, TimeUnit.SECONDS)
      }
    }
    held.await(30, TimeUnit.SECONDS)
    val running = Future(op)
    val waited = LockWaits.lockWait(running)
    release.countDown()
    Await.result(change, 30.seconds)
    (Await.result(running, 60.seconds), waited)
  }

  "a juror set to No role while a page is open" should {

    "be left out of a round created meanwhile (the round form)" in {
      val (contest, js, extra, _) = setUp()
      val (created, waited) = whileSetToNoRole(extra)(
        roundService.createNewRound(newRound(contest, 0), (js :+ extra).map(_.getId)))
      (waited === "LOCK WAIT") and (roundUsers(created.getId) === js.map(_.getId)) and (tasks(created.getId, extra.getId) === 0L)
    }

    "refuse the review's jurors as changed (Distribute with the chosen jurors)" in {
      val (contest, js, extra, admin) = setUp()
      val roundId = roundService.submit(newRound(contest, 1), js.map(_.getId), None, review = true).round.getId
      val (outcome, waited) = whileSetToNoRole(extra)(
        roundService.distributeReviewed(roundId, admin.id, jurors = Some((js :+ extra).map(_.getId))))
      val number = Round.findById(roundId).get.number.toString
      (waited === "LOCK WAIT") and
        (outcome === RoundService.ReviewDistribution.Refused(RoundService.JurorsChangedKey, Seq(number))) and
        (roundUsers(roundId) === js.map(_.getId)) and (Round.findById(roundId).get.inReview must beTrue)
    }

    "refuse the review's Distribute with the same jurors as the round's, chosen before the change committed" in {
      val (contest, js, _, admin) = setUp()
      val roundId = roundService.submit(newRound(contest, 1), js.map(_.getId), None, review = true).round.getId
      val (outcome, waited) = whileSetToNoRole(js.last)(
        roundService.distributeReviewed(roundId, admin.id, jurors = Some(js.map(_.getId))))
      val number = Round.findById(roundId).get.number.toString
      (waited === "LOCK WAIT") and
        (outcome === RoundService.ReviewDistribution.Refused(RoundService.JurorsChangedKey, Seq(number))) and
        (tasks(roundId, js.last.getId) === 0L) and (Round.findById(roundId).get.inReview must beTrue)
    }

    "refuse the review's Distribute from a page without the jurors (the round's own jurors), no race needed" in {
      val (contest, js, _, admin) = setUp()
      val roundId = roundService.submit(newRound(contest, 1), js.map(_.getId), None, review = true).round.getId
      UserContestJdbc.updateRole(js.last.getId, 10, User.NO_ROLE)
      val outcome = roundService.distributeReviewed(roundId, admin.id)
      val number = Round.findById(roundId).get.number.toString
      (outcome === RoundService.ReviewDistribution.Refused(RoundService.JurorsChangedKey, Seq(number))) and
        (VoteJdbc.byRound(roundId) must beEmpty) and (Round.findById(roundId).get.inReview must beTrue)
    }

    "refuse adding them to a running round (Add juror)" in {
      val (contest, js, extra, admin) = setUp()
      val round = Round.findById(roundService.createNewRound(newRound(contest, 0), js.map(_.getId)).getId).get
      val service = rebalance
      val shown = service.preview(round, extra.getId).signature
      val (outcome, waited) = whileSetToNoRole(extra)(service.add(round, extra.getId, admin, shown))
      (waited === "LOCK WAIT") and
        (outcome === RoundRebalanceService.Refused(JobError(RoundRebalanceHandler.NotJurorKey, Seq(extra.getId.toString)))) and
        (roundUsers(round.getId) === js.map(_.getId)) and (tasks(round.getId, extra.getId) === 0L)
    }

    "refuse adding them to a round in review (Add juror)" in {
      val (contest, js, extra, admin) = setUp()
      val roundId = roundService.submit(newRound(contest, 1), js.map(_.getId), None, review = true).round.getId
      val round = Round.findById(roundId).get
      val service = rebalance
      val shown = service.preview(round, extra.getId).signature
      val (outcome, waited) = whileSetToNoRole(extra)(service.add(round, extra.getId, admin, shown))
      (waited === "LOCK WAIT") and
        (outcome === RoundRebalanceService.Refused(JobError(RoundRebalanceHandler.NotJurorKey, Seq(extra.getId.toString)))) and
        (roundUsers(roundId) === js.map(_.getId))
    }

    "refuse them as a receiver of another juror's files (Reassign)" in {
      val (contest, js, _, admin) = setUp()
      val round = Round.findById(roundService.createNewRound(newRound(contest, 1), js.map(_.getId)).getId).get
      val Seq(from, receiver, other) = js
      val service = rebalance
      val shown = service.reassignPreview(round, from.getId).signature
      val before = tasks(round.getId, receiver.getId)
      val (outcome, waited) = whileSetToNoRole(receiver)(
        service.reassign(round, from.getId, admin, shown, Seq(receiver.getId, other.getId)))
      (waited === "LOCK WAIT") and
        (outcome === RoundRebalanceService.Refused(JobError(RoundRebalanceHandler.ReceiverKey,
          Seq(receiver.getId.toString, round.number.toString)))) and
        (tasks(round.getId, receiver.getId) === before)
    }

    "give them no task in a change of jurors per file (its fill)" in {
      val (contest, js, _, admin) = setUp()
      val round = Round.findById(roundService.createNewRound(newRound(contest, 1), js.map(_.getId)).getId).get
      val Seq(j1, j2, j3) = js
      val before = js.map(j => tasks(round.getId, j.getId))
      val preview = RoundQuorum.preview(round, Some(2))
      val service = rebalance
      val (outcome, waited) = whileSetToNoRole(j3)(
        service.quorum(round, 1, 2, admin, preview.signature, preview.plan.fold("-")(_.outcome)))
      (waited === "LOCK WAIT") and (outcome must beAnInstanceOf[RoundRebalanceService.Queued]) and
        (Round.findById(round.getId).get.distribution === 2) and
        (tasks(round.getId, j3.getId) === before(2)) and
        // the files went to the two jurors left: two jurors on every file
        (sql"SELECT page_id, COUNT(*) FROM vote WHERE round_id = ${round.getId} GROUP BY page_id".map(_.int(2)).list()
          === List(2, 2, 2, 2)) and
        (tasks(round.getId, j1.getId) + tasks(round.getId, j2.getId) === 8L - before(2))
    }
  }

  "a juror of the contest" should {

    "pass the re-check: the contest's jurors, not its admin, and get their round" in {
      val (contest, js, extra, admin) = setUp()
      val created = roundService.createNewRound(newRound(contest, 0), (js :+ extra).map(_.getId))
      DB.localTx(s => User.lockLiveJurors(10, (js :+ extra :+ admin).map(_.getId))(s)) ===
        (js :+ extra).map(_.getId).toSet and
        (roundUsers(created.getId) === (js :+ extra).map(_.getId).sorted)
    }
  }
}
