package controllers
package account.members.passwords

import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.StoredPassword
import db.scalikejdbc.{AccountTokenJdbc, PasswordUse, User, UserContest, UserContestJdbc, UserIdentity, UserIdentityJdbc}
import modules.{BlockingExecutionContext, SignInExecutionContext}
import org.apache.pekko.stream.Materializer
import play.api.mvc.{ControllerComponents, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test._
import play.api.{Application, Configuration}
import scalikejdbc._
import services.oauth.OAuthSettings
import services.{AccountTokenService, ApiTokenService, PasswordHasher}
import testkit.CsrfTestApp.{token => csrfToken, withCsrfApp}
import testkit.Fixtures.{adminContest, verifiedRoot}
import testkit.LogCapture
import testkit.SignIn._
import testkit.TestData
import testkit.{AccountTestSupport, OfflineWikiAccounts, PasswordSignIns, RecordingMail, ScopedAppDbSpec, Unique}

import scala.concurrent.Future

/** Shareable set-password links (the user, 2026-11-05): "Create a link to share" on an
  * invitation (the users page) or an account (its edit page, a reset) shows a single-use link
  * once, for the admin to pass on personally; the same kind of link as a mailed one, which it
  * replaces. Root for any account; a contest admin only for an account that is theirs alone.
  */
class ShareLinkSpec extends ScopedAppDbSpec with AccountTestSupport {

  private val LinkInPage = """/invitation/([A-Za-z0-9_-]{43})""".r

  /** The tokens of the links in a page (each once per occurrence). */
  private def linksIn(page: Future[Result])(implicit app: Application): Seq[String] = {
    implicit val mat: Materializer = app.materializer
    LinkInPage.findAllMatchIn(contentAsString(page)).map(_.group(1)).toSeq
  }

  private def shareInvitation(mail: RecordingMail, by: User, id: Long, contestId: Long, current: Option[Long] = None)(
      implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(mail).shareInvitation(id, contestId),
      FakeRequest(POST, s"/users/$id/invitation/share?contestId=$contestId").signedInAs(by,
        current.orElse(Some(contestId)))
        .withCSRFToken)
  }

  private def shareReset(mail: RecordingMail, by: User, id: Long, contestId: Option[Long])(implicit
      app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(mail).sharePasswordLink(id, contestId),
      FakeRequest(POST, s"/users/$id/password/share").signedInAs(by, contestId.orElse(by.contestId)).withCSRFToken)
  }

  private def usersPage(mail: RecordingMail, admin: User, contestId: Long)(implicit app: Application): String = {
    implicit val mat: Materializer = app.materializer
    contentAsString(call(userController(mail).users(Some(contestId)),
      FakeRequest(GET, s"/admin/users?contestId=$contestId").signedInAs(admin, Some(contestId)).withCSRFToken))
  }

  private def editPage(mail: RecordingMail, by: User, id: Long, contestId: Option[Long])(
      implicit app: Application): String = {
    implicit val mat: Materializer = app.materializer
    contentAsString(call(userController(mail).editUser(id, contestId),
      FakeRequest(GET, s"/users/edit/$id").signedInAs(by, contestId).withCSRFToken))
  }

  private def add(mail: RecordingMail, admin: User, contestId: Long, email: String, role: String = "jury")(implicit
      app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(mail).saveUser(),
      FakeRequest(POST, "/users/save").signedInAs(admin, Some(contestId)).withFormUrlEncodedBody(
        "contest" -> contestId.toString, "id" -> "0", "sendInvitation" -> "true", "fullname" -> "Person",
        "email" -> email, "roles" -> role)
        .withCSRFToken)
  }

  /** The role changed on the account's edit page, nothing mailed. */
  private def changeRole(mail: RecordingMail, admin: User, target: User, contestId: Long, role: String)(implicit
      app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(mail).saveUser(),
      FakeRequest(POST, "/users/save").signedInAs(admin, Some(contestId)).withFormUrlEncodedBody(
        "contest" -> contestId.toString, "id" -> target.getId.toString, "fullname" -> target.fullname,
        "email" -> target.email, "roles" -> role)
        .withCSRFToken)
  }

  private def accept(token: String, password: String)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(loginController(new RecordingMail).acceptInvitation(),
      FakeRequest(POST, "/invitation")
        .withFormUrlEncodedBody("token" -> token, "password" -> password, "repeat.password" -> password)
        .withCSRFToken)
  }

  private def invitationPage(token: String)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(loginController(new RecordingMail).invitation(token), FakeRequest(GET, s"/invitation/$token").withCSRFToken)
  }

  private def roles(userId: Long): Seq[UserContest] = UserContestJdbc.findByUser(userId)

  private def reloaded(user: User): User = User.findById(user.getId).get

  "an admin's link to share for an invitation [A-19]" should {
    "show the link once, replace the mailed one, set the first password and show the link as used" in {
      testDbApp { implicit app =>
        val newEmail = Unique.email("new")
        implicit val mat: Materializer = app.materializer
        val ac = adminContest()
        val admin = ac.admin
        val contestId = ac.contest.getId
        val mail = new RecordingMail
        status(add(mail, admin, contestId, newEmail)) === SEE_OTHER
        val mailed = mail.lastToken
        val invitee = User.findByEmail(newEmail).head

        // the users page offers it, in a form with the CSRF token
        val before = usersPage(mail, admin, contestId)
        before must contain(routes.UserController.shareInvitation(invitee.getId, contestId).url)
        before must contain("csrfToken")

        val (shared, lines, named) = accountLogNaming(LogCapture.ids(accounts = Seq(invitee.getId))) {
          val r = shareInvitation(mail, admin, invitee.getId, contestId)
          status(r)
          r
        }
        status(shared) === OK
        header(CACHE_CONTROL, shared) must beSome("no-store")
        header("Referrer-Policy", shared) must beSome("no-referrer")
        val html = contentAsString(shared)
        html must contain("Anyone with this link can set this account&#x27;s password")
        html must contain("data-copy-target=\"shared-link\"")
        html must contain("copy-field.js")
        html must contain("Expires ")
        val Seq(token) = linksIn(shared)
        mail.sent.size === 1 // nothing mailed
        // never in the session, the flash, a log line or the database
        session(shared).data.values.mkString must not(contain(token))
        flash(shared).data must beEmpty
        named.naming(token, newEmail, admin.email) must beEmpty
        lines must contain(
          beMatching(s"account_link_shared purpose=invitation tokenId=\\d+ accountId=${invitee.getId} " +
            s"byAccountId=${admin.getId} contestId=$contestId linksRevoked=1"))
        sql"SELECT COUNT(*) FROM account_token WHERE token_hash = $token"
          .map(_.long(1)).single() === Some(0L)

        // the mailed link stops working; the shared one is listed as active
        status(invitationPage(mailed)) === NOT_FOUND
        usersPage(mail, admin, contestId) must contain("Link to share").and(contain("invitation-active"))

        status(invitationPage(token)) === OK
        status(accept(token, "first-password")) === SEE_OTHER
        PasswordSignIns.login(newEmail, "first-password", PasswordUse.On).flatMap(_.id) === invitee.id
        // a shared link proves no email; the membership stays
        reloaded(invitee).emailVerified must beFalse
        roles(invitee.getId) === Seq(UserContest(invitee.getId, contestId, "jury"))
        status(accept(token, "again-password")) === NOT_FOUND
        usersPage(mail, admin, contestId) must contain("invitation-used")
      }
    }

    "give a pending invitee's role, and stop working once the invitation is mailed again" in {
      testDbApp { implicit app =>
        val pendingEmail = Unique.email("pending")
        val ac = adminContest()
        val admin = ac.admin
        val contestId = ac.contest.getId
        // an unverified account with a password: an add invites it, the role pending (O2)
        val pending = account(pendingEmail, None, "no", password = Some("old-password"))
        val mail = new RecordingMail
        status(add(mail, admin, contestId, pendingEmail, "organizer")) === SEE_OTHER
        roles(pending.getId) must beEmpty

        val Seq(first) = linksIn(shareInvitation(mail, admin, pending.getId, contestId))
        AccountTokenJdbc.findByUser(pending.getId).filter(_.live).map(t => (t.shared, t.role)) ===
          Seq((true, Some("organizer")))
        // "Send by email" stays, and replaces the shared link
        implicit val mat: Materializer = app.materializer
        status(call(userController(mail).reinvite(pending.getId, contestId),
          FakeRequest(POST, s"/users/${pending.getId}/invite?contestId=$contestId").signedInAs(admin,
            Some(contestId)).withCSRFToken)) === SEE_OTHER
        status(accept(first, "new-password")) === NOT_FOUND

        val Seq(second) = linksIn(shareInvitation(mail, admin, pending.getId, contestId))
        status(accept(second, "new-password")) === SEE_OTHER
        roles(pending.getId) === Seq(UserContest(pending.getId, contestId, "organizer"))
        PasswordSignIns.login(pendingEmail, "old-password", PasswordUse.On) must beNone
      }
    }

    "work for an account without an email, which then signs in by its wiki account" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val ac = adminContest()
        val admin = ac.admin
        val contestId = ac.contest.getId
        // a wiki account of the example's own: it is the account's login, and other examples' accounts stay
        val wikiName = Unique.wikiName("Wiki juror")
        val wiki = TestData.createAccount(
          User("Wiki juror", "", None, Set("jury"), None, Some(contestId), wikiAccount = Some(wikiName)))
        val mail = new RecordingMail
        usersPage(mail, admin, contestId) must contain(routes.UserController.shareInvitation(wiki.getId, contestId).url)

        val Seq(token) = linksIn(shareInvitation(mail, admin, wiki.getId, contestId))
        contentAsString(invitationPage(token)) must contain(s"Your wiki account, $wikiName, is your login.")
        val accepted = accept(token, "wiki-password")
        status(accepted) === SEE_OTHER
        session(accepted).get(Secured.UserName) must beSome(wikiName)
        PasswordSignIns.login(wikiName, "wiki-password", PasswordUse.On).flatMap(_.id) === wiki.id
      }
    }
  }

  "an admin's or root's link to share for a reset [A-19]" should {
    "keep the old password until used, then end the other sessions and API tokens, and show the links' status" in {
      testDbApp { implicit app =>
        val jurorEmail = Unique.email("juror")
        val ac = adminContest()
        val admin = ac.admin
        val contestId = ac.contest.getId
        val juror = account(jurorEmail, Some(contestId), "jury", password = Some("old-password"), verified = true)
        val apiToken = TestData.createApiToken(juror.getId, "tool", Some(30))
        val jurorSubject = s"juror-subject${Unique.tag()}"
        UserIdentityJdbc.create(UserIdentity("google", jurorSubject, juror.getId))
        val mail = new RecordingMail

        val page = editPage(mail, admin, juror.getId, Some(contestId))
        page must contain(routes.UserController.sharePasswordLink(juror.getId, Some(contestId)).url)
        page must contain("csrfToken")

        val Seq(first) = linksIn(shareReset(mail, admin, juror.getId, Some(contestId)))
        val Seq(second) = linksIn(shareReset(mail, admin, juror.getId, Some(contestId)))
        mail.sent must beEmpty
        PasswordSignIns.login(jurorEmail, "old-password", PasswordUse.On) must beSome
        // creating a link cuts nobody's sign-in: the identities go when it is used
        UserIdentityJdbc.findByUser(juror.getId).map(_.subject) === Seq(jurorSubject)
        status(accept(first, "new-password")) === NOT_FOUND // replaced by the second
        editPage(mail, admin, juror.getId, Some(contestId)) must contain("link-revoked").and(contain("link-active"))

        status(accept(second, "new-password")) === SEE_OTHER
        PasswordSignIns.login(jurorEmail, "old-password", PasswordUse.On) must beNone
        PasswordSignIns.login(jurorEmail, "new-password", PasswordUse.On) must beSome
        Secured.sessionUser(jurorEmail, Some(contestId.toString), None, None) must beNone
        ApiTokenService.authenticate(apiToken) must beNone
        UserIdentityJdbc.findByUser(juror.getId) must beEmpty
        reloaded(juror).emailVerified must beFalse // nobody proved the address
        roles(juror.getId) === Seq(UserContest(juror.getId, contestId, "jury"))
        editPage(mail, admin, juror.getId, Some(contestId)) must contain("link-used")
      }
    }

    "show an expired link as expired, and refuse it" in {
      testDbApp { implicit app =>
        val jurorEmail = Unique.email("juror")
        val contestId = newContest().getId
        val root = verifiedRoot()
        val juror = account(jurorEmail, Some(contestId), "jury", password = Some("old-password"), verified = true)
        val mail = new RecordingMail
        val Seq(token) = linksIn(shareReset(mail, root, juror.getId, None))
        sql"UPDATE account_token SET expires_at = NOW(3) - INTERVAL 1 SECOND WHERE token_hash = ${AccountTokenService.hash(token)}"
          .update.apply() === 1
        status(accept(token, "new-password")) === NOT_FOUND
        editPage(mail, root, juror.getId, Some(contestId)) must contain("link-expired")
        PasswordSignIns.login(jurorEmail, "old-password", PasswordUse.On) must beSome
      }
    }

    "be refused when used after the account joined a contest its creator doesn't administer" in {
      testDbApp { implicit app =>
        val admin20Email = Unique.email("admin20")
        val newEmail = Unique.email("new")
        val ac = adminContest(contests = 2)
        val admin10 = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val admin20 = account(admin20Email, Some(otherId), "admin", verified = true)
        val mail = new RecordingMail
        status(add(mail, admin10, contestId, newEmail)) === SEE_OTHER
        val invitee = User.findByEmail(newEmail).head
        val Seq(token) = linksIn(shareInvitation(mail, admin10, invitee.getId, contestId))
        status(add(mail, admin20, otherId, newEmail)) === SEE_OTHER // no password: joins the other
        status(invitationPage(token)) === NOT_FOUND
        status(accept(token, "taken-password")) === NOT_FOUND
        reloaded(invitee).password must beNone
      }
    }
  }

  "an admin's link to share for a new admin [A-19]" should {
    "let an admin added without mail set the first password, and no admin's password after that" in {
      testDbApp { implicit app =>
        val newEmail = Unique.email("new")
        val ac = adminContest()
        val admin = ac.admin
        val contestId = ac.contest.getId
        val mail = new RecordingMail
        status(add(mail, admin, contestId, newEmail, "admin")) === SEE_OTHER
        val added = User.findByEmail(newEmail).head
        val shareUrl = routes.UserController.shareInvitation(added.getId, contestId).url
        usersPage(mail, admin, contestId) must contain(shareUrl)
        // the invitation's link only, no reset of an admin's password
        status(shareReset(mail, admin, added.getId, Some(contestId))) === FORBIDDEN

        val shared = shareInvitation(mail, admin, added.getId, contestId)
        status(shared) === OK
        val Seq(token) = linksIn(shared)
        status(accept(token, "first-password")) === SEE_OTHER
        PasswordSignIns.login(newEmail, "first-password", PasswordUse.On).flatMap(_.id) === added.id
        roles(added.getId) === Seq(UserContest(added.getId, contestId, "admin"))
        reloaded(added).emailVerified must beFalse

        // an admin with a password of their own now: root's only
        status(shareInvitation(mail, admin, added.getId, contestId)) === FORBIDDEN
        status(shareReset(mail, admin, added.getId, Some(contestId))) === FORBIDDEN
        usersPage(mail, admin, contestId) must not(contain(shareUrl))
        PasswordSignIns.login(newEmail, "first-password", PasswordUse.On) must beSome
      }
    }

    "give the Admin role that waits for an organizer's invitation, but no reset meanwhile" in {
      testDbApp { implicit app =>
        val organizerEmail = Unique.email("organizer")
        val ac = adminContest()
        val admin = ac.admin
        val contestId = ac.contest.getId
        // unverified with a password, an invitation that waits to make them an admin (made before a member's role
        // change was given at once)
        val organizer = account(organizerEmail, Some(contestId), "organizer", password = Some("old-password"))
        TestData.createLink(organizer.getId, AccountTokenJdbc.Invitation, organizer.email, Some(contestId), Some("admin"),
          admin.id)
        val mail = new RecordingMail
        usersPage(mail, admin, contestId) must contain(
          routes.UserController.shareInvitation(organizer.getId, contestId).url)
        status(shareReset(mail, admin, organizer.getId, Some(contestId))) === FORBIDDEN

        val Seq(token) = linksIn(shareInvitation(mail, admin, organizer.getId, contestId))
        status(accept(token, "new-password")) === SEE_OTHER
        roles(organizer.getId) === Seq(UserContest(organizer.getId, contestId, "admin"))
        status(shareInvitation(mail, admin, organizer.getId, contestId)) === FORBIDDEN
      }
    }

    "let an invited organizer made an admin before joining in by the mailed link, and then add another admin" in {
      testDbApp { implicit app =>
        val organizerEmail = Unique.email("organizer")
        val thirdEmail = Unique.email("third")
        val ac = adminContest()
        val admin = ac.admin
        val contestId = ac.contest.getId
        val mail = new RecordingMail
        status(add(mail, admin, contestId, organizerEmail, "organizer")) === SEE_OTHER
        val mailed = mail.lastToken
        val organizer = User.findByEmail(organizerEmail).head

        status(changeRole(mail, admin, organizer, contestId, "admin")) === SEE_OTHER
        roles(organizer.getId) === Seq(UserContest(organizer.getId, contestId, "admin"))
        status(accept(mailed, "first-password")) === SEE_OTHER
        PasswordSignIns.login(organizerEmail, "first-password", PasswordUse.On).flatMap(_.id) === organizer.id
        roles(organizer.getId) === Seq(UserContest(organizer.getId, contestId, "admin"))

        // the new admin makes another person an admin, with a link to share
        val newAdmin = reloaded(organizer) // signed in since
        status(add(mail, newAdmin, contestId, thirdEmail, "admin")) === SEE_OTHER
        val third = User.findByEmail(thirdEmail).head
        val Seq(token) = linksIn(shareInvitation(mail, newAdmin, third.getId, contestId))
        status(accept(token, "third-password")) === SEE_OTHER
        roles(third.getId) === Seq(UserContest(third.getId, contestId, "admin"))
      }
    }

    "make an organizer who joined by a shared link an admin at once, their password unchanged" in {
      testDbApp { implicit app =>
        val organizerEmail = Unique.email("organizer")
        val ac = adminContest()
        val admin = ac.admin
        val contestId = ac.contest.getId
        val mail = new RecordingMail
        status(add(mail, admin, contestId, organizerEmail, "organizer")) === SEE_OTHER
        val organizer = User.findByEmail(organizerEmail).head
        val Seq(token) = linksIn(shareInvitation(mail, admin, organizer.getId, contestId))
        status(accept(token, "first-password")) === SEE_OTHER

        status(changeRole(mail, admin, organizer, contestId, "admin")) === SEE_OTHER
        roles(organizer.getId) === Seq(UserContest(organizer.getId, contestId, "admin"))
        PasswordSignIns.login(organizerEmail, "first-password", PasswordUse.On) must beSome
        // an admin's account in use from now on
        status(shareInvitation(mail, admin, organizer.getId, contestId)) === FORBIDDEN
      }
    }

    "be refused for an admin who could sign in before, or is tied to a contest the actor doesn't administer" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2)
        val admin = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        def newAdmin(name: String, password: Option[String] = None, verified: Boolean = false) =
          account(Unique.email(name), Some(contestId), "admin", password = password, verified = verified)
        val withPassword = newAdmin("password", password = Some("old-password"))
        val retired = newAdmin("retired", password = Some("old-password"))
        sql"UPDATE users SET password = ${StoredPassword.RetiredLegacy} WHERE id = ${retired.getId}".update.apply()
        val linked = newAdmin("linked")
        val unlinked = newAdmin("unlinked")
        UserIdentityJdbc.create(UserIdentity("google", s"sub-linked${Unique.tag()}", linked.getId))
        UserIdentityJdbc.create(UserIdentity("google", s"sub-unlinked${Unique.tag()}", unlinked.getId))
        UserIdentityJdbc.deleteByUser(unlinked.getId)
        val verified = newAdmin("verified", verified = true)
        val wikiVerified = newAdmin("wiki")
        sql"""UPDATE users SET wiki_account = ${Unique.wikiName("Wiki admin")}, wiki_account_verified_at = NOW(3)
              WHERE id = ${wikiVerified.getId}""".update.apply()
        val in20 = newAdmin("in20")
        TestData.addMembership(in20.getId, otherId, "admin")
        val invited20 = newAdmin("invited20")
        TestData.createLink(invited20.getId, AccountTokenJdbc.Invitation, invited20.email, Some(otherId), Some("admin"),
          admin.id)
        // an admin in use stays refused with another Admin role waiting for them
        val waiting = newAdmin("waiting", password = Some("old-password"))
        TestData.createLink(waiting.getId, AccountTokenJdbc.Invitation, waiting.email, Some(contestId), Some("admin"),
          admin.id)
        val mail = new RecordingMail
        val page = usersPage(mail, admin, contestId)

        foreach(Seq(withPassword, retired, linked, unlinked, verified, wikiVerified, in20, invited20, waiting)) {
          target =>
            (target.email, status(shareInvitation(mail, admin, target.getId, contestId))) === ((target.email, FORBIDDEN))
            page must not(contain(routes.UserController.shareInvitation(target.getId, contestId).url))
        }
      }
    }

    "give an invitee with a password the waiting Admin role, unless they are tied to another contest too" in {
      testDbApp { implicit app =>
        val inviteeEmail = Unique.email("invitee")
        val tiedEmail = Unique.email("tied")
        val ac = adminContest(contests = 2)
        val admin = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val invitee = account(inviteeEmail, None, "no", password = Some("old-password"))
        val tied = account(tiedEmail, Some(otherId), "jury", password = Some("old-password"))
        val mail = new RecordingMail
        status(add(mail, admin, contestId, invitee.email, "admin")) === SEE_OTHER
        status(add(mail, admin, contestId, tied.email, "admin")) === SEE_OTHER
        roles(invitee.getId) must beEmpty

        val Seq(token) = linksIn(shareInvitation(mail, admin, invitee.getId, contestId))
        status(accept(token, "new-password")) === SEE_OTHER
        roles(invitee.getId) === Seq(UserContest(invitee.getId, contestId, "admin"))
        status(shareInvitation(mail, admin, tied.getId, contestId)) === FORBIDDEN
      }
    }

    "be refused at use once a juror with a retired password was made an admin" in {
      testDbApp { implicit app =>
        val jurorEmail = Unique.email("juror")
        val ac = adminContest()
        val admin = ac.admin
        val contestId = ac.contest.getId
        val juror = account(jurorEmail, Some(contestId), "jury", password = Some("old-password"), verified = true)
        sql"UPDATE users SET password = ${StoredPassword.RetiredLegacy} WHERE id = ${juror.getId}".update.apply()
        val mail = new RecordingMail
        val Seq(token) = linksIn(shareInvitation(mail, admin, juror.getId, contestId))
        status(changeRole(mail, admin, juror, contestId, "admin")) === SEE_OTHER
        roles(juror.getId) === Seq(UserContest(juror.getId, contestId, "admin"))
        status(accept(token, "new-password")) === NOT_FOUND
      }
    }

    "be refused to everyone but an admin of the contest or root" in {
      testDbApp { implicit app =>
        val newEmail = Unique.email("new")
        val admin20Email = Unique.email("admin20")
        val Seq(contestId, otherId) = newContests(2).map(_.getId)
        val target = account(newEmail, Some(contestId), "admin", password = None)
        val mail = new RecordingMail
        val admin20 = account(admin20Email, Some(otherId), "admin", verified = true)
        status(shareInvitation(mail, admin20, target.getId, contestId, current = Some(otherId))) === FORBIDDEN
        foreach(Seq("organizer", "jury", "no")) { role =>
          val actor = account(Unique.email(role), Some(contestId), role, verified = true)
          (role, status(shareInvitation(mail, actor, target.getId, contestId))) === ((role, FORBIDDEN))
        }
        AccountTokenJdbc.findByUser(target.getId) must beEmpty
        status(shareInvitation(mail, verifiedRoot(), target.getId, contestId)) === OK
      }
    }

    "work at use for a juror made an admin since, and not once the account is in another contest" in {
      testDbApp { implicit app =>
        val promotedEmail = Unique.email("promoted")
        val joinedEmail = Unique.email("joined")
        val ac = adminContest(contests = 2)
        val admin = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val promoted = account(promotedEmail, Some(contestId), "jury", password = None)
        val joined = account(joinedEmail, Some(contestId), "admin", password = None)
        val mail = new RecordingMail
        val Seq(toPromoted) = linksIn(shareInvitation(mail, admin, promoted.getId, contestId))
        val Seq(toJoined) = linksIn(shareInvitation(mail, admin, joined.getId, contestId))

        status(changeRole(mail, admin, promoted, contestId, "admin")) === SEE_OTHER
        status(accept(toPromoted, "new-password")) === SEE_OTHER
        roles(promoted.getId) === Seq(UserContest(promoted.getId, contestId, "admin"))

        TestData.addMembership(joined.getId, otherId, "admin")
        status(accept(toJoined, "new-password")) === NOT_FOUND
        reloaded(joined).password must beNone
      }
    }
  }

  "who may create a link to share [A-19]" should {
    "be root for any account, and an admin only for an account that is theirs alone" in {
      testDbApp { implicit app =>
        val root2Email = Unique.email("root2")
        val admin10Email = Unique.email("admin10")
        val coadminEmail = Unique.email("coadmin")
        val admin20Email = Unique.email("admin20")
        val organizerEmail = Unique.email("organizer")
        val jurorEmail = Unique.email("juror")
        val bothEmail = Unique.email("both")
        val invited20Email = Unique.email("invited20")
        val outsiderEmail = Unique.email("outsider")
        val Seq(contestId, otherId) = newContests(2).map(_.getId)
        val root = verifiedRoot()
        val otherRoot = verifiedRoot(root2Email)
        val admin10 = account(admin10Email, Some(contestId), "admin", verified = true)
        val coAdmin = account(coadminEmail, Some(contestId), "admin", verified = true)
        val admin20 = account(admin20Email, Some(otherId), "admin", verified = true)
        val organizer = account(organizerEmail, Some(contestId), "organizer", verified = true)
        val juror = account(jurorEmail, Some(contestId), "jury", verified = true)
        val both = account(bothEmail, Some(contestId), "jury", verified = true)
        TestData.addMembership(both.getId, otherId, "jury")
        val invited20 = account(invited20Email, Some(contestId), "jury")
        TestData.createLink(invited20.getId, AccountTokenJdbc.Invitation, invited20.email, Some(otherId), Some("jury"),
          admin20.id)
        val outsider = account(outsiderEmail, Some(otherId), "jury")
        TestData.addMembership(otherRoot.getId, contestId, "jury")
        val mail = new RecordingMail
        // the links of the example's contests' members: other examples' rows stay (testing practices §2.1a)
        def links = sql"""SELECT COUNT(*) FROM account_token WHERE shared AND user_id IN
          (SELECT user_id FROM user_contest WHERE contest_id IN ($contestId, $otherId))""".map(_.long(1)).single()

        // refused: 403 through the denial page
        status(shareReset(mail, admin10, coAdmin.getId, Some(contestId))) === FORBIDDEN // another admin
        status(shareReset(mail, admin10, otherRoot.getId, Some(contestId))) === FORBIDDEN // root
        status(shareInvitation(mail, admin10, otherRoot.getId, contestId)) === FORBIDDEN // root, never invited
        status(shareReset(mail, admin10, both.getId, Some(contestId))) === FORBIDDEN // also in the other contest
        status(shareInvitation(mail, admin10, both.getId, contestId)) === FORBIDDEN
        status(shareInvitation(mail, admin10, invited20.getId, contestId)) === FORBIDDEN // invited into the other
        status(shareReset(mail, admin10, admin10.getId, Some(contestId))) === FORBIDDEN // own account
        status(shareReset(mail, admin20, juror.getId, Some(contestId))) === FORBIDDEN // not an admin of the first
        status(shareInvitation(mail, admin20, juror.getId, contestId, current = Some(otherId))) === FORBIDDEN
        status(shareReset(mail, organizer, juror.getId, Some(contestId))) === FORBIDDEN
        status(shareInvitation(mail, organizer, juror.getId, contestId)) === FORBIDDEN
        status(shareReset(mail, juror, organizer.getId, Some(contestId))) === FORBIDDEN
        // not in the contest: not found; an invitation a verified account with a password doesn't need
        status(shareReset(mail, admin10, outsider.getId, Some(contestId))) === NOT_FOUND
        status(shareInvitation(mail, admin10, juror.getId, contestId)) === BAD_REQUEST
        links === Some(0L)
        // no button where it would be refused
        val page = usersPage(mail, admin10, contestId)
        page must not(contain(routes.UserController.shareInvitation(both.getId, contestId).url))
        page must not(contain(routes.UserController.shareInvitation(invited20.getId, contestId).url))
        page must not(contain(routes.UserController.shareInvitation(otherRoot.getId, contestId).url))
        editPage(mail, admin10, coAdmin.getId, Some(contestId)) must not(contain("share-password-link"))
        editPage(mail, admin10, both.getId, Some(contestId)) must not(contain("share-password-link"))

        // allowed: an admin for a juror or an organizer of their contest only
        status(shareReset(mail, admin10, juror.getId, Some(contestId))) === OK
        status(shareReset(mail, admin10, organizer.getId, Some(contestId))) === OK
        // an admin of both contests may, for the account in the first and invited into the other: from a session
        // in the other it acts in the first, the session's contest unchanged
        TestData.addMembership(admin20.getId, contestId, "admin")
        val inOther = shareInvitation(mail, admin20, invited20.getId, contestId, current = Some(otherId))
        status(inOther) === OK
        session(inOther).get(Secured.CurrentContestId) must beNone
        // root: any account, an admin and another root too
        status(shareReset(mail, root, coAdmin.getId, None)) === OK
        status(shareReset(mail, root, otherRoot.getId, None)) === OK
        status(shareReset(mail, root, both.getId, None)) === OK
        status(shareInvitation(mail, root, invited20.getId, contestId)) === OK
        links === Some(7L)
      }
    }

    "send a signed-out request to the login page, or a script's to a JSON 401" in {
      testDbApp { implicit app =>
        val jurorEmail = Unique.email("juror")
        val contestId = newContest().getId
        val juror = account(jurorEmail, Some(contestId), "jury", verified = true)
        val page = route(app, FakeRequest(POST, s"/users/${juror.getId}/password/share")).get
        status(page) === SEE_OTHER
        redirectLocation(page) must beSome(startWith("/auth"))
        val script = route(app,
          FakeRequest(POST, s"/users/${juror.getId}/invitation/share?contestId=$contestId")
            .withHeaders("X-Requested-With" -> "XMLHttpRequest"))
          .get
        status(script) === UNAUTHORIZED
        AccountTokenJdbc.findByUser(juror.getId) must beEmpty
      }
    }

    "need the CSRF token, through the router" in {
      withCsrfApp { app =>
        val jurorEmail = Unique.email("juror")
        implicit val a: Application = app
        val root = verifiedRoot()
        val juror = account(jurorEmail, None, "no", password = Some("old-password"), verified = true)
        val sessionToken = csrfToken(app)
        val refused = route(app,
          FakeRequest(POST, s"/users/${juror.getId}/password/share")
            .withHeaders(COOKIE -> "PLAY_SESSION=x", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> root.email, "csrfToken" -> sessionToken))
          .get
        status(refused) === FORBIDDEN
        AccountTokenJdbc.findByUser(juror.getId) must beEmpty
      }
    }
  }

  private def importUsers(mail: RecordingMail, admin: User, contestId: Long, lines: String)(implicit
      app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(mail).importUsers(Some(contestId)),
      FakeRequest(POST, s"/admin/importusers?contestId=$contestId").signedInAs(admin, Some(contestId))
        .withFormUrlEncodedBody("sendInvitation" -> "true", "userstoimport" -> lines, "role" -> "jury").withCSRFToken)
  }

  "an account whose password a shared link set [A-19]" should {
    "be unverified, so that another contest's admin invites it by email or by wiki account not at all" in {
      testDbApp { implicit app =>
        val admin20Email = Unique.email("admin20")
        val jurorEmail = Unique.email("juror")
        val ac = adminContest(contests = 2)
        val admin10 = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val admin20 = account(admin20Email, Some(otherId), "admin", verified = true)
        // the example's own wiki account: the name it signs in with, and the import below finds it alone
        val jurorWiki = Unique.wikiName("Juror wiki")
        val juror = account(jurorEmail, Some(contestId), "jury", password = Some("old-password"), verified = true,
          wikiAccount = Some(jurorWiki))
        sql"UPDATE users SET wiki_account_verified_at = NOW(3) WHERE id = ${juror.getId}".update.apply()
        val mail = new RecordingMail

        val Seq(token) = linksIn(shareReset(mail, admin10, juror.getId, Some(contestId)))
        status(accept(token, "holder-password")) === SEE_OTHER
        reloaded(juror).emailVerified must beFalse
        reloaded(juror).wikiAccountVerified must beFalse

        // by wiki account: not added (H1); an import only counts it, to confirm in the add row (A-3)
        val byName = importUsers(mail, admin20, otherId, s"User:${jurorWiki.replace(' ', '_')}")
        flash(byName).get("users-added") must beSome(contain("Not added yet, as the wiki account is on an account"))
        // by email: an invitation, not a membership (O2)
        val byEmail = add(mail, admin20, otherId, jurorEmail)
        flash(byEmail).get("users-added") must beSome(contain("Invited (role given once they accept): 1."))
        roles(juror.getId) === Seq(UserContest(juror.getId, contestId, "jury"))
        mail.recipients === Seq(jurorEmail)

        // the address's owner accepts it: the password is theirs again and the email verified
        status(accept(mail.lastToken, "owner-password")) === SEE_OTHER
        PasswordSignIns.login(jurorEmail, "holder-password", PasswordUse.On) must beNone
        reloaded(juror).emailVerified must beTrue
        roles(juror.getId).map(_.contestId).sorted === Seq(contestId, otherId)
      }
    }
  }

  "the rule's other refusals [A-19]" should {
    "refuse an admin's reset for a pending invitee (the invitation's link only), and inactive or past ties elsewhere" in {
      testDbApp { implicit app =>
        val pendingEmail = Unique.email("pending")
        val boardEmail = Unique.email("board")
        val removedEmail = Unique.email("removed")
        val pastEmail = Unique.email("past")
        val ac = adminContest(contests = 2)
        val admin = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val pending = account(pendingEmail, None, "no", password = Some("old-password"))
        val board = account(boardEmail, Some(contestId), "jury", verified = true)
        TestData.addMembership(board.getId, otherId, "board")
        val removed = account(removedEmail, Some(contestId), "jury", verified = true)
        TestData.addMembership(removed.getId, otherId, "no")
        val past = account(pastEmail, Some(contestId), "jury", verified = true)
        val roundId = sql"INSERT INTO round (number, contest_id, rates, created_at) VALUES (1, $otherId, 1, NOW())"
          .updateAndReturnGeneratedKey.apply()
        sql"INSERT INTO round_user (user_id, round_id, role, active) VALUES (${past.getId}, $roundId, 'jury', 0)"
          .update.apply()
        val mail = new RecordingMail
        status(add(mail, admin, contestId, pendingEmail)) === SEE_OTHER // pending (O2)

        status(shareReset(mail, admin, pending.getId, Some(contestId))) === FORBIDDEN
        status(shareInvitation(mail, admin, pending.getId, contestId)) === OK
        status(shareReset(mail, admin, board.getId, Some(contestId))) === FORBIDDEN // board in the other
        status(shareReset(mail, admin, removed.getId, Some(contestId))) === FORBIDDEN // "no" in the other
        status(shareReset(mail, admin, past.getId, Some(contestId))) === FORBIDDEN // worked in the other
        editPage(mail, admin, past.getId, Some(contestId)) must not(contain("share-password-link"))
      }
    }

    "refuse a link at use once its account became an admin, or its creator is no longer one" in {
      testDbApp { implicit app =>
        val promotedEmail = Unique.email("promoted")
        val otherEmail = Unique.email("other")
        val ac = adminContest()
        val admin = ac.admin
        val contestId = ac.contest.getId
        val promoted =
          account(promotedEmail, Some(contestId), "jury", password = Some("old-password"), verified = true)
        val other = account(otherEmail, Some(contestId), "jury", password = Some("old-password"), verified = true)
        val mail = new RecordingMail
        val Seq(toPromoted) = linksIn(shareReset(mail, admin, promoted.getId, Some(contestId)))
        val Seq(toOther) = linksIn(shareReset(mail, admin, other.getId, Some(contestId)))

        TestData.setRole(promoted.getId, contestId, "admin")
        status(invitationPage(toPromoted)) === NOT_FOUND
        status(accept(toPromoted, "new-password")) === NOT_FOUND
        PasswordSignIns.login(promotedEmail, "old-password", PasswordUse.On) must beSome

        TestData.setRole(admin.getId, contestId, "jury")
        status(accept(toOther, "new-password")) === NOT_FOUND
        PasswordSignIns.login(otherEmail, "old-password", PasswordUse.On) must beSome
      }
    }

    "refuse a password link for an account without an email where Wikimedia sign-in is offered, and say why" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val ac = adminContest()
        val admin = ac.admin
        val contestId = ac.contest.getId
        // a wiki account of the example's own: it is the account's login, and other examples' accounts stay
        val wikiName = Unique.wikiName("Wiki juror")
        val wiki = TestData.createAccount(
          User("Wiki juror", "", None, Set("jury"), None, Some(contestId), wikiAccount = Some(wikiName)))
        val settings = new OAuthSettings(Configuration.from(Map(
          "oauth.wikimedia.clients" -> Seq(Map("host" -> "jury.example", "clientId" -> "wm", "clientSecret" -> "secret")))))
        val mail = new RecordingMail
        val controller = new UserController(app.injector.instanceOf[ControllerComponents], userService(mail),
          app.injector.instanceOf[BlockingExecutionContext], ThemeCookies.default, settings, passwords = PasswordUse.On,
          tx = PoolTxRunner, hasher = PasswordHasher.default)
          with OfflineWikiAccounts

        val page = contentAsString(call(controller.users(Some(contestId)),
          FakeRequest(GET, s"/admin/users?contestId=$contestId").signedInAs(admin, Some(contestId)).withCSRFToken))
        page must contain(s"Signs in with Wikimedia, as $wikiName")
        page must not(contain(routes.UserController.shareInvitation(wiki.getId, contestId).url))
        val refused = call(controller.shareInvitation(wiki.getId, contestId),
          FakeRequest(POST, s"/users/${wiki.getId}/invitation/share?contestId=$contestId").signedInAs(admin,
            Some(contestId)).withCSRFToken)
        status(refused) === BAD_REQUEST
        contentAsString(refused) must contain("signs in with Wikimedia")
        AccountTokenJdbc.findByUser(wiki.getId) must beEmpty
      }
    }

    "say on the users page and the edit page that an account signs in with Wikimedia, only if it does" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val ac = adminContest()
        val contestId = ac.contest.getId
        def wikiOnly(name: String, provider: Option[String] = None): User = {
          val user = TestData.createAccount(
            User(name, "", None, Set("jury"), None, Some(contestId), wikiAccount = Some(Unique.wikiName(name))))
          provider.foreach(p =>
            UserIdentityJdbc.create(UserIdentity(p, Unique.name("subject"), user.getId, username = user.wikiAccount)))
          user
        }
        val neverLinked = wikiOnly("Never linked")
        val wikimedia = wikiOnly("Wikimedia", Some("wikimedia"))
        val google = wikiOnly("Google", Some("google"))
        val unlinked = wikiOnly("Unlinked", Some("wikimedia"))
        UserIdentityJdbc.deleteByUser(unlinked.getId) === 1
        val settings = new OAuthSettings(Configuration.from(Map(
          "oauth.wikimedia.clients" -> Seq(Map("host" -> "jury.example", "clientId" -> "wm", "clientSecret" -> "secret")))))
        val controller = new UserController(app.injector.instanceOf[ControllerComponents],
          userService(new RecordingMail), app.injector.instanceOf[BlockingExecutionContext], ThemeCookies.default,
          settings, passwords = PasswordUse.On, tx = PoolTxRunner, hasher = PasswordHasher.default)
          with OfflineWikiAccounts
        def request(path: String) = FakeRequest(GET, path).signedInAs(ac.admin, Some(contestId)).withCSRFToken
        def note(user: User) = s"Signs in with Wikimedia, as ${user.wikiAccount.get}"

        val users = contentAsString(call(controller.users(Some(contestId)), request(s"/admin/users?contestId=$contestId")))
        forall(Seq(neverLinked -> true, wikimedia -> true, google -> false, unlinked -> false)) {
          case (user, signsIn) =>
            val edit = contentAsString(call(controller.editUser(user.getId, Some(contestId)),
              request(s"/users/edit/${user.getId}")))
            (users must contain(routes.UserController.removeFromContestPage(user.getId, contestId).url)) and
              (users.contains(note(user)) aka s"${user.fullname} on the users page" must_== signsIn) and
              (edit must contain(user.wikiAccount.get)) and
              (edit.contains(note(user)) aka s"${user.fullname} on the edit page" must_== signsIn)
        }
      }
    }

    "refuse at use a link of an account without an email made before Wikimedia sign-in was offered" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val ac = adminContest()
        val admin = ac.admin
        val contestId = ac.contest.getId
        // a wiki account of the example's own: it is the account's login, and other examples' accounts stay
        val wikiName = Unique.wikiName("Wiki juror")
        val wiki = TestData.createAccount(
          User("Wiki juror", "", None, Set("jury"), None, Some(contestId), wikiAccount = Some(wikiName)))
        val mail = new RecordingMail
        val Seq(token) = linksIn(shareInvitation(mail, admin, wiki.getId, contestId)) // not offered yet
        val settings = new OAuthSettings(Configuration.from(Map(
          "oauth.wikimedia.clients" -> Seq(Map("host" -> "jury.example", "clientId" -> "wm", "clientSecret" -> "secret")))))
        val login = new LoginController(userService(mail), app.injector.instanceOf[ControllerComponents],
          app.injector.instanceOf[SignInExecutionContext], ThemeCookies.default, settings, passwords = PasswordUse.On,
          tx = PoolTxRunner, hasher = PasswordHasher.default)

        status(call(login.invitation(token), FakeRequest(GET, s"/invitation/$token").withCSRFToken)) === NOT_FOUND
        status(call(login.acceptInvitation(),
          FakeRequest(POST, "/invitation")
            .withFormUrlEncodedBody("token" -> token, "password" -> "wiki-password",
              "repeat.password" -> "wiki-password")
            .withCSRFToken)) === NOT_FOUND
        reloaded(wiki).password must beNone
        status(invitationPage(token)) === OK // still live: refused only while Wikimedia is offered
      }
    }
  }
}
