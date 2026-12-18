package controllers
package account.members

import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.{AccountTokenJdbc, ApiTokenJdbc, User}
import scalikejdbc._
import services.{AccountTokenService, ApiTokenService}
import testkit.TestData
import testkit.{AccountTestSupport, DbSpec}

/** The fixes of S2's independent review that hold on the database alone, without the Play app: a session ended
  * by a change of wiki account or email, an API token refused for an ended session, sessions resolved by the exact
  * wiki name, auth versions, sign-in by a wiki account with underscores, and the pending invitations listed. The
  * examples through a request, a controller or the app's mailer stay in [[AccountReviewFixesSpec]].
  */
class AccountReviewFixesDbSpec extends DbSpec with AccountTestSupport {

  "H2: a session" should {
    "end when an admin changes the account's wiki account or email" in {
      val user = account("user@example.com", None, "no", wikiAccount = Some("Name"))
      DB.autoCommit(implicit s => User.setWikiAccount(user.getId, Some("Name"))) // unchanged: nothing ends
      User.findById(user.getId).get.authVersion === 0
      DB.autoCommit(implicit s => User.setWikiAccount(user.getId, Some("Other name")))
      User.findById(user.getId).get.authVersion === 1
      DB.autoCommit(implicit s => User.setEmail(user.getId, "user2@example.com", verified = false))
      User.findById(user.getId).get.authVersion === 2
    }
  }

  "L1: an API token" should {
    "not be created for a session an accepted link has ended" in {
      val user = account("user@example.com", None, "no", verified = true)
      DB.autoCommit(implicit s => sql"UPDATE users SET auth_version = 5 WHERE id = ${user.getId}".update.apply())
      ApiTokenService.createOnce(user, "stale", Some(30), "nonce-1") === ApiTokenService.CreateOutcome.SessionEnded
      ApiTokenService.createOnce(user.copy(authVersion = 5), "fresh", Some(30), "nonce-2") must
        beAnInstanceOf[ApiTokenService.CreateOutcome.Created]
      ApiTokenJdbc.findByUser(user.getId).map(_.name) === Seq("fresh")
    }
  }

  "the follow-up review" should {
    "resolve a session by its exact wiki name: renaming a near-duplicate never moves an old cookie to another account" in {
      val a = account("a@example.com", None, "no", verified = true, wikiAccount = Some("Foo_bar"))
      val b = account("b@example.com", None, "no", verified = true, wikiAccount = Some("Foo bar"))
      Secured.sessionUser("Foo_bar", None, None, None).flatMap(_.id) === a.id
      DB.autoCommit(implicit s => User.setWikiAccount(a.getId, Some("Renamed")))
      Secured.sessionUser("Foo_bar", None, None, None) must beNone
      Secured.sessionUser("Foo bar", None, None, None).flatMap(_.id) === b.id
    }

    "give the first root a non-zero auth version, and keep versions within an Int" in {
      PoolTxRunner.quiet.autoCommit(implicit s => User.createFirstRoot("first@example.com", hash("root-password"))).map(
        _.authVersion) must beSome(be_>(0))
      (1 to 1000).map(_ => User.newAuthVersion()).forall(v => v > 0 && v <= (1 << 30)) must beTrue
      val user = account("user@example.com", None, "no")
      DB.autoCommit(implicit s => sql"UPDATE users SET auth_version = 2147483646 WHERE id = ${user.getId}".update.apply())
      DB.autoCommit(implicit s => User.setEmail(user.getId, "moved@example.com", verified = false))
      User.findById(user.getId).map(_.authVersion) === Some(1)
    }
  }

  "nits" should {
    "sign in by a wiki account typed with underscores, as names are stored" in {
      val user = account("user@example.com", None, "no", password = Some("pw-user"), verified = true,
        wikiAccount = Some("Some name"))
      User.login("Some_name", "pw-user").flatMap(_.id) === user.id
    }

    "list only pending invitations sent to the account's current address" in {
      createContests(10)
      val invitee = account("invitee@example.com", None, "no", password = Some("pw"))
      TestData.createLink(invitee.getId, AccountTokenJdbc.Invitation, invitee.email, Some(10L), Some("jury"))
      AccountTokenJdbc.pendingInvitations(10).size === 1
      DB.autoCommit(implicit s => User.setEmail(invitee.getId, "moved@example.com", verified = false))
      AccountTokenJdbc.pendingInvitations(10) must beEmpty
    }
  }
}
