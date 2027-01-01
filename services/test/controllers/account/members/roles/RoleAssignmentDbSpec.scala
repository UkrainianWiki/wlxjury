package controllers
package account.members.roles

import RoleAssignmentFixture.{member, root, setRootRaw, state}
import db.scalikejdbc.{User, UserIdentity, UserIdentityJdbc}
import scalikejdbc._
import testkit.{ScopedDbSpec, TestData, Unique}

import java.time.ZonedDateTime

/** Root written under the rows' locks ([[User.setRootLocked]]) on the database alone, without the Play app: two
  * roots taking each other's root, an actor no longer root, L2 as it holds when written, and a deleted account. The
  * pages and the `/users/save` examples stay in [[RoleAssignmentSpec]].
  */
class RoleAssignmentDbSpec extends ScopedDbSpec {

  "User.setRootLocked (root written under the rows' locks)" should {
    "leave a root when two roots take each other's root (the second one's is refused)" in {
      val boss = root(Unique.email("boss"))
      val chief = root(Unique.email("chief"))
      // both forms checked; chief's write commits first, then boss's finds boss no longer root
      (User.setRootLocked(chief, boss.getId, root = false) === Right(true)) and
        (User.setRootLocked(boss, chief.getId, root = false) === Left("root.changed.meanwhile")) and
        (User.findById(chief.getId).map(_.isRoot) === Some(true)) and
        (User.findById(boss.getId).map(_.isRoot) === Some(false))
    }

    "clear the trials of a root it takes root from, so that root granted again starts with none" in {
      val boss = root(Unique.email("boss"))
      val chief = root(Unique.email("chief"))
      def flags(u: User) = sql"SELECT feature_flags FROM users WHERE id = ${u.getId}".map(_.string(1)).single.apply()
      val set = User.setFeatureFlag(chief.getId, FeatureFlag.ShowEarlier, on = true) &&
        User.setFeatureFlag(boss.getId, FeatureFlag.ShowEarlier, on = true)
      val revoked = User.setRootLocked(boss, chief.getId, root = false)
      val afterRevoke = flags(chief)
      // L2 for the grant: a verified email
      sql"UPDATE users SET email_verified_at = NOW(3) WHERE id = ${chief.getId}".update.apply()
      val granted = User.setRootLocked(boss, chief.getId, root = true)
      (set must beTrue) and (revoked === Right(true)) and (afterRevoke === Some("")) and (granted === Right(true)) and
        (flags(chief) === Some("")) and (User.findById(chief.getId).map(_.featureFlags) === Some(Set.empty)) and
        // the actor's own, and a grant's, untouched
        (flags(boss) === Some("show_earlier"))
    }

    "refuse an actor no longer root, and root's own change" in {
      val boss = root(Unique.email("boss"))
      val chief = root(Unique.email("chief"))
      val third = root(Unique.email("third"))
      setRootRaw(boss.getId, root = false)
      (User.setRootLocked(boss, chief.getId, root = false) === Left("root.changed.meanwhile")) and
        (User.setRootLocked(chief, chief.getId, root = false) === Left("root.changed.meanwhile")) and
        (User.findById(chief.getId).map(_.isRoot) === Some(true)) and
        (User.findById(third.getId).map(_.isRoot) === Some(true))
    }

    "refuse a root whose sessions ended since the request was checked, until they sign in again" in {
      val boss = root(Unique.email("boss"))
      val chief = root(Unique.email("chief"))
      User.endSessionsIn(boss.getId)
      (User.setRootLocked(boss, chief.getId, root = false) === Left("root.changed.meanwhile")) and
        (User.findById(chief.getId).map(_.isRoot) === Some(true)) and
        (User.setRootLocked(User.findById(boss.getId).get, chief.getId, root = false) === Right(true))
    }

    "grant root only where L2 holds when written: not after a password set unverified the email" in {
      val boss = root(Unique.email("boss"))
      val verified = member(Unique.email("verified"))
      val inviteeEmail = Unique.email("invitee")
      val invitee = TestData.createAccount(User(inviteeEmail, inviteeEmail, None, Set.empty, None))
      val unverified = member(Unique.email("set"))
      // as an admin's set password does, after the form's check
      sql"UPDATE users SET email_verified_at = NULL WHERE id = ${unverified.getId}".update.apply()
      (User.setRootLocked(boss, unverified.getId, root = true) === Left("root.needs.verified.email")) and
        (User.findById(unverified.getId).map(_.isRoot) === Some(false)) and
        (User.setRootLocked(boss, verified.getId, root = true) === Right(true)) and
        (User.setRootLocked(boss, invitee.getId, root = true) === Right(true)) and
        // already as asked: nothing written
        (User.setRootLocked(boss, verified.getId, root = true) === Right(false))
    }

    "change nothing once the account's email is no longer the one the page showed" in {
      val boss = root(Unique.email("boss"))
      val (shown, moved) = (Unique.email("shown"), Unique.email("moved"))
      val invitee = TestData.createAccount(User(shown, shown, None, Set.empty, None))
      sql"UPDATE users SET email = $moved WHERE id = ${invitee.getId}".update.apply()
      (User.setRootLocked(boss, invitee.getId, root = true, shownEmail = Some(shown)) ===
        Left("user.email.changed.meanwhile")) and
        (User.findById(invitee.getId).map(_.isRoot) === Some(false)) and
        (User.setRootLocked(boss, invitee.getId, root = true, shownEmail = Some(moved)) === Right(true))
    }

    "grant none to an account held through a provider with nothing verified, until its email is" in {
      val boss = root(Unique.email("boss"))
      // as a shared link accepted with Google leaves it: no password, the address and the wiki account unproven
      val email = Unique.email("held")
      val held = TestData.createAccount(User(email, email, None, Set.empty, None,
        wikiAccount = Some(Unique.wikiName("Held"))))
      UserIdentityJdbc.create(UserIdentity("google", s"g${Unique.tag()}", held.getId))
      User.setRootLocked(boss, held.getId, root = true) === Left("root.needs.verified.email")
      User.findById(held.getId).map(_.isRoot) === Some(false)

      // unlinked by its holder, who stays signed in
      UserIdentityJdbc.deleteByUser(held.getId) === 1
      User.setRootLocked(boss, held.getId, root = true) === Left("root.needs.verified.email")
      User.findById(held.getId).map(_.isRoot) === Some(false)

      // a verified wiki account may be the holder's own: it says nothing about the address on the account
      held.wikiAccount.foreach(User.verifyWikiAccount(held.getId, _))
      User.setRootLocked(boss, held.getId, root = true) === Left("root.needs.verified.email")
      User.findById(held.getId).map(_.isRoot) === Some(false)

      // a mailed link accepted
      sql"UPDATE users SET email_verified_at = NOW(3) WHERE id = ${held.getId}".update.apply()
      User.setRootLocked(boss, held.getId, root = true) === Right(true)
      User.findById(held.getId).map(_.isRoot) === Some(true)
    }

    "grant root to an account without an email held through a provider, once its wiki account is verified" in {
      val boss = root(Unique.email("boss"))
      val held = TestData.createAccount(User("Held", "", None, Set.empty, None,
        wikiAccount = Some(Unique.wikiName("Held"))))
      UserIdentityJdbc.create(UserIdentity("wikimedia", s"w${Unique.tag()}", held.getId))
      User.setRootLocked(boss, held.getId, root = true) === Left("root.needs.verified.email")

      held.wikiAccount.foreach(User.verifyWikiAccount(held.getId, _))
      User.setRootLocked(boss, held.getId, root = true) === Right(true)
      User.findById(held.getId).map(_.isRoot) === Some(true)
    }

    "grant no root to a deleted account" in {
      val boss = root(Unique.email("boss"))
      val gone = member(Unique.email("gone"))
      sql"UPDATE users SET deleted_at = NOW() WHERE id = ${gone.getId}".update.apply()
      (User.setRootLocked(boss, gone.getId, root = true) === Left("root.changed.meanwhile")) and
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
