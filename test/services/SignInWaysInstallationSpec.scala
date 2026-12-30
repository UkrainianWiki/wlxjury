package services

import db.scalikejdbc.{AccountTokenJdbc, PasswordUse, SeriesAdminJdbc, User, UserIdentity, UserIdentityJdbc}
import scalikejdbc._
import services.oauth.OAuthProviders.{All, Google, Wikimedia}
import services.series.ContestSeries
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

    "be of the series admins with a live grant too, who sign in without a membership" in {
      val root = TestData.createRoot()
      link(root, Google)
      def series(): Long =
        ContestSeries.createSeriesTx(Unique.name("Series"), Some("wlm"), Some(Unique.name("Land")), None, root.getId)
          .toOption.get
      def holder(of: Long): (User, Long) = {
        val user = member(Some(TestPasswords.secretHash))
        (user, SeriesAdminJdbc.create(of, user.getId, 2024, root.getId, None))
      }
      val Seq(live, retired) = Seq.fill(2)(series())
      holder(live)
      link(holder(live)._1, Google)
      SeriesAdminJdbc.revoke(Seq(holder(live)._2), root.getId, byRoot = true)
      holder(retired)
      sql"UPDATE series SET retired_at = NOW(3) WHERE id = $retired".update.apply()

      SignInWays.leftOutOfInstallation(All) === 1
    }
  }

  "a legacy hash" should {
    val legacy = "0123456789abcdef0123456789abcdef0123456"

    /** `answer` while the grace period runs, and after its end (put back then). */
    def aroundItsEnd[A](answer: => A): (A, A) = {
      def endsIn(at: SQLSyntax) =
        sql"UPDATE legacy_password_retirement SET retire_at = NOW(3) + INTERVAL $at WHERE id = 1".update.apply()
      val during = answer
      endsIn(sqls"-1 DAY")
      try (during, answer)
      finally endsIn(sqls"3 MONTH")
    }

    "be a password to sign in with only during its grace period" in {
      val Seq(contest, other) = newContests(2).map(_.getId)
      val user = member(Some(legacy + "7"), contest -> "jury")
      val elsewhere = member(Some(legacy + "8"), contest -> "jury", other -> "jury")
      aroundItsEnd(SignInWays.leftOut(contest, All, PasswordUse.On).map(l => l.user.getId -> l.hasPassword)) ===
        ((Seq(user.getId -> true), Seq(user.getId -> false, elsewhere.getId -> false)))
    }

    "be usable just as long, asked of one account, of a list or for a sign-in" in {
      val user = member(Some(legacy + "7"), newContests(1).head.getId -> "jury")
      aroundItsEnd((PasswordUse.On.usable(user), PasswordUse.On.usableAmong(Seq(user)).nonEmpty,
        User.usableHash(user, PasswordUse.On).nonEmpty)) === (((true, true, true), (false, false, false)))
    }

    "make an invitation to share needless just as long" in {
      val contest = newContests(1).head.getId
      val user = member(Some(legacy + "7"), contest -> "jury")
      sql"UPDATE users SET email_verified_at = NOW(3) WHERE id = ${user.getId}".update.apply()
      val (root, account) = (TestData.createRoot(), User.findById(user.getId).get)
      def refusal() = ShareLinkService.mayCreate(root, account, AccountTokenJdbc.Invitation, Some(contest),
        wikimediaSignIn = false, passwords = PasswordUse.On)
      def listed() = ShareLinkService.mayCreateFor(root, Seq(account), AccountTokenJdbc.Invitation, Some(contest),
        wikimediaSignIn = false, passwords = PasswordUse.On)
      aroundItsEnd((refusal(), listed())) ===
        (((Some(ShareLinkService.NotNeeded), Set.empty[Long]), (None, Set(user.getId))))
    }
  }
}
