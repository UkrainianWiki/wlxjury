package controllers
package account.members.roles

import RemoveMemberFixture.{admin, changes, invitation, liveLinks, placeholder, retired, role}
import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, Image}
import scalikejdbc._
import services.MembershipRemoval._
import services.{MembershipRemoval, TestRoundServices}
import testkit.TestData
import testkit.{AccountTestSupport, DbSpec}

import java.util.concurrent.CountDownLatch
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

/** Removing a person from a contest on the database alone, without the Play app ([[MembershipRemoval]]): two admins
  * removing each other at once, a round job queued while a placeholder's removal retires it, and the races with a
  * round creation. Who may remove whom, the refusals, the page and the POST stay in [[RemoveMemberSpec]].
  */
class RemoveMemberDbSpec extends DbSpec with AccountTestSupport {

  private implicit val autoSession: DBSession = AutoSession

  "removing a member [D1, D6]" should {

    "refuse the second of two admins removing each other at once: it waits, then finds the last admin [D2, D8]" in {
      createContests(10)
      val (a, b) = (admin("a@example.com"), admin("b@example.com"))
      val (release, held) = (new CountDownLatch(1), new CountDownLatch(1))
      val first = Future {
        DB.localTx { s =>
          val r = MembershipRemoval.removeIn(a, b.getId, 10)(s)
          held.countDown()
          release.await()
          r
        }
      }
      held.await()
      val second = Future(MembershipRemoval.remove(b, a.getId, 10))
      val waited = LockWaits.lockWait(second)
      release.countDown()
      Await.result(first, 30.seconds)
      (waited === "LOCK WAIT") and (Await.result(second, 30.seconds) === Left(LastAdmin)) and
        (role(a) must beSome("admin")) and (role(b) must beNone)
    }
  }

  "a placeholder with work elsewhere, and a round job queued during the removal" should {

    "refuse as a round job, writing nothing, when the placeholder's retirement finds a job queued after the rules' read" in {
      createContests(10)
      val a = admin("a@example.com")
      val p = placeholder("Raced Wiki")
      val link = invitation(p, 10, AccountTokenJdbc.PasswordReset)
      val (release, held) = (new CountDownLatch(1), new CountDownLatch(1))
      // holds the password link's row: the removal reads its rules, then waits to revoke it
      val holding = Future {
        DB.localTx { s =>
          s.single("SELECT id FROM account_token WHERE id = ? FOR UPDATE", link)(_.long(1))
          held.countDown()
          release.await()
        }
      }
      held.await()
      val (removing, log) = {
        val f = Future(accountLog(MembershipRemoval.remove(a, p.getId, 10)))
        val waited = LockWaits.lockWait(f)
        sql"""INSERT INTO job (kind, contest_id, status, params, state)
              VALUES (${services.distribution.RoundDistributionHandler.Kind}, 10, 'running', '{}', '{}')""".update()
        release.countDown()
        Await.result(holding, 30.seconds)
        val (result, lines) = Await.result(f, 30.seconds)
        ((waited, result), lines)
      }
      (removing === ("LOCK WAIT" -> Left(RoundJob))) and (role(p) must beSome("jury")) and (retired(p) must beFalse) and
        (liveLinks(p) === 1L) and (changes(p, AccountChangeJdbc.MembershipRemoved) must beEmpty) and
        (log === Seq(
          s"membership_remove_refused accountId=${p.getId} byAccountId=${a.getId} contestId=10 reason=round_job"))
    }
  }

  "a removal and a round's jurors" should {

    def setUp(): (ContestJury, Seq[User], User, User) = {
      implicit val contest: ContestJury = createContests(10).head
      val imgs =
        (1 to 4).map(i => Image(i.toLong, s"File:Image$i.jpg", None, None, 640, 480, monumentId = Some(s"12-345-$i")))
      imageDao.batchInsert(imgs)
      CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, imgs)
      val js = createUsers("jury", 1 to 2).sortBy(_.getId)
      val extra = createUsers("jury", 100).head
      (contest, js, extra, admin("a@example.com"))
    }

    def roundUsers(roundId: Long): Seq[Long] =
      sql"SELECT user_id FROM round_user WHERE round_id = $roundId ORDER BY user_id".map(_.long(1)).list()

    def newRound(contest: ContestJury, jurors: Seq[User]): Round =
      TestRoundServices.roundService().createNewRound(
        Round(None, 0, Some("R"), contest.getId, distribution = 0, rates = Round.binaryRound, active = true),
        jurors.map(_.getId))

    "make a round creation wait for a removal in progress, then leave the removed person out" in {
      val (contest, js, extra, a) = setUp()
      val (release, held) = (new CountDownLatch(1), new CountDownLatch(1))
      val removing = Future {
        DB.localTx { s =>
          val r = MembershipRemoval.removeIn(a, extra.getId, 10)(s)
          held.countDown()
          release.await()
          r
        }
      }
      held.await()
      val creating = Future(newRound(contest, js :+ extra))
      val waited = LockWaits.lockWait(creating)
      release.countDown()
      Await.result(removing, 30.seconds).role === "jury"
      val created = Await.result(creating, 60.seconds)
      (waited === "LOCK WAIT") and (roundUsers(created.getId) === js.map(_.getId)) and (role(extra) must beNone)
    }

    "make a removal wait for a round creation holding the person's row, then refuse it" in {
      val (contest, js, extra, a) = setUp()
      val round = newRound(contest, js)
      val (release, held) = (new CountDownLatch(1), new CountDownLatch(1))
      // as every round_user writer that gives a juror tasks does: the jury membership under a shared lock, then the row
      val inserting = Future {
        DB.localTx { s =>
          User.lockLiveJurors(10, Seq(extra.getId))(s) must contain(extra.getId)
          sql"INSERT INTO round_user (round_id, user_id, role, active) VALUES (${round.getId}, ${extra.getId}, 'jury', TRUE)"
            .update.apply()(s)
          held.countDown()
          release.await()
        }
      }
      held.await()
      val removing = Future(MembershipRemoval.remove(a, extra.getId, 10))
      val waited = LockWaits.lockWait(removing)
      release.countDown()
      Await.result(inserting, 30.seconds)
      (waited === "LOCK WAIT") and (Await.result(removing, 30.seconds) === Left(Work)) and
        (role(extra) must beSome("jury"))
    }
  }
}

/** The accounts, links and reads [[RemoveMemberSpec]] and [[RemoveMemberDbSpec]] share. */
private[members] object RemoveMemberFixture extends AccountTestSupport {

  private implicit val autoSession: DBSession = AutoSession

  def admin(email: String, contestId: Long = 10): User =
    account(email, Some(contestId), User.ADMIN_ROLE, verified = true)

  def role(u: User, contestId: Long = 10): Option[String] = UserContestJdbc.find(u.getId, contestId).map(_.role)

  def changes(u: User, field: String): Seq[AccountChange] =
    AccountChangeJdbc.findByUser(u.getId, None, 50).filter(_.field == field)

  def invitation(u: User, contestId: Long, purpose: String = AccountTokenJdbc.Invitation): Long =
    AccountTokenJdbc.create(u.getId, purpose, s"hash-${u.getId}-$contestId-$purpose-${System.nanoTime()}", u.email,
      Some(contestId), Option.when(purpose == AccountTokenJdbc.Invitation)("jury"), None, 3600)

  def liveLinks(u: User): Long =
    sql"SELECT COUNT(*) FROM account_token WHERE user_id = ${u.getId} AND revoked_at IS NULL AND used_at IS NULL"
      .map(_.long(1)).single().getOrElse(0L)

  def retired(u: User): Boolean = User.findById(u.getId).exists(_.deletedAt.nonEmpty)

  def placeholder(name: String): User =
    TestData.createAccountIn(User(name, "", None, Set("jury"), None, Some(10L), wikiAccount = Some(name)))
}
