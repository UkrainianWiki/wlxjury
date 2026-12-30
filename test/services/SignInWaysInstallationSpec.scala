package services

import db.scalikejdbc.{PasswordUse, User, UserIdentity, UserIdentityJdbc}
import scalikejdbc._
import services.oauth.OAuthProviders.{All, Google, Wikimedia}
import testkit.{CleanTablesEachExample, DbSpec, SerialGroup, TestData, TestPasswords, Unique}

/** What [[SignInWays]] reads of the whole installation: the accounts its switched-off passwords would leave out, and
  * the end of the legacy hashes' grace period. The rest is [[SignInWaysSpec]]'s.
  */
class SignInWaysInstallationSpec extends DbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "moves the one row of the legacy hashes' grace period, and empties the tables before each example"

  override protected def cleanTablesReason: String =
    "the count is of every account of the installation"

  private def member(password: Option[String], memberships: (Long, String)*): User = {
    val user = TestData.createAccount(User("Member", Unique.email("member"), password = password))
    memberships.foreach { case (id, role) => TestData.addMembership(user.getId, id, role) }
    user
  }

  private def link(user: User, provider: String): Unit =
    UserIdentityJdbc.create(UserIdentity(provider, s"$provider${Unique.tag()}", user.getId))

  "the installation's count" should {

    "be of root and the active members without a linked account, whatever their password and contests" in {
      val Seq(a, b) = newContests(2).map(_.getId)
      val password = Some(TestPasswords.secretHash)
      member(password, a -> "jury", b -> "jury")
      member(None, a -> "organizer")
      TestData.createRoot()
      link(member(password, a -> "jury"), Google)
      link(TestData.createRoot(), Wikimedia)
      // signs in with Wikimedia by their wiki account
      val added = TestData.createAccount(User("Added", "", wikiAccount = Some(Unique.wikiName("Added"))))
      TestData.addMembership(added.getId, a, "jury")
      // neither root nor an active member anywhere, or deleted
      member(password)
      User.INACTIVE_ROLES.foreach(role => member(password, a -> role))
      val deleted = member(password, a -> "jury")
      sql"UPDATE users SET deleted_at = NOW(3) WHERE id = ${deleted.getId}".update.apply()

      (SignInWays.leftOutOfInstallation(All) === 3) and (SignInWays.leftOutOfInstallation(Seq(Google)) === 5) and
        (SignInWays.leftOutOfInstallation(Nil) === 6)
    }
  }

  "a legacy hash" should {
    "be a password to sign in with only during its grace period" in {
      val Seq(contest, other) = newContests(2).map(_.getId)
      val user = member(Some("0123456789abcdef0123456789abcdef01234567"), contest -> "jury")
      val elsewhere = member(Some("0123456789abcdef0123456789abcdef01234568"), contest -> "jury", other -> "jury")
      def leftOut() = SignInWays.leftOut(contest, All, PasswordUse.On).map(l => l.user.getId -> l.hasPassword)
      def graceEnds(at: SQLSyntax) =
        sql"UPDATE legacy_password_retirement SET retire_at = NOW(3) + INTERVAL $at WHERE id = 1".update.apply()
      val during = leftOut()
      graceEnds(sqls"-1 DAY")
      val after =
        try leftOut()
        finally graceEnds(sqls"3 MONTH")
      (during === Seq(user.getId -> true)) and
        (after === Seq(user.getId -> false, elsewhere.getId -> false))
    }
  }
}
