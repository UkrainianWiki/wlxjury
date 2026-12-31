package controllers
package account.members.roles

import LastAdminGuardFixture.{admin, dropped, invitation, role}
import db.scalikejdbc.{AccountTokenJdbc, PasswordUse, User, UserContestJdbc}
import scalikejdbc.DBSession
import services.AccountTokenService
import testkit.Fixtures.verifiedRoot
import testkit.LogCapture
import testkit.{AccountTestSupport, ScopedDbSpec}
import testkit.{TestData, Unique}

/** The last-admin guard on the database alone, without the Play app: an invitation's role does not demote the
  * contest's last admin when accepted through a Google or Wikimedia sign-in ([[AccountTokenService.acceptByProvider]])
  * or when root sets their password with it pending ([[AccountTokenService.setPasswordByAdmin]]). Edit user's role
  * change and the invitation accepted through its page stay in [[LastAdminGuardSpec]].
  */
class LastAdminGuardDbSpec extends ScopedDbSpec with AccountTestSupport {

  "an invitation's role" should {

    "not demote the last admin through a Google or Wikimedia acceptance (acceptByProvider)" in {
      val c = newContest()
      // no password: the provider's verified address accepts the link
      val b = account(Unique.email("b"), c.id, User.ADMIN_ROLE, password = None)
      invitation(b, "jury", b, c.getId)
      val (accepted, log) = accountLog(LogCapture.ids(contests = c.id, accounts = b.id))(
        AccountTokenService.acceptByProvider[String](b.getId, b.email)((_, _) => Right(()))
      )
      (accepted must beRight) and (role(b, c.getId) === Some(User.ADMIN_ROLE)) and (dropped(log, b, c.getId) must beTrue)
    }

    "not demote the last admin when root sets their password with the invitation pending (setPasswordByAdmin)" in {
      val c = newContest()
      val b = admin(Unique.email("b"), c.getId, verified = false)
      invitation(b, "jury", b, c.getId)
      val (set, log) = accountLog(LogCapture.ids(contests = c.id, accounts = b.id))(
        AccountTokenService.setPasswordByAdmin(verifiedRoot(), b.getId, c.id,
          hash("a new secret 1"), wikimediaSignIn = false, passwords = PasswordUse.On)
      )
      (set must beRight) and (role(b, c.getId) === Some(User.ADMIN_ROLE)) and (dropped(log, b, c.getId) must beTrue)
    }
  }
}

/** The accounts, invitations and reads [[LastAdminGuardSpec]] and [[LastAdminGuardDbSpec]] share. */
private[members] object LastAdminGuardFixture extends AccountTestSupport {

  def admin(email: String, contestId: Long, verified: Boolean = true): User =
    account(email, Some(contestId), User.ADMIN_ROLE, verified = verified)

  def role(u: User, contestId: Long)(
      implicit session: DBSession): Option[String] = UserContestJdbc.find(u.getId, contestId).map(_.role)

  /** A pending invitation of `u` into the contest with the role, sent by `by`: its token. */
  def invitation(u: User, role: String, by: User, contestId: Long): String =
    TestData.createLink(u.getId, AccountTokenJdbc.Invitation, u.email, Some(contestId), Some(role), by.id)._2

  def dropped(log: Seq[String], u: User, contestId: Long): Boolean =
    log.exists(l =>
      l.startsWith("invitation_role_dropped reason=last_admin") && l.contains(s"accountId=${u.getId}") &&
        l.contains(s"contestId=$contestId"))
}
