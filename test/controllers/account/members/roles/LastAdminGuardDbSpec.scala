package controllers
package account.members.roles

import LastAdminGuardFixture.{admin, dropped, invitation, role}
import db.scalikejdbc.{AccountTokenJdbc, User, UserContestJdbc}
import scalikejdbc.DBSession
import services.AccountTokenService
import testkit.Fixtures.verifiedRoot
import testkit.TestData
import testkit.{AccountTestSupport, DbSpec}

/** The last-admin guard on the database alone, without the Play app: an invitation's role does not demote the
  * contest's last admin when accepted through a Google or Wikimedia sign-in ([[AccountTokenService.acceptByProvider]])
  * or when root sets their password with it pending ([[AccountTokenService.setPasswordByAdmin]]). Edit user's role
  * change and the invitation accepted through its page stay in [[LastAdminGuardSpec]].
  */
class LastAdminGuardDbSpec extends DbSpec with AccountTestSupport {

  "an invitation's role" should {

    "not demote the last admin through a Google or Wikimedia acceptance (acceptByProvider)" in {
      createContests(10)
      // no password: the provider's verified address accepts the link
      val b = account("b@example.com", Some(10), User.ADMIN_ROLE, password = None)
      invitation(b, "jury", b)
      val (accepted, log) = accountLog(AccountTokenService.acceptByProvider[String](b.getId, b.email)((_, _) => Right(())))
      (accepted must beRight) and (role(b) === Some(User.ADMIN_ROLE)) and (dropped(log, b) must beTrue)
    }

    "not demote the last admin when root sets their password with the invitation pending (setPasswordByAdmin)" in {
      createContests(10)
      val b = admin("b@example.com", verified = false)
      invitation(b, "jury", b)
      val (set, log) = accountLog(AccountTokenService.setPasswordByAdmin(verifiedRoot(), b.getId, Some(10),
        hash("a new secret 1"), wikimediaSignIn = false))
      (set must beRight) and (role(b) === Some(User.ADMIN_ROLE)) and (dropped(log, b) must beTrue)
    }
  }
}

/** The accounts, invitations and reads [[LastAdminGuardSpec]] and [[LastAdminGuardDbSpec]] share. */
private[members] object LastAdminGuardFixture extends AccountTestSupport {

  def admin(email: String, contestId: Long = 10, verified: Boolean = true): User =
    account(email, Some(contestId), User.ADMIN_ROLE, verified = verified)

  def role(u: User, contestId: Long = 10)(
      implicit session: DBSession): Option[String] = UserContestJdbc.find(u.getId, contestId).map(_.role)

  /** A pending invitation of `u` into contest 10 with the role, sent by `by`: its token. */
  def invitation(u: User, role: String, by: User, contestId: Long = 10): String =
    TestData.createLink(u.getId, AccountTokenJdbc.Invitation, u.email, Some(contestId), Some(role), by.id)._2

  def dropped(log: Seq[String], u: User, contestId: Long = 10): Boolean =
    log.exists(l =>
      l.startsWith("invitation_role_dropped reason=last_admin") && l.contains(s"accountId=${u.getId}") &&
        l.contains(s"contestId=$contestId"))
}
