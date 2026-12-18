package controllers
package account.duplicates

import RetireAccountFixture.{image, invitation, retired, roundOf, stored}
import db.scalikejdbc._
import org.intracer.wmua.{CommentJdbc, ContestJury, Image, Vote}
import play.api.Configuration
import scalikejdbc._
import services.AccountRetirement._
import services.distribution.{RoundRebalanceHandler, RoundRebalanceService}
import services.{AccountRetirement, TestRoundServices}
import testkit.Fixtures.{adminContest, verifiedRoot}
import testkit.TestData
import testkit.{AccountTestSupport, DbSpec}

import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

/** Retiring an account on the database alone, without the Play app ([[AccountRetirement]]): who may retire which
  * account, what makes an account not empty, the round job refusal (M4), and the races with `round_user` inserts
  * (round creation and adding a juror skip or refuse a retired account; a retirement after an assignment is
  * refused). The Edit user panel's Retire, through the controller and its pages, stays in [[RetireAccountSpec]].
  */
class RetireAccountDbSpec extends DbSpec with AccountTestSupport {

  private implicit val autoSession: DBSession = AutoSession

  "who may retire which account [A-25]" should {

    "allow root and an admin of every contest the account is in, and refuse everyone and everything else" in {
      createContests(10, 20)
      val root = verifiedRoot(named = true)
      val otherRoot = person("Other Root", "root2@example.com", None, root = true)
      val admin10 = person("Admin Ten", "admin10@example.com", Some(10), "admin")
      val adminBoth = person("Admin Both", "adminboth@example.com", Some(10), "admin")
      UserContestJdbc.createMembership(adminBoth.getId, 20, "admin")
      val organizer = person("Org", "org@example.com", Some(10), "organizer")
      val juror = person("Juror", "juror@example.com", Some(10))
      val inTen = person("In Ten", "in.ten@example.org", Some(10))
      val inBoth = person("In Both", "in.both@example.org", Some(10))
      UserContestJdbc.createMembership(inBoth.getId, 20, "jury")
      val adminTarget = person("Admin Target", "admin.target@example.org", Some(10), "admin")
      val invitedAdmin = person("Invited Admin", "invited.admin@example.org", Some(10), "organizer")
      invitation(invitedAdmin, 10, "admin")

      def refusalOf(actor: User, account: User) = AccountRetirement.refusal(actor, stored(account), Some(10))

      // who may not
      refusalOf(admin10, inBoth) === Some(NotAllowed)
      refusalOf(organizer, inTen) === Some(NotAllowed)
      refusalOf(juror, inTen) === Some(NotAllowed)
      refusalOf(admin10, admin10) === Some(OwnAccount)
      refusalOf(root, root) === Some(OwnAccount)
      refusalOf(root, otherRoot) === Some(RootAccount)
      refusalOf(admin10, otherRoot) === Some(RootAccount)
      refusalOf(admin10, adminTarget) === Some(AdminAccount)
      refusalOf(admin10, invitedAdmin) === Some(AdminAccount)
      // refused: nothing written, logged by ids with the reason
      val (refused, lines) = accountLog(AccountRetirement.retire(admin10, adminTarget.getId, Some(10), None))
      refused === Left(AdminAccount)
      lines === Seq(
        s"account_retire_refused accountId=${adminTarget.getId} byAccountId=${admin10.getId} contestId=10 " +
          "reason=admin_account")
      AccountRetirement.retire(organizer, inTen.getId, Some(10), None) === Left(NotAllowed)
      AccountRetirement.retire(admin10, inBoth.getId, Some(10), None) === Left(NotAllowed)
      AccountRetirement.retire(root, otherRoot.getId, None, None) === Left(RootAccount)
      Seq(adminTarget, inTen, inBoth, otherRoot).map(retired) === Seq(false, false, false, false)
      UserContestJdbc.findByUser(adminTarget.getId).map(_.role) === Seq("admin")

      // who may: an admin of every contest the account is in, root (an admin account too)
      AccountRetirement.retire(admin10, inTen.getId, Some(10), None).map(_.memberships) === Right(1)
      AccountRetirement.retire(adminBoth, inBoth.getId, Some(10), None).map(_.memberships) === Right(2)
      AccountRetirement.retire(root, adminTarget.getId, Some(10), None).map(_.memberships) === Right(1)
      AccountRetirement.retire(root, invitedAdmin.getId, Some(10), None).map(_.links) === Right(1)
      Seq(inTen, inBoth, adminTarget, invitedAdmin).map(retired) === Seq(true, true, true, true)
      // once retired: gone
      AccountRetirement.retire(root, inTen.getId, Some(10), None) === Left(Gone)
      AccountRetirement.retire(root, 999999L, Some(10), None) === Left(Gone)

      // an account with no ties anywhere passes "every contest it is in" on an empty set: an
      // admin may retire only an account of the contest it is done from (review M1); root may
      val loose = person("Loose", "loose@example.org", None)
      val invitedOnly = person("Invited Only", "invited.only@example.org", None)
      invitation(invitedOnly, 10)
      refusalOf(admin10, loose) === Some(NotAllowed)
      AccountRetirement.retire(admin10, loose.getId, Some(10), None) === Left(NotAllowed)
      AccountRetirement.retire(admin10, loose.getId, None, None) === Left(NotAllowed)
      retired(loose) must beFalse
      // nor one of contest 10 retired "from" another contest
      val inTenToo = person("In Ten Too", "in.ten.too@example.org", Some(10))
      AccountRetirement.retire(adminBoth, inTenToo.getId, Some(20), None) === Left(NotAllowed)
      // a live invitation into the contest ties it
      AccountRetirement.retire(admin10, invitedOnly.getId, Some(10), None).map(_.links) === Right(1)
      AccountRetirement.retire(root, loose.getId, None, None).isRight must beTrue
    }
  }

  "an account that is not empty [A-25]" should {

    "be refused for each of its votes, set-aside votes, orphans, rounds, comments, identities and API tokens" in {
      val admin = adminContest(adminEmail = "admin10@example.com", adminName = Some("Admin Ten")).admin
      def juror(n: Int) = person(s"Juror $n", s"juror$n@example.org", Some(10))
      val round = roundOf(10)
      val (voted, aside, orphan, assigned, commented, linked, tokened) =
        (juror(1), juror(2), juror(3), juror(4), juror(5), juror(6), juror(7))
      selectionDao.batchInsert(Seq(Vote(image().pageId, voted.getId, round.getId, 0)))
      sql"INSERT INTO vote_aside (page_id, jury_id, round_id, rate) VALUES (${image().pageId}, ${aside.getId}, ${round.getId}, 1)"
        .update()
      sql"INSERT INTO vote_orphan (page_id, jury_id, round_id, rate) VALUES (987654, ${orphan.getId}, ${round.getId}, 1)"
        .update()
      TestData.addRoundUsers(round, Seq(RoundUser(round.getId, assigned.getId, "jury", active = true)))
      CommentJdbc.create(commented.getId, commented.fullname, round.getId, Some(10), image().pageId, "a comment")
      sql"INSERT INTO user_identity (provider, subject, user_id) VALUES ('wikimedia', 'sub-6', ${linked.getId})".update()
      sql"""INSERT INTO api_token (user_id, name, token_hash, prefix)
            VALUES (${tokened.getId}, 'tool', ${"a" * 64}, 'wlx_aaaa')""".update()

      Seq(voted, aside, orphan, assigned, commented, linked, tokened)
        .map(u => AccountRetirement.retire(admin, u.getId, Some(10), None)) ===
        Seq(Left(HasVotes), Left(HasVotes), Left(HasVotes), Left(HasRounds), Left(HasComments), Left(HasIdentity),
          Left(HasApiToken))
      Seq(voted, aside, orphan, assigned, commented, linked, tokened).map(retired).distinct === Seq(false)
      UserContestJdbc.findByContest(10).size === 8

      // an identity unlinked and a revoked API token no longer count
      sql"UPDATE user_identity SET unlinked_at = NOW(3) WHERE user_id = ${linked.getId}".update()
      ApiTokenJdbc.revokeAll(tokened.getId)
      AccountRetirement.retire(admin, linked.getId, Some(10), None).isRight must beTrue
      AccountRetirement.retire(admin, tokened.getId, Some(10), None).isRight must beTrue
    }

    "be refused while a round job is queued or running in its contests, not for a round held in review (M4)" in {
      createContests(10, 20)
      val root = verifiedRoot(named = true)
      val account = person("Empty", "empty@example.org", Some(10))
      def job(kind: String, contestId: Long, status: String) =
        sql"""INSERT INTO job (kind, contest_id, status, params, state) VALUES ($kind, $contestId, $status, '{}', '{}')"""
          .updateAndReturnGeneratedKey()
      // elsewhere, done, or another kind: no refusal
      job(RoundRebalanceHandler.Kind, 20, "running")
      job(services.distribution.RoundDistributionHandler.Kind, 10, "done")
      job(services.distribution.RoundDistributionHandler.Kind, 10, "failed")
      job("round_image_check", 10, "running")
      // a round of its contest held in review (distributing, paused, no job), another whose
      // creation failed (distributing, its job failed above): no refusal (the maintainer, 2026-11-17)
      val review = roundOf(10)
      sql"UPDATE round SET distributing = 1, active = 0, status = 'paused' WHERE id = ${review.getId}".update()
      Round.findById(review.getId).exists(_.inReview) must beTrue
      val failed = roundOf(10)
      sql"UPDATE round SET distributing = 1, active = 0, status = 'draft' WHERE id = ${failed.getId}".update()
      AccountRetirement.refusal(root, stored(account), Some(10)) must beNone

      // a job queued or running in its contest refuses
      val distribution = job(services.distribution.RoundDistributionHandler.Kind, 10, "queued")
      AccountRetirement.retire(root, account.getId, Some(10), None) === Left(RoundBusy)
      sql"UPDATE job SET status = 'running' WHERE id = $distribution".update()
      AccountRetirement.retire(root, account.getId, Some(10), None) === Left(RoundBusy)
      sql"UPDATE job SET status = 'cancelled' WHERE id = $distribution".update()
      val rebalance = job(RoundRebalanceHandler.Kind, 10, "running")
      AccountRetirement.retire(root, account.getId, Some(10), None) === Left(RoundBusy)
      sql"UPDATE job SET status = 'done' WHERE id = $rebalance".update()
      // an invitation's contest is the account's too: contest 20's job refuses now
      invitation(account, 20)
      AccountRetirement.retire(root, account.getId, Some(10), None) === Left(RoundBusy)
      sql"UPDATE job SET status = 'done' WHERE contest_id = 20".update()
      retired(account) must beFalse
      // with the round still held in review
      AccountRetirement.retire(root, account.getId, Some(10), None).isRight must beTrue
      Round.findById(review.getId).exists(_.inReview) must beTrue
    }
  }

  "round_user inserts and a retirement" should {

    /** A contest of files in its category, a round of `jurors` (every file to every juror), and
      * `extra`, an empty juror of the contest outside the round.
      */
    def setUp(): (ContestJury, Round, Seq[User], User, User) = {
      implicit val contest: ContestJury = createContests(10).head
      val imgs =
        (1 to 4).map(i => Image(i.toLong, s"File:Image$i.jpg", None, None, 640, 480, monumentId = Some(s"12-345-$i")))
      imageDao.batchInsert(imgs)
      CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, imgs)
      val js = createUsers("jury", 1 to 2).sortBy(_.getId)
      val extra = createUsers("jury", 100).head
      val root = verifiedRoot(named = true)
      val round = TestRoundServices.roundService().createNewRound(
        Round(None, 0, Some("R"), contest.getId, distribution = 0, rates = Round.binaryRound, active = true),
        js.map(_.getId))
      (contest, Round.findById(round.getId).get, js, extra, root)
    }

    def roundUsers(roundId: Long): Seq[Long] =
      sql"SELECT user_id FROM round_user WHERE round_id = $roundId ORDER BY user_id".map(_.long(1)).list()

    /** Retires `account` in a transaction held open until `release`, on another thread. */
    def retireHeld(root: User, account: User, release: CountDownLatch, done: CountDownLatch): Future[Retired] =
      Future {
        DB.localTx { s =>
          val r = AccountRetirement.retireIn(root, account.getId, Some(10), None)(s)
          done.countDown()
          release.await(60, TimeUnit.SECONDS)
          r
        }
      }

    "make a retirement wait for a round_user insert holding its lock, then refuse it" in {
      val (_, round, _, extra, root) = setUp()
      val (release, held) = (new CountDownLatch(1), new CountDownLatch(1))
      // as every round_user insert does: the share lock on the users row, then the row
      val inserting = Future {
        DB.localTx { s =>
          User.lockLive(Seq(extra.getId))(s) must contain(extra.getId)
          sql"INSERT INTO round_user (round_id, user_id, role, active) VALUES (${round.getId}, ${extra.getId}, 'jury', TRUE)"
            .update.apply()(s)
          held.countDown()
          release.await(60, TimeUnit.SECONDS)
        }
      }
      // the holder is let go whatever fails here: it holds its lock until then
      try {
        held.await(30, TimeUnit.SECONDS) must beTrue
        val retiring = Future(AccountRetirement.retire(root, extra.getId, Some(10), None))
        // it waits for the account's row, which the holder share-locked
        LockWaits.rowLockWaits("users", extra.getId, Seq("X"), retiring) === "LOCK WAIT"
        release.countDown()
        Await.result(inserting, 30.seconds)
        Await.result(retiring, 30.seconds) === Left(HasRounds)
        retired(extra) must beFalse
      } finally release.countDown()
    }

    "make a retirement wait for a comment holding its lock, and never write a comment of a retired account" in {
      val (_, round, _, extra, root) = setUp()
      val pageId = sql"SELECT MIN(page_id) FROM images".map(_.long(1)).single().get
      val (release, held) = (new CountDownLatch(1), new CountDownLatch(1))
      val commenting = Future {
        DB.localTx { s =>
          User.lockLive(Seq(extra.getId))(s) must contain(extra.getId)
          CommentJdbc.create(extra.getId, extra.fullname, round.getId, Some(10), pageId, "a comment")(s)
          held.countDown()
          release.await(60, TimeUnit.SECONDS)
        }
      }
      // the holder is let go whatever fails here: it holds its lock until then
      try {
        held.await(30, TimeUnit.SECONDS) must beTrue
        val retiring = Future(AccountRetirement.retire(root, extra.getId, Some(10), None))
        // it waits for the account's row, which the holder share-locked
        LockWaits.rowLockWaits("users", extra.getId, Seq("X"), retiring) === "LOCK WAIT"
        release.countDown()
        Await.result(commenting, 30.seconds)
        Await.result(retiring, 30.seconds) === Left(HasComments)

        // once retired: CommentJdbc.createLive writes nothing
        val other = createUsers("jury", 101)(contestDao.findById(10).get, autoSession).head
        AccountRetirement.retire(root, other.getId, Some(10), None).isRight must beTrue
        CommentJdbc.createLive(other.getId, other.fullname, round.getId, Some(10), pageId, "late") must beNone
        sql"SELECT COUNT(*) FROM comment WHERE user_id = ${other.getId}".map(_.long(1)).single() === Some(0L)
      } finally release.countDown()
    }

    "lock both accounts: of two crossed retirements, only one retires" in {
      val admin = adminContest(adminEmail = "admin10@example.com", adminName = Some("Admin Ten")).admin
      val (x, y) = (person("X", "x@example.org", Some(10)), person("Y", "y@example.org", Some(10)))
      AccountRetirement.retire(admin, x.getId, Some(10), Some(y.getId)).isRight must beTrue
      AccountRetirement.retire(admin, y.getId, Some(10), Some(x.getId)) === Left(KeptGone)
      retired(y) must beFalse
      // at once, from two threads: one retires, the other finds its kept account retired
      val (a, b) = (person("A", "a@example.org", Some(10)), person("B", "b@example.org", Some(10)))
      val both = Await.result(
        Future.sequence(Seq(
          Future(AccountRetirement.retire(admin, a.getId, Some(10), Some(b.getId))),
          Future(AccountRetirement.retire(admin, b.getId, Some(10), Some(a.getId))))),
        30.seconds)
      both.count(_.isRight) === 1
      both.filter(_.isLeft) === Seq(Left(KeptGone))
      Seq(a, b).count(retired) === 1
    }

    "refuse a retirement once a juror add committed first" in {
      val (_, round, js, extra, root) = setUp()
      val rebalance = new RoundRebalanceService(TestRoundServices.inlineScheduler(
        new RoundRebalanceHandler(Configuration("jobs.roundRebalance.chunkRows" -> 100))))
      val shown = rebalance.preview(round, 0L).signature
      rebalance.add(round, extra.getId, root, shown) must beAnInstanceOf[RoundRebalanceService.Queued]
      roundUsers(round.getId) must contain(extra.getId)
      AccountRetirement.retire(root, extra.getId, Some(10), None) must beOneOf(Left(HasRounds), Left(HasVotes))
      retired(extra) must beFalse
      js.size === 2
    }

    "make a juror add wait for a retirement in progress, then refuse it" in {
      val (_, round, _, extra, root) = setUp()
      val rebalance = new RoundRebalanceService(TestRoundServices.inlineScheduler(
        new RoundRebalanceHandler(Configuration("jobs.roundRebalance.chunkRows" -> 100))))
      val shown = rebalance.preview(round, 0L).signature
      val (release, held) = (new CountDownLatch(1), new CountDownLatch(1))
      val retiring = retireHeld(root, extra, release, held)
      // the holder is let go whatever fails here: it holds its lock until then
      try {
        held.await(30, TimeUnit.SECONDS) must beTrue
        // the membership is still there as committed: only the users row's lock stops the add
        val adding = Future(rebalance.add(round, extra.getId, root, shown))
        LockWaits.lockWait(adding) === "LOCK WAIT"
        release.countDown()
        Await.result(retiring, 30.seconds).accountId === extra.getId
        Await.result(adding, 30.seconds) === RoundRebalanceService.Refused(
          services.jobs.JobError(RoundRebalanceHandler.NotJurorKey, Seq(extra.getId.toString)))
        roundUsers(round.getId) must not(contain(extra.getId))
        retired(extra) must beTrue
      } finally release.countDown()
    }

    "make a round creation wait for a retirement in progress, then leave the retired account out" in {
      val (contest, _, js, extra, root) = setUp()
      val (release, held) = (new CountDownLatch(1), new CountDownLatch(1))
      val retiring = retireHeld(root, extra, release, held)
      // the holder is let go whatever fails here: it holds its lock until then
      try {
        held.await(30, TimeUnit.SECONDS) must beTrue
        val creating = Future(TestRoundServices.roundService().createNewRound(
          Round(None, 0, Some("R2"), contest.getId, distribution = 0, rates = Round.binaryRound, active = true),
          (js :+ extra).map(_.getId)))
        LockWaits.lockWait(creating) === "LOCK WAIT"
        release.countDown()
        Await.result(retiring, 30.seconds)
        val created = Await.result(creating, 60.seconds)
        roundUsers(created.getId) === js.map(_.getId)
        sql"SELECT COUNT(*) FROM vote WHERE round_id = ${created.getId} AND jury_id = ${extra.getId}".map(_.long(1))
          .single() === Some(0L)
      } finally release.countDown()
    }
  }
}

/** The helpers [[RetireAccountSpec]] and [[RetireAccountDbSpec]] share: the account as stored, whether it is
  * retired, an invitation link, a round and a file.
  */
private[duplicates] object RetireAccountFixture extends TestDb {

  def stored(u: User): User = User.findById(u.getId).get

  def retired(u: User): Boolean = stored(u).deletedAt.nonEmpty

  /** An unused invitation link of the account into the contest. */
  def invitation(u: User, contestId: Long, role: String = "jury"): Long =
    DB.autoCommit(implicit s =>
      AccountTokenJdbc.create(u.getId, AccountTokenJdbc.Invitation, s"hash-${u.getId}-$contestId-$role", u.email,
        Some(contestId), Some(role), None, 3600))

  private var nextPage = 5000L

  def roundOf(contestId: Long): Round =
    roundDao.create(Round(None, 1, Some("R"), contestId, rates = Round.binaryRound, active = true))

  def image(): Image = {
    nextPage += 1
    val i = Image(nextPage, s"File:Retire$nextPage.jpg", None, None, 640, 480, None)
    imageDao.batchInsert(Seq(i))
    i
  }
}
