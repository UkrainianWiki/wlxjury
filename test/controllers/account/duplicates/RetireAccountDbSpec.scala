package controllers
package account.duplicates

import RetireAccountFixture.{image, invitation, retired, roundOf, stored}
import db.scalikejdbc._
import play.api.Configuration
import scalikejdbc._
import services.AccountRetirement._
import services.distribution.RoundDistributionHandler
import services.distribution.{RoundRebalanceHandler, RoundRebalanceService}
import services.jobs.{JobError, JobScheduler}
import services.{AccountRetirement, ScreenProfiles, TestRoundServices}
import testkit.Fixtures.{adminContest, verifiedRoot}
import testkit.LogCapture
import testkit.TestData.{addToContestCategory, newFiles}
import testkit.{AccountTestSupport, DbSpec, SerialGroup}
import testkit.{TestData, Unique}
import ua.org.wikimedia.wlx.jury.{CommentJdbc, ContestJury, Image, ScreenProfile, Vote}

import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

/** Retiring an account on the database alone, without the Play app ([[AccountRetirement]]): who may retire which
  * account, what makes an account not empty, the round job refusal (M4), and the races with `round_user` inserts
  * (round creation and adding a juror skip or refuse a retired account; a retirement after an assignment is
  * refused). The Edit user panel's Retire, through the controller and its pages, stays in [[RetireAccountSpec]].
  */
class RetireAccountDbSpec extends DbSpec with AccountTestSupport with SerialGroup {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root and runs its work on threads of its own"

  "who may retire which account [A-25]" should {

    "allow root and an admin of every contest the account is in, and refuse everyone and everything else" in {
      val Seq(contest, other) = newContests(2)
      val (c, o) = (contest.getId, other.getId)
      val root = verifiedRoot(named = true)
      val otherRoot = person("Other Root", Unique.email("root2"), None, root = true)
      val admin10 = person("Admin Ten", Unique.email("admin10"), contest.id, "admin")
      val adminBoth = person("Admin Both", Unique.email("adminboth"), contest.id, "admin")
      UserContestJdbc.createMembership(adminBoth.getId, o, "admin")
      val organizer = person("Org", Unique.email("org"), contest.id, "organizer")
      val juror = person("Juror", Unique.email("juror"), contest.id)
      val inTen = person("In Ten", Unique.email("in.ten", "example.org"), contest.id)
      val inBoth = person("In Both", Unique.email("in.both", "example.org"), contest.id)
      UserContestJdbc.createMembership(inBoth.getId, o, "jury")
      val adminTarget = person("Admin Target", Unique.email("admin.target", "example.org"), contest.id, "admin")
      val invitedAdmin = person("Invited Admin", Unique.email("invited.admin", "example.org"), contest.id, "organizer")
      invitation(invitedAdmin, c, "admin")

      def refusalOf(actor: User, account: User) = AccountRetirement.refusal(actor, stored(account), contest.id)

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
      val (refused, lines) =
        accountLog(LogCapture.everyThread)(AccountRetirement.retire(admin10, adminTarget.getId, contest.id, None))
      refused === Left(AdminAccount)
      lines === Seq(
        s"account_retire_refused accountId=${adminTarget.getId} byAccountId=${admin10.getId} contestId=$c " +
          "reason=admin_account")
      AccountRetirement.retire(organizer, inTen.getId, contest.id, None) === Left(NotAllowed)
      AccountRetirement.retire(admin10, inBoth.getId, contest.id, None) === Left(NotAllowed)
      AccountRetirement.retire(root, otherRoot.getId, None, None) === Left(RootAccount)
      Seq(adminTarget, inTen, inBoth, otherRoot).map(retired) === Seq(false, false, false, false)
      UserContestJdbc.findByUser(adminTarget.getId).map(_.role) === Seq("admin")

      // who may: an admin of every contest the account is in, root (an admin account too)
      AccountRetirement.retire(admin10, inTen.getId, contest.id, None).map(_.memberships) === Right(1)
      AccountRetirement.retire(adminBoth, inBoth.getId, contest.id, None).map(_.memberships) === Right(2)
      AccountRetirement.retire(root, adminTarget.getId, contest.id, None).map(_.memberships) === Right(1)
      AccountRetirement.retire(root, invitedAdmin.getId, contest.id, None).map(_.links) === Right(1)
      Seq(inTen, inBoth, adminTarget, invitedAdmin).map(retired) === Seq(true, true, true, true)
      // once retired: gone
      AccountRetirement.retire(root, inTen.getId, contest.id, None) === Left(Gone)
      // no account has this id: the database assigns ids from 1,000,000 (testing practices §2.1a)
      AccountRetirement.retire(root, 999999L, contest.id, None) === Left(Gone)

      // an account with no ties anywhere passes "every contest it is in" on an empty set: an
      // admin may retire only an account of the contest it is done from (review M1); root may
      val loose = person("Loose", Unique.email("loose", "example.org"), None)
      val invitedOnly = person("Invited Only", Unique.email("invited.only", "example.org"), None)
      invitation(invitedOnly, c)
      refusalOf(admin10, loose) === Some(NotAllowed)
      AccountRetirement.retire(admin10, loose.getId, contest.id, None) === Left(NotAllowed)
      AccountRetirement.retire(admin10, loose.getId, None, None) === Left(NotAllowed)
      retired(loose) must beFalse
      // nor one of the contest retired "from" another contest
      val inTenToo = person("In Ten Too", Unique.email("in.ten.too", "example.org"), contest.id)
      AccountRetirement.retire(adminBoth, inTenToo.getId, other.id, None) === Left(NotAllowed)
      // a live invitation into the contest ties it
      AccountRetirement.retire(admin10, invitedOnly.getId, contest.id, None).map(_.links) === Right(1)
      AccountRetirement.retire(root, loose.getId, None, None).isRight must beTrue
    }
  }

  "a retirement's own rows [A-25]" should {

    "remove the account's screen profile (its users row stays, so no cascade does), and store none reported after" in {
      val Seq(contest) = newContests(1)
      val root = verifiedRoot(named = true)
      val juror = person("Juror", Unique.email("juror"), contest.id)
      val other = person("Other", Unique.email("other"), contest.id)
      Seq(juror, other).foreach(u => ScreenProfileJdbc.save(u.getId, ScreenProfile(2, "laptop")))
      val retire = AccountRetirement.retire(root, juror.getId, contest.id, None)
      val reported = new ScreenProfiles(PoolTxRunner,
        new JobScheduler(Nil, JobScheduler.Settings(mode = JobScheduler.Mode.Inline))).report(juror.getId,
        ScreenProfile(3, "phone"))
      (retire.isRight must beTrue) and (retired(juror) must beTrue) and (ScreenProfileJdbc.find(
        juror.getId) must beNone) and
        (reported must beFalse) and (ScreenProfileJdbc.find(other.getId) must beSome(ScreenProfile(2, "laptop")))
    }
  }

  "an account that is not empty [A-25]" should {

    "be refused for each of its votes, set-aside votes, orphans, rounds, comments, identities and API tokens" in {
      val ac = adminContest(adminName = Some("Admin Ten"))
      val (admin, contest) = (ac.admin, ac.contest)
      def juror(n: Int) = person(s"Juror $n", Unique.email(s"juror$n", "example.org"), contest.id)
      val round = roundOf(contest.getId)
      val (voted, aside, orphan, assigned, commented, linked, tokened) =
        (juror(1), juror(2), juror(3), juror(4), juror(5), juror(6), juror(7))
      TestData.insertVotes(Seq(Vote(image().pageId, voted.getId, round.getId, 0)))
      TestData.insertAside(image().pageId, aside.getId, round.getId, 1)
      sql"INSERT INTO vote_orphan (page_id, jury_id, round_id, rate) VALUES (${Unique.pageIds(1).head}, ${orphan.getId}, ${round.getId}, 1)"
        .update()
      TestData.addRoundUsers(round, Seq(RoundUser(round.getId, assigned.getId, "jury", active = true)))
      TestData.insertComment(commented.getId, commented.fullname, round.getId, contest.id, image().pageId, "a comment")
      sql"INSERT INTO user_identity (provider, subject, user_id) VALUES ('wikimedia', ${s"sub-6${Unique.tag()}"}, ${linked.getId})"
        .update()
      sql"""INSERT INTO api_token (user_id, name, token_hash, prefix)
            VALUES (${tokened.getId}, 'tool', ${f"${Unique.next()}%064d"}, 'wlx_aaaa')""".update()

      Seq(voted, aside, orphan, assigned, commented, linked, tokened)
        .map(u => AccountRetirement.retire(admin, u.getId, contest.id, None)) ===
        Seq(Left(HasVotes), Left(HasVotes), Left(HasVotes), Left(HasRounds), Left(HasComments), Left(HasIdentity),
          Left(HasApiToken))
      Seq(voted, aside, orphan, assigned, commented, linked, tokened).map(retired).distinct === Seq(false)
      UserContestJdbc.findByContest(contest.getId).size === 8

      // an identity unlinked and a revoked API token no longer count
      sql"UPDATE user_identity SET unlinked_at = NOW(3) WHERE user_id = ${linked.getId}".update()
      ApiTokenJdbc.revokeAll(tokened.getId)
      AccountRetirement.retire(admin, linked.getId, contest.id, None).isRight must beTrue
      AccountRetirement.retire(admin, tokened.getId, contest.id, None).isRight must beTrue
    }

    "be refused while a round job is queued or running in its contests, not for a round held in review (M4)" in {
      val Seq(contest, other) = newContests(2)
      val (c, o) = (contest.getId, other.getId)
      val root = verifiedRoot(named = true)
      val account = person("Empty", Unique.email("empty", "example.org"), contest.id)
      def job(kind: String, contestId: Long, status: String) =
        sql"""INSERT INTO job (kind, contest_id, status, params, state) VALUES ($kind, $contestId, $status, '{}', '{}')"""
          .updateAndReturnGeneratedKey()
      // elsewhere, done, or another kind: no refusal
      job(RoundRebalanceHandler.Kind, o, "running")
      job(RoundDistributionHandler.Kind, c, "done")
      job(RoundDistributionHandler.Kind, c, "failed")
      job("round_image_check", c, "running")
      // a round of its contest held in review (distributing, paused, no job), another whose
      // creation failed (distributing, its job failed above): no refusal (the maintainer, 2026-11-17)
      val review = roundOf(c)
      sql"UPDATE round SET distributing = 1, active = 0, status = 'paused' WHERE id = ${review.getId}".update()
      Round.findById(review.getId).exists(_.inReview) must beTrue
      val failed = roundOf(c)
      sql"UPDATE round SET distributing = 1, active = 0, status = 'draft' WHERE id = ${failed.getId}".update()
      AccountRetirement.refusal(root, stored(account), contest.id) must beNone

      // a job queued or running in its contest refuses
      val distribution = job(RoundDistributionHandler.Kind, c, "queued")
      AccountRetirement.retire(root, account.getId, contest.id, None) === Left(RoundBusy)
      sql"UPDATE job SET status = 'running' WHERE id = $distribution".update()
      AccountRetirement.retire(root, account.getId, contest.id, None) === Left(RoundBusy)
      sql"UPDATE job SET status = 'cancelled' WHERE id = $distribution".update()
      val rebalance = job(RoundRebalanceHandler.Kind, c, "running")
      AccountRetirement.retire(root, account.getId, contest.id, None) === Left(RoundBusy)
      sql"UPDATE job SET status = 'done' WHERE id = $rebalance".update()
      // an invitation's contest is the account's too: the other contest's job refuses now
      invitation(account, o)
      AccountRetirement.retire(root, account.getId, contest.id, None) === Left(RoundBusy)
      sql"UPDATE job SET status = 'done' WHERE contest_id = $o".update()
      retired(account) must beFalse
      // with the round still held in review
      AccountRetirement.retire(root, account.getId, contest.id, None).isRight must beTrue
      Round.findById(review.getId).exists(_.inReview) must beTrue
    }
  }

  "round_user inserts and a retirement" should {

    /** A contest of files in its category, a round of `jurors` (every file to every juror), and
      * `extra`, an empty juror of the contest outside the round; with the files.
      */
    def setUp(): (ContestJury, Round, Seq[User], User, User, Seq[Image]) = {
      implicit val contest: ContestJury = newContest()
      val imgs = newFiles(4)(i => s"12-345-$i")
      addToContestCategory(contest.getId, imgs)
      val js = createUsers("jury", 1 to 2).sortBy(_.getId)
      val extra = createUsers("jury", 100).head
      val root = verifiedRoot(named = true)
      val round = TestRoundServices.roundService().createNewRound(
        Round(None, 0, Some("R"), contest.getId, distribution = 0, rates = Round.binaryRound, active = true),
        js.map(_.getId))
      (contest, Round.findById(round.getId).get, js, extra, root, imgs)
    }

    def roundUsers(roundId: Long): Seq[Long] =
      sql"SELECT user_id FROM round_user WHERE round_id = $roundId ORDER BY user_id".map(_.long(1)).list()

    /** Retires `account` in a transaction held open until `release`, on another thread. */
    def retireHeld(contest: ContestJury, root: User, account: User, release: CountDownLatch,
        done: CountDownLatch): Future[Retired] =
      Future {
        DB.localTx { s =>
          val r = AccountRetirement.retireIn(root, account.getId, contest.id, None)(s)
          done.countDown()
          release.await(60, TimeUnit.SECONDS)
          r
        }
      }

    "make a retirement wait for a round_user insert holding its lock, then refuse it" in {
      val (contest, round, _, extra, root, _) = setUp()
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
        val retiring = Future(AccountRetirement.retire(root, extra.getId, contest.id, None))
        // it waits for the account's row, which the holder share-locked
        LockWaits.rowLockWaits("users", extra.getId, Seq("X"), retiring) === "LOCK WAIT"
        release.countDown()
        Await.result(inserting, 30.seconds)
        Await.result(retiring, 30.seconds) === Left(HasRounds)
        retired(extra) must beFalse
      } finally release.countDown()
    }

    "make a retirement wait for a comment holding its lock, and never write a comment of a retired account" in {
      val (contest, round, _, extra, root, files) = setUp()
      val pageId = files.head.pageId
      val (release, held) = (new CountDownLatch(1), new CountDownLatch(1))
      val commenting = Future {
        DB.localTx { s =>
          User.lockLive(Seq(extra.getId))(s) must contain(extra.getId)
          TestData.insertComment(extra.getId, extra.fullname, round.getId, contest.id, pageId, "a comment")(s)
          held.countDown()
          release.await(60, TimeUnit.SECONDS)
        }
      }
      // the holder is let go whatever fails here: it holds its lock until then
      try {
        held.await(30, TimeUnit.SECONDS) must beTrue
        val retiring = Future(AccountRetirement.retire(root, extra.getId, contest.id, None))
        // it waits for the account's row, which the holder share-locked
        LockWaits.rowLockWaits("users", extra.getId, Seq("X"), retiring) === "LOCK WAIT"
        release.countDown()
        Await.result(commenting, 30.seconds)
        Await.result(retiring, 30.seconds) === Left(HasComments)

        // once retired: CommentJdbc.createLive writes nothing
        val other = createUsers("jury", 101)(contest, s).head
        AccountRetirement.retire(root, other.getId, contest.id, None).isRight must beTrue
        CommentJdbc.createLive(other.getId, other.fullname, round.getId, contest.id, pageId, "late") must beNone
        sql"SELECT COUNT(*) FROM comment WHERE user_id = ${other.getId}".map(_.long(1)).single() === Some(0L)
      } finally release.countDown()
    }

    "lock both accounts: of two crossed retirements, only one retires" in {
      val ac = adminContest(adminName = Some("Admin Ten"))
      val (admin, contest) = (ac.admin, ac.contest)
      val (x, y) = (person("X", Unique.email("x", "example.org"), contest.id),
        person("Y", Unique.email("y", "example.org"), contest.id))
      AccountRetirement.retire(admin, x.getId, contest.id, Some(y.getId)).isRight must beTrue
      AccountRetirement.retire(admin, y.getId, contest.id, Some(x.getId)) === Left(KeptGone)
      retired(y) must beFalse
      // at once, from two threads: one retires, the other finds its kept account retired
      val (a, b) = (person("A", Unique.email("a", "example.org"), contest.id),
        person("B", Unique.email("b", "example.org"), contest.id))
      val both = Await.result(
        Future.sequence(Seq(
          Future(AccountRetirement.retire(admin, a.getId, contest.id, Some(b.getId))),
          Future(AccountRetirement.retire(admin, b.getId, contest.id, Some(a.getId))))),
        30.seconds)
      both.count(_.isRight) === 1
      both.filter(_.isLeft) === Seq(Left(KeptGone))
      Seq(a, b).count(retired) === 1
    }

    "refuse a retirement once a juror add committed first" in {
      val (contest, round, js, extra, root, _) = setUp()
      val rebalance = new RoundRebalanceService(TestRoundServices.inlineScheduler(
        new RoundRebalanceHandler(Configuration("jobs.roundRebalance.chunkRows" -> 100))))
      val shown = rebalance.preview(round, 0L).signature
      rebalance.add(round, extra.getId, root, shown) must beAnInstanceOf[RoundRebalanceService.Queued]
      roundUsers(round.getId) must contain(extra.getId)
      AccountRetirement.retire(root, extra.getId, contest.id, None) must beOneOf(Left(HasRounds), Left(HasVotes))
      retired(extra) must beFalse
      js.size === 2
    }

    "make a juror add wait for a retirement in progress, then refuse it" in {
      val (contest, round, _, extra, root, _) = setUp()
      val rebalance = new RoundRebalanceService(TestRoundServices.inlineScheduler(
        new RoundRebalanceHandler(Configuration("jobs.roundRebalance.chunkRows" -> 100))))
      val shown = rebalance.preview(round, 0L).signature
      val (release, held) = (new CountDownLatch(1), new CountDownLatch(1))
      val retiring = retireHeld(contest, root, extra, release, held)
      // the holder is let go whatever fails here: it holds its lock until then
      try {
        held.await(30, TimeUnit.SECONDS) must beTrue
        // the membership is still there as committed: only the users row's lock stops the add
        val adding = Future(rebalance.add(round, extra.getId, root, shown))
        LockWaits.lockWait(adding) === "LOCK WAIT"
        release.countDown()
        Await.result(retiring, 30.seconds).accountId === extra.getId
        Await.result(adding, 30.seconds) === RoundRebalanceService.Refused(
          JobError(RoundRebalanceHandler.NotJurorKey, Seq(extra.getId.toString)))
        roundUsers(round.getId) must not(contain(extra.getId))
        retired(extra) must beTrue
      } finally release.countDown()
    }

    "make a round creation wait for a retirement in progress, then leave the retired account out" in {
      val (contest, _, js, extra, root, _) = setUp()
      val (release, held) = (new CountDownLatch(1), new CountDownLatch(1))
      val retiring = retireHeld(contest, root, extra, release, held)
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

  def roundOf(contestId: Long): Round =
    TestData.insertRound(Round(None, 1, Some("R"), contestId, rates = Round.binaryRound, active = true))

  def image(): Image = {
    val page = Unique.pageIds(1).head
    val i = Image(page, s"File:Retire$page.jpg", None, None, 640, 480, None)
    TestData.insertImages(Seq(i))
    i
  }
}
