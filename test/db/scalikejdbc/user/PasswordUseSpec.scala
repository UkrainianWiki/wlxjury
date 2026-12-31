package db.scalikejdbc
package user

import org.specs2.matcher.MatchResult
import scalikejdbc._
import services.PasswordHasher
import testkit.{ScopedDbSpec, TestData, TestPasswords, Unique}

/** Whether an account may use a password ([[PasswordUse]]): by the installation's switch and by the switches of the
  * contests it is an active member of or invited into.
  */
class PasswordUseSpec extends ScopedDbSpec {

  private def contest(on: Boolean): Long = {
    val id = newContest().getId
    if (!on) ContestJuryJdbc.setPasswordsOn(id, on = false)
    id
  }

  /** A member of each contest with its role. */
  private def member(memberships: (Long, String)*): User = TestData.memberOf(Unique.email("member"), memberships: _*)

  /** Invites the account to its present address; the invitation's id. Without a role it goes to somebody who is a
    * member already, and gives no membership.
    */
  private def invite(account: User, contestId: Long, role: Option[String] = Some("jury")): Long =
    TestData.createLink(account.getId, AccountTokenJdbc.Invitation, account.email, Some(contestId), role)._1

  /** `allowed` and `allowedAmong` both answer `expected` for the account, and no while the installation is off. */
  private def answers(account: User, expected: Boolean): MatchResult[Any] = {
    val id = account.getId
    (PasswordUse.On.allowed(id) === expected) and
      (PasswordUse.On.allowedAmong(Seq(id)) === Set(id).filter(_ => expected)) and
      (PasswordUse.Off.allowed(id) must beFalse) and (PasswordUse.Off.allowedAmong(Seq(id)) must beEmpty)
  }

  "an account" should {

    "be allowed in no contest" in answers(member(), expected = true)

    "be allowed in one contest that is on" in answers(member(contest(on = true) -> "jury"), expected = true)

    "not be allowed in one contest that is off, whatever its access role" in {
      val off = contest(on = false)
      User.ACCESS_ROLES.toSeq.map(role => answers(member(off -> role), expected = false)).reduce(_ and _)
    }

    "be allowed in two, one on and one off" in
      answers(member(contest(on = true) -> "jury", contest(on = false) -> "admin"), expected = true)

    "not be allowed in two, both off" in
      answers(member(contest(on = false) -> "jury", contest(on = false) -> "jury"), expected = false)

    "not be allowed in one that is off by a role without access in one that is on" in {
      val (off, on) = (contest(on = false), contest(on = true))
      User.INACTIVE_ROLES.toSeq.map(role => answers(member(off -> "jury", on -> role), expected = false))
        .reduce(_ and _)
    }

    "be allowed with only a role without access in one that is off: it is in no contest" in {
      val off = contest(on = false)
      User.INACTIVE_ROLES.toSeq.map(role => answers(member(off -> role), expected = true)).reduce(_ and _)
    }

    "be allowed in one that is off and one that is on but retired" in {
      val retired = contest(on = true)
      sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = $retired".update.apply()
      answers(member(contest(on = false) -> "jury", retired -> "jury"), expected = true)
    }

    "be allowed in one that is off while a live invitation into one that is on waits" in {
      val account = member(contest(on = false) -> "jury")
      invite(account, contest(on = true))
      answers(account, expected = true)
    }

    "not be allowed by that invitation once used, revoked, expired or sent to a former address" in {
      val (off, on) = (contest(on = false), contest(on = true))
      def ended(end: (User, Long) => Unit) = {
        val account = member(off -> "jury")
        val invitation = invite(account, on)
        val before = PasswordUse.On.allowed(account.getId)
        end(account, invitation)
        (before must beTrue) and answers(account, expected = false)
      }
      ended((_, id) => AccountTokenJdbc.markUsed(id): Unit) and
        ended((account, _) => AccountTokenJdbc.revokeInvitations(account.getId, on): Unit) and
        ended((_, id) =>
          sql"UPDATE account_token SET expires_at = NOW(3) - INTERVAL 1 SECOND WHERE id = $id".update.apply(): Unit) and
        ended((account, _) =>
          sql"UPDATE users SET email = ${Unique.email("new")} WHERE id = ${account.getId}".update.apply(): Unit)
    }

    "not be allowed by a live link of another purpose into one that is on" in {
      val account = member(contest(on = false) -> "jury")
      TestData.createLink(account.getId, AccountTokenJdbc.PasswordReset, account.email, Some(contest(on = true)))
      answers(account, expected = false)
    }

    "not be allowed in no contest with a live invitation into one that is off" in {
      val account = member()
      invite(account, contest(on = false))
      answers(account, expected = false)
    }

    "not be allowed in one that is off by an invitation without a role into one that is on" in {
      val account = member(contest(on = false) -> "jury")
      invite(account, contest(on = true), role = None)
      answers(account, expected = false)
    }

    "be allowed in no contest with an invitation without a role into one that is off" in {
      val account = member()
      invite(account, contest(on = false), role = None)
      answers(account, expected = true)
    }

    "count a live invitation when neither it nor the account has an address" in {
      val wikiAccount = Some(Unique.wikiName("NoAddress"))
      val account = TestData.createAccount(User(Unique.name("No address"), "", wikiAccount = wikiAccount))
      invite(account, contest(on = false))
      answers(account, expected = false)
    }

    "be allowed as root, a member of one that is off" in {
      val root = TestData.createRoot()
      TestData.addMembership(root.getId, contest(on = false), "jury")
      answers(root, expected = true)
    }
  }

  "allowedAmong" should {
    "tell the accounts apart, and take none" in {
      val (off, on) = (contest(on = false), contest(on = true))
      val Seq(in, out, both) = Seq(member(on -> "jury"), member(off -> "jury"), member(on -> "jury", off -> "jury"))
        .map(_.getId)
      (PasswordUse.On.allowedAmong(Seq(in, out, both, in)) === Set(in, both)) and
        (PasswordUse.On.allowedAmong(Nil) must beEmpty)
    }
  }

  "usable" should {
    "need a usable hash and an account that may use it" in {
      val (off, on) = (contest(on = false), contest(on = true))
      def account(hash: Option[String], contestId: Long) = {
        val created = TestData.createAccount(User("A", Unique.email("a"), password = hash))
        TestData.addMembership(created.getId, contestId, "jury")
        User.findById(created.getId).get
      }
      val hash = Some(TestPasswords.secretHash)
      (PasswordUse.On.usable(account(hash, on)) must beTrue) and
        (PasswordUse.On.usable(account(hash, off)) must beFalse) and
        (PasswordUse.Off.usable(account(hash, on)) must beFalse) and
        (PasswordUse.On.usable(account(Some(PasswordHasher.RetiredLegacy), on)) must beFalse) and
        (PasswordUse.On.usable(account(None, on)) must beFalse)
    }
  }

  "a contest's switch" should {

    "be on in a new contest, tell whether it changed, and be none for no contest" in {
      val id = newContest().getId
      def set(on: Boolean) = ContestJuryJdbc.setPasswordsOn(id, on)
      (ContestJuryJdbc.passwordsOn(id) === Some(true)) and (set(true) must beFalse) and
        (set(false) must beTrue) and (ContestJuryJdbc.passwordsOn(id) === Some(false)) and
        (set(false) must beFalse) and (set(true) must beTrue) and
        (ContestJuryJdbc.passwordsOn(id) === Some(true)) and
        (ContestJuryJdbc.passwordsOn(-1L) must beNone) and (ContestJuryJdbc.setPasswordsOn(-1L, on = false) must beFalse)
    }

    "leave the members' hashes as they are, off and on again" in {
      val id = newContest().getId
      val account = TestData.member(Unique.email("kept"), "jury", id)
      def stored = sql"SELECT HEX(password) FROM users WHERE id = ${account.getId}".map(_.string(1)).single()
      val before = stored
      ContestJuryJdbc.setPasswordsOn(id, on = false)
      val off = stored
      ContestJuryJdbc.setPasswordsOn(id, on = true)
      (before must beSome) and (off === before) and (stored === before)
    }
  }
}
