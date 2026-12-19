package controllers
package account.members.roles

import RoleAssignmentFixture.{member, root, setRootRaw, state}
import db.scalikejdbc.{User, UserContestJdbc}
import scalikejdbc._
import testkit.DbSpec
import testkit.TestData

import java.time.ZonedDateTime

/** Root written under the rows' locks ([[User.setRootLocked]]) on the database alone, without the Play app: two
  * roots taking each other's root, an actor no longer root, L2 as it holds when written, and a deleted account. The
  * pages and the `/users/save` examples stay in [[RoleAssignmentSpec]].
  */
class RoleAssignmentDbSpec extends DbSpec {

  "User.setRootLocked (root written under the rows' locks)" should {
    "leave a root when two roots take each other's root (the second one's is refused)" in {
      val boss = root("boss@example.com")
      val chief = root("chief@example.com")
      // both forms checked; chief's write commits first, then boss's finds boss no longer root
      (User.setRootLocked(chief.getId, boss.getId, root = false) === Right(true)) and
        (User.setRootLocked(boss.getId, chief.getId, root = false) === Left("root.changed.meanwhile")) and
        (User.findById(chief.getId).map(_.isRoot) === Some(true)) and
        (User.findById(boss.getId).map(_.isRoot) === Some(false))
    }

    "refuse an actor no longer root, and root's own change" in {
      val boss = root("boss@example.com")
      val chief = root("chief@example.com")
      val third = root("third@example.com")
      setRootRaw(boss.getId, root = false)
      (User.setRootLocked(boss.getId, chief.getId, root = false) === Left("root.changed.meanwhile")) and
        (User.setRootLocked(chief.getId, chief.getId, root = false) === Left("root.changed.meanwhile")) and
        (User.findById(chief.getId).map(_.isRoot) === Some(true)) and
        (User.findById(third.getId).map(_.isRoot) === Some(true))
    }

    "grant root only where L2 holds when written: not after a password set unverified the email" in {
      val boss = root("boss@example.com")
      val verified = member("verified@example.com")
      val invitee = TestData.createAccount(User("invitee@example.com", "invitee@example.com", None, Set.empty, None))
      val unverified = member("set@example.com")
      // as an admin's set password does, after the form's check
      DB.autoCommit(implicit s =>
        sql"UPDATE users SET email_verified_at = NULL WHERE id = ${unverified.getId}".update.apply())
      (User.setRootLocked(boss.getId, unverified.getId, root = true) === Left("root.needs.verified.email")) and
        (User.findById(unverified.getId).map(_.isRoot) === Some(false)) and
        (User.setRootLocked(boss.getId, verified.getId, root = true) === Right(true)) and
        (User.setRootLocked(boss.getId, invitee.getId, root = true) === Right(true)) and
        // already as asked: nothing written
        (User.setRootLocked(boss.getId, verified.getId, root = true) === Right(false))
    }

    "grant no root to a deleted account" in {
      val boss = root("boss@example.com")
      val gone = member("gone@example.com")
      DB.autoCommit(implicit s => sql"UPDATE users SET deleted_at = NOW() WHERE id = ${gone.getId}".update.apply())
      (User.setRootLocked(boss.getId, gone.getId, root = true) === Left("root.changed.meanwhile")) and
        (state()._2.find(_._1 == gone.getId) === Some(gone.getId -> false))
    }
  }
}

/** The accounts and reads [[RoleAssignmentSpec]] and [[RoleAssignmentDbSpec]] share. */
private[members] object RoleAssignmentFixture {

  def member(email: String, memberships: (Long, String)*): User = {
    // verified: a role is saved directly (an unverified account's goes through an invitation, S2)
    val created = TestData.createAccount(User(email, email, None, Set.empty, Some("hash"),
      emailVerifiedAt = Some(ZonedDateTime.now)))
    memberships.foreach { case (contest, role) => TestData.addMembership(created.getId, contest, role) }
    created
  }

  def root(email: String): User = TestData.createAccount(User(email, email, None, Set(User.ROOT_ROLE), Some("hash")))

  /** Another root's change of the account, as committed meanwhile (root is written only through
    * User.setRootLocked in the app).
    */
  def setRootRaw(id: Long, root: Boolean): Unit =
    DB.autoCommit(implicit s => sql"UPDATE users SET is_root = $root WHERE id = $id".update.apply())

  /** Every membership and every account's root flag: what a refused save must not change. */
  def state(): (List[(Long, Long, String)], List[(Long, Boolean)]) =
    DB.readOnly { implicit s =>
      (
        sql"SELECT user_id, contest_id, role FROM user_contest ORDER BY user_id, contest_id"
          .map(rs => (rs.long(1), rs.long(2), rs.string(3))).list(),
        sql"SELECT id, is_root FROM users ORDER BY id".map(rs => (rs.long(1), rs.boolean(2))).list())
    }
}
