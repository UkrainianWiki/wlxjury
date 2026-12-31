package controllers
package account.members

import db.scalikejdbc.{AccountTokenJdbc, ApiTokenJdbc, PasswordUse, User}
import scalikejdbc._
import services.PasswordSignIn
import services.{AccountTokenService, ApiTokenService}
import testkit.{AccountTestSupport, ScopedDbSpec}
import testkit.{TestData, Unique}

/** The fixes of S2's independent review that hold on the database alone, without the Play app: a session ended
  * by a change of wiki account or email, an API token refused for an ended session, sessions resolved by the exact
  * wiki name, auth versions, sign-in by a wiki account with underscores, and the pending invitations listed. The
  * examples through a request, a controller or the app's mailer stay in [[AccountReviewFixesSpec]]; the first root's
  * auth version, on a database without accounts, in [[FirstRootAuthVersionSpec]].
  */
class AccountReviewFixesDbSpec extends ScopedDbSpec with AccountTestSupport {

  "H2: a session" should {
    "end when an admin changes the account's wiki account or email" in {
      val name = Unique.wikiName("Name")
      val user = account(Unique.email("user"), None, "no", wikiAccount = Some(name))
      User.setWikiAccount(user.getId, Some(name)) // unchanged: nothing ends
      User.findById(user.getId).get.authVersion === 0
      User.setWikiAccount(user.getId, Some(Unique.wikiName("Other name")))
      User.findById(user.getId).get.authVersion === 1
      User.setEmail(user.getId, Unique.email("user2"), verified = false)
      User.findById(user.getId).get.authVersion === 2
    }
  }

  "L1: an API token" should {
    "not be created for a session an accepted link has ended" in {
      val user = account(Unique.email("user"), None, "no", verified = true)
      sql"UPDATE users SET auth_version = 5 WHERE id = ${user.getId}".update.apply()
      ApiTokenService.createOnce(user, "stale", Some(30), "nonce-1") === ApiTokenService.CreateOutcome.SessionEnded
      ApiTokenService.createOnce(user.copy(authVersion = 5), "fresh", Some(30), "nonce-2") must
        beAnInstanceOf[ApiTokenService.CreateOutcome.Created]
      ApiTokenJdbc.findByUser(user.getId).map(_.name) === Seq("fresh")
    }
  }

  "the follow-up review" should {
    "resolve a session by its exact wiki name: renaming a near-duplicate never moves an old cookie to another account" in {
      val (spaced, underscored) = { val n = Unique.wikiName("Foo bar"); (n, n.replace(' ', '_')) }
      val a = account(Unique.email("a"), None, "no", verified = true, wikiAccount = Some(underscored))
      val b = account(Unique.email("b"), None, "no", verified = true, wikiAccount = Some(spaced))
      Secured.sessionUser(underscored, None, None, None).flatMap(_.id) === a.id
      User.setWikiAccount(a.getId, Some(Unique.wikiName("Renamed")))
      Secured.sessionUser(underscored, None, None, None) must beNone
      Secured.sessionUser(spaced, None, None, None).flatMap(_.id) === b.id
    }

    "keep auth versions within an Int" in {
      (1 to 1000).map(_ => User.newAuthVersion()).forall(v => v > 0 && v <= (1 << 30)) must beTrue
      val user = account(Unique.email("user"), None, "no")
      sql"UPDATE users SET auth_version = 2147483646 WHERE id = ${user.getId}".update.apply()
      User.setEmail(user.getId, Unique.email("moved"), verified = false)
      User.findById(user.getId).map(_.authVersion) === Some(1)
    }
  }

  "nits" should {
    "sign in by a wiki account typed with underscores, as names are stored" in {
      val name = Unique.wikiName("Some name")
      val user = account(Unique.email("user"), None, "no", password = Some("pw-user"), verified = true,
        wikiAccount = Some(name))
      PasswordSignIn.login(name.replace(' ', '_'), "pw-user", PasswordUse.On).flatMap(_.id) === user.id
    }

    "list only pending invitations sent to the account's current address" in {
      val contest = newContest()
      val invitee = account(Unique.email("invitee"), None, "no", password = Some("pw"))
      TestData.createLink(invitee.getId, AccountTokenJdbc.Invitation, invitee.email, contest.id, Some("jury"))
      AccountTokenJdbc.pendingInvitations(contest.getId).size === 1
      User.setEmail(invitee.getId, Unique.email("moved"), verified = false)
      AccountTokenJdbc.pendingInvitations(contest.getId) must beEmpty
    }
  }
}
