package controllers
package account.own

import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.StoredPassword
import db.scalikejdbc.{
  AccountTokenJdbc,
  LockWaits,
  PasswordUse,
  User,
  UserContest,
  UserContestJdbc,
  UserIdentity,
  UserIdentityJdbc
}
import modules.BlockingExecutionContext
import org.apache.pekko.stream.Materializer
import play.api.Application
import play.api.Configuration
import play.api.i18n.Messages
import play.api.mvc.ControllerComponents
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc._
import services.{AccountNotices, LinkHost, UserService}
import services.{AccountTokenService, ApiTokenService, PasswordHasher}
import testkit.CsrfTestApp.{token => csrfToken, withCsrfApp}
import testkit.Fixtures.{adminContest, verifiedRoot}
import testkit.LogCapture
import testkit.SignIn._
import testkit.{AccountTestSupport, AppDbSpec, PasswordSignIns, RecordingMail, Unique}
import testkit.{SerialGroup, TestData}
import ua.org.wikimedia.wlx.jury.ContestJury

import java.sql.SQLException
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

/** Security batch S2: no sign-up; accounts come from an organizer's invitation, whose link sets
  * the password and proves the email; an access role never goes to an account whose holder has
  * not proven its email (O2), unless it holds one in the contest already; root's "reset password" mails such a link (P7).
  */
class AccountInvitationSpec extends AppDbSpec with AccountTestSupport with SerialGroup {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root and runs its work on threads of its own"

  /** The users page's add row (or an edit form, with `id`), posted by `admin` in the contest. */
  private def save(mail: RecordingMail, admin: User, contestId: Long, fields: (String, String)*)(implicit
      app: Application
  ): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(mail).saveUser(),
      FakeRequest(POST, "/users/save").signedInAs(admin, Some(contestId))
        .withFormUrlEncodedBody((Seq("contest" -> contestId.toString) ++ fields): _*).withCSRFToken)
  }

  private def add(mail: RecordingMail, admin: User, contestId: Long, email: String, role: String = "jury")(implicit
      app: Application
  ): Future[Result] =
    save(mail, admin, contestId, "id" -> "0", "sendInvitation" -> "true", "fullname" -> "Person", "email" -> email,
      "roles" -> role)

  /** As [[add]], with Google sign-in offered on `hosts` (the request's host is `localhost`). */
  private def addWithGoogle(mail: RecordingMail, admin: User, contestId: Long, email: String, hosts: Seq[String])(
      implicit
      app: Application
  ): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    val config = app.configuration ++ Configuration("oauth.google.clientId" -> "google-client",
      "oauth.google.clientSecret" -> "google-secret", "oauth.google.hosts" -> hosts)
    val controller = new UserController(app.injector.instanceOf[ControllerComponents],
      userServiceWith(mail, config), app.injector.instanceOf[BlockingExecutionContext], passwords = PasswordUse.On,
      tx = PoolTxRunner, hasher = PasswordHasher.default)
    call(controller.saveUser(),
      FakeRequest(POST, "/users/save").signedInAs(admin, Some(contestId))
        .withFormUrlEncodedBody("contest" -> contestId.toString, "id" -> "0", "sendInvitation" -> "true",
          "fullname" -> "Person", "email" -> email, "roles" -> "jury").withCSRFToken)
  }

  private def importUsers(mail: RecordingMail, admin: User, contestId: Long, lines: String, role: String = "jury")(
      implicit app: Application
  ): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(mail).importUsers(Some(contestId)),
      FakeRequest(POST, s"/admin/importusers?contestId=$contestId").signedInAs(admin, Some(contestId))
        .withFormUrlEncodedBody("sendInvitation" -> "true", "userstoimport" -> lines, "role" -> role).withCSRFToken)
  }

  private def invitationPage(token: String)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(loginController(new RecordingMail).invitation(token), FakeRequest(GET, s"/invitation/$token").withCSRFToken)
  }

  private def accept(token: String, password: String, repeat: Option[String] = None)(implicit
      app: Application
  ): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(loginController(new RecordingMail).acceptInvitation(),
      FakeRequest(POST, "/invitation")
        .withFormUrlEncodedBody("token" -> token, "password" -> password, "repeat.password" -> repeat.getOrElse(password))
        .withCSRFToken)
  }

  private def roles(userId: Long): Seq[UserContest] = UserContestJdbc.findByUser(userId)

  private def reloaded(user: User): User = User.findById(user.getId).get

  /** The links sent to `emails` or held by their accounts: the example's own, as other examples' rows stay
    * (testing practices §2.1a).
    */
  private def tokenRows(emails: String*): List[(String, String, Option[String])] =
    sql"""SELECT token_hash, purpose, role FROM account_token
          WHERE email IN ($emails) OR user_id IN (SELECT id FROM users WHERE email IN ($emails)) ORDER BY id"""
      .map(rs => (rs.string(1), rs.string(2), rs.stringOpt(3))).list()

  "sign-up" should {
    "be gone: no route, and no link on the login page" in {
      testDbApp { implicit app =>
        val newEmail = Unique.email("new")
        status(route(app, FakeRequest(GET, "/signup")).get) === NOT_FOUND
        status(route(app,
          FakeRequest(POST, "/signup").withFormUrlEncodedBody(
            "login" -> newEmail, "password" -> "p", "repeat.password" -> "p"))
          .get) === NOT_FOUND
        User.findByEmail(newEmail) must beEmpty

        val login = route(app, FakeRequest(GET, "/auth").withCSRFToken).get
        status(login) === OK
        contentAsString(login) must not(contain("/signup"))
        contentAsString(login) must contain("invitation by email")
      }
    }
  }

  "an organizer's add of a new person [A-07]" should {
    "create the account without a password and mail an invitation whose token is stored hashed" in {
      testDbApp { implicit app =>
        val newEmail = Unique.email("new")
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        val mail = new RecordingMail

        status(add(mail, admin, contestId, newEmail)) === SEE_OTHER

        val created = User.findByEmail(newEmail).head
        created.password must beNone
        created.emailVerified must beFalse
        roles(created.getId) === Seq(UserContest(created.getId, contestId, "jury"))
        mail.recipients === Seq(newEmail)
        val token = mail.lastToken
        tokenRows(newEmail, admin.email) === List((AccountTokenService.hash(token), AccountTokenJdbc.Invitation, None))
        sql"SELECT COUNT(*) FROM account_token WHERE token_hash = $token"
          .map(_.long(1)).single() === Some(0L)
        PasswordSignIns.login(newEmail, "", PasswordUse.On) must beNone
      }
    }

    "send no invitation for a role without access, nor without an email" in {
      testDbApp { implicit app =>
        val boardEmail = Unique.email("board")
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        val mail = new RecordingMail

        status(add(mail, admin, contestId, boardEmail, "board")) === SEE_OTHER
        val wikiTag = Unique.tag() // a wiki account no other example has
        status(importUsers(mail, admin, contestId, s"User:Wiki_juror$wikiTag")) === SEE_OTHER

        mail.sent must beEmpty
        User.findByAccount(s"Wiki juror$wikiTag").map(_.password) === Seq(None) // normalised, no password
      }
    }
  }

  "accepting an invitation [J-01]" should {
    "show the form, set the password once, verify the email, sign in, and refuse the link again" in {
      testDbApp { implicit app =>
        val newEmail = Unique.email("new")
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        val mail = new RecordingMail
        status(add(mail, admin, contestId, newEmail)) === SEE_OTHER
        status(add(mail, admin, contestId, newEmail)) === SEE_OTHER // already a member: no new mail
        mail.sent.size === 1
        val token = mail.lastToken

        val page = invitationPage(token)
        status(page) === OK
        header("Referrer-Policy", page) === Some("no-referrer")
        header(CACHE_CONTROL, page) === Some("no-store")
        contentAsString(page) must contain(s"""name="token" value="$token"""")

        status(accept(token, "new-password", Some("other"))) === BAD_REQUEST
        status(accept(token, "a" * 73)) === BAD_REQUEST
        reloaded(User.findByEmail(newEmail).head).password must beNone

        val accepted = accept(token, "new-password")
        status(accepted) === SEE_OTHER
        session(accepted).get(Secured.UserName) === Some(newEmail)
        session(accepted).get(Secured.CurrentContestId) === Some(contestId.toString)
        val user = User.findByEmail(newEmail).head
        // the account's version after the acceptance, and its id (H2)
        session(accepted).get(Secured.AuthVersion) === Some(user.authVersion.toString)
        session(accepted).get(Secured.AccountId) === user.id.map(_.toString)
        user.emailVerified must beTrue
        PasswordSignIns.login(newEmail, "new-password", PasswordUse.On).flatMap(_.id) === user.id

        val again = accept(token, "taken-over")
        status(again) === NOT_FOUND
        contentAsString(again) must contain("The link is invalid, has expired or has been used already.")
        status(invitationPage(token)) === NOT_FOUND
        PasswordSignIns.login(newEmail, "taken-over", PasswordUse.On) must beNone
      }
    }

    "refuse an expired, revoked, unknown or malformed link, or one sent to an address the account no longer has, with the same page" in {
      testDbApp { implicit app =>
        val aEmail = Unique.email("a")
        val bEmail = Unique.email("b")
        val cEmail = Unique.email("c")
        val c2Email = Unique.email("c2")
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        val mail = new RecordingMail
        Seq(aEmail, bEmail, cEmail).foreach(e => status(add(mail, admin, contestId, e)))
        val Seq(expired, revoked, moved) =
          mail.sent.toSeq.map(m => RecordingMail.Link.findFirstMatchIn(m._4).get.group(2))
        sql"UPDATE account_token SET expires_at = NOW(3) - INTERVAL 1 SECOND WHERE token_hash = ${AccountTokenService.hash(expired)}".update.apply()
        sql"UPDATE account_token SET revoked_at = NOW(3) WHERE token_hash = ${AccountTokenService.hash(revoked)}".update.apply()
        User.setEmail(User.findByEmail(cEmail).head.getId, c2Email, verified = false)

        val bodies = Seq(expired, revoked, moved, AccountTokenService.generate(), "short").map { t =>
          val result = accept(t, "new-password")
          status(result) === NOT_FOUND
          status(invitationPage(t)) === NOT_FOUND
          contentAsString(result)
        }
        bodies.distinct.size === 1
        // none of the links set a password: the example's accounts have none
        Seq(aEmail, bEmail, c2Email).flatMap(User.findByEmail(_)).flatMap(_.password) must beEmpty
      }
    }

    "be refused without the CSRF token, through the router" in {
      withCsrfApp { app =>
        val inviteeEmail = Unique.email("invitee")
        implicit val a: Application = app
        val contestId = newContest().getId
        val invitee = TestData.createAccount(User("Invitee", inviteeEmail, None, Set("jury"), None, Some(contestId)))
        val (_, token) = TestData.createLink(invitee.getId, AccountTokenJdbc.Invitation, invitee.email, Some(contestId))
        val sessionToken = csrfToken(app)
        def post(fields: (String, String)*) =
          route(app,
            FakeRequest(POST, "/invitation")
              .withHeaders(COOKIE -> "PLAY_SESSION=x", ACCEPT -> "text/html")
              .withSession("csrfToken" -> sessionToken)
              .withFormUrlEncodedBody(fields: _*))
            .get
        val form = Seq("token" -> token, "password" -> "new-password", "repeat.password" -> "new-password")

        status(post(form: _*)) === FORBIDDEN
        reloaded(invitee).password must beNone
        status(post(form :+ ("csrfToken" -> sessionToken): _*)) === SEE_OTHER
        reloaded(invitee).password must beSome
      }
    }
  }

  "O2: an organizer's add of an email an unverified account with a password has [A-07]" should {
    "invite its owner instead of handing the role to the password's holder, who loses the account on acceptance" in {
      testDbApp { implicit app =>
        val victimEmail = Unique.email("victim")
        implicit val mat: Materializer = app.materializer
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        // registered (before S2's sign-up was closed) by someone who does not own the address
        val claimed = account(victimEmail, None, "no", password = Some("claimer-password"))
        val claimersToken = TestData.createApiToken(claimed.getId, "tool", Some(30))
        val mail = new RecordingMail

        val added = add(mail, admin, contestId, victimEmail)
        status(added) === SEE_OTHER
        flash(added).get("users-added") must beSome(contain("Invited (role given once they accept): 1."))
        roles(claimed.getId) must beEmpty
        PasswordSignIns.login(victimEmail, "claimer-password", PasswordUse.On).map(
          Secured.inCurrentContest(_, None).contestId) ===
          Some(None)
        tokenRows(victimEmail, admin.email).map(r => (r._2, r._3)) === List((AccountTokenJdbc.Invitation, Some("jury")))
        mail.recipients === Seq(victimEmail)

        // the users page lists the pending invitation
        val page = call(userController(mail).users(Some(contestId)),
          FakeRequest(GET, s"/admin/users?contestId=$contestId").signedInAs(admin, Some(contestId)).withCSRFToken)
        contentAsString(page) must contain("pending-invitations")
        contentAsString(page) must contain("invitation-active")
        contentAsString(page) must contain(victimEmail)

        status(accept(mail.lastToken, "owner-password")) === SEE_OTHER
        roles(claimed.getId) === Seq(UserContest(claimed.getId, contestId, "jury"))
        PasswordSignIns.login(victimEmail, "claimer-password", PasswordUse.On) must beNone
        PasswordSignIns.login(victimEmail, "owner-password", PasswordUse.On) must beSome
        // the claimer's session (version 0) and API token end
        Secured.sessionUser(victimEmail, Some(contestId.toString), None, None) must beNone
        Secured.sessionUser(victimEmail, Some(contestId.toString), Some("1"), None).map(_.contestRole) === Some(
          Some("jury"))
        ApiTokenService.authenticate(claimersToken) must beNone
        status(
          route(app, FakeRequest(GET, "/").withSession(Secured.UserName -> victimEmail)).get) === SEE_OTHER
      }
    }

    "name root's current contest in the invitation when root's add has no contest field (R225-2)" in {
      testDbApp { implicit app =>
        val victimEmail = Unique.email("victim")
        implicit val mat: Materializer = app.materializer
        val contestId = newContest().getId
        val root = verifiedRoot()
        // root's current contest is one root is a member of (Secured.inCurrentContest)
        TestData.addMembership(root.getId, contestId, "organizer")
        val claimed = account(victimEmail, None, "no", password = Some("claimer-password"))
        val mail = new RecordingMail

        // a hand-made request: the users page always sends `contest`
        val added = call(userController(mail).saveUser(),
          FakeRequest(POST, "/users/save").signedInAs(root, Some(contestId))
            .withFormUrlEncodedBody("id" -> "0", "sendInvitation" -> "true", "fullname" -> "Person",
              "email" -> victimEmail,
              "roles" -> "jury").withCSRFToken)
        status(added) === SEE_OTHER
        flash(added).get("users-added") must beSome(contain("Invited (role given once they accept): 1."))
        roles(claimed.getId) must beEmpty
        AccountTokenJdbc.findByUser(claimed.getId).map(t => (t.purpose, t.contestId)) ===
          Seq((AccountTokenJdbc.Invitation, Some(contestId)))
        tokenRows(victimEmail, root.email).map(r => (r._2, r._3)) === List((AccountTokenJdbc.Invitation, Some("jury")))

        status(accept(mail.lastToken, "owner-password")) === SEE_OTHER
        roles(claimed.getId) === Seq(UserContest(claimed.getId, contestId, "jury"))
      }
    }

    "refuse root's add naming a contest that does not exist, not add to root's contest instead" in {
      testDbApp { implicit app =>
        val victimEmail = Unique.email("victim")
        val newEmail = Unique.email("new")
        implicit val mat: Materializer = app.materializer
        val contestId = newContest().getId
        val root = verifiedRoot()
        TestData.addMembership(root.getId, contestId, "organizer")
        val claimed = account(victimEmail, None, "no", password = Some("claimer-password"))
        val mail = new RecordingMail

        def addTo(contest: String, email: String) = call(userController(mail).saveUser(),
          FakeRequest(POST, "/users/save").signedInAs(root, Some(contestId))
            .withFormUrlEncodedBody("contest" -> contest, "id" -> "0", "sendInvitation" -> "true",
              "fullname" -> "Person",
              "email" -> email, "roles" -> "jury").withCSRFToken)
        // no contest has id 999: the database's ids start at 1,000,000 (testing practices §2.1a)
        val refused = addTo("999", victimEmail)
        status(refused) === NOT_FOUND
        contentAsString(refused) must contain("There is no such contest.")
        status(addTo("999", newEmail)) === NOT_FOUND
        roles(claimed.getId) must beEmpty
        User.findByEmail(newEmail) must beEmpty
        tokenRows(victimEmail, newEmail, root.email) must beEmpty
        mail.recipients must beEmpty
      }
    }

    "join a verified account, or one without a password, directly, as before" in {
      testDbApp { implicit app =>
        val verifiedEmail = Unique.email("verified")
        val placeholderEmail = Unique.email("placeholder")
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        val verified = account(verifiedEmail, None, "no", verified = true)
        val placeholder = account(placeholderEmail, None, "no", password = None)
        val mail = new RecordingMail

        status(add(mail, admin, contestId, verifiedEmail)) === SEE_OTHER
        val passwordless = add(mail, admin, contestId, placeholderEmail, "organizer")
        status(passwordless) === SEE_OTHER

        roles(verified.getId) === Seq(UserContest(verified.getId, contestId, "jury"))
        roles(placeholder.getId) === Seq(UserContest(placeholder.getId, contestId, "organizer"))
        reloaded(verified).password === verified.password
        // the passwordless account joins at once, and gets an invitation to set its password
        tokenRows(verifiedEmail, placeholderEmail, admin.email).map(r => (r._2, r._3)) ===
          List((AccountTokenJdbc.Invitation, None))
        mail.sent.filter(_._4.contains("/invitation/")).map(_._2.email).toSeq === Seq(placeholderEmail)
        // counted as joined, not invited: the role is given already, the invitation only sets a password
        val text = flash(passwordless).get("users-added").get
        text must contain("Existing accounts added to the contest: 1.")
        text must contain("Of those who joined, without a way to sign in yet: 1. The role is theirs already; " +
          "the invitation only gives them a way to sign in.")
        text must not(contain("Invited (role given once they accept)"))
      }
    }

    "join an account that signs in with Google or Wikimedia without a password invitation, greeted if asked" in {
      testDbApp { implicit app =>
        val googleEmail = Unique.email("google")
        val bothEmail = Unique.email("both")
        val unlinkedEmail = Unique.email("unlinked")
        implicit val mat: Materializer = app.materializer
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        // no password: it signs in with Google only (the identity linked by its verified address)
        val google = account(googleEmail, None, "no", password = None, verified = true)
        UserIdentityJdbc.create(UserIdentity("google", s"g-sub${Unique.tag()}", google.getId, Some(googleEmail)))
        // a password and an identity: greeted with "the password you already use", as before
        val both = account(bothEmail, None, "no", verified = true)
        UserIdentityJdbc.create(UserIdentity("wikimedia", s"w-sub${Unique.tag()}", both.getId, Some(bothEmail)))
        // an unlinked identity (a tombstone) signs in no more: an invitation sets a password
        val unlinked = account(unlinkedEmail, None, "no", password = None, verified = true)
        UserIdentityJdbc.create(UserIdentity("google", s"g-gone${Unique.tag()}", unlinked.getId, Some(unlinkedEmail)))
        UserIdentityJdbc.deleteByUser(unlinked.getId)
        val mail = new RecordingMail

        val r = addWithGoogle(mail, admin, contestId, googleEmail, Seq("localhost"))
        status(r) === SEE_OTHER
        roles(google.getId) === Seq(UserContest(google.getId, contestId, "jury"))
        AccountTokenJdbc.findByUser(google.getId) must beEmpty
        // the contest's greeting, not an invitation
        mail.sent.map(_._2.email).toSeq === Seq(googleEmail)
        mail.sent.head._4 must not(contain("/invitation/"))
        mail.sent.head._4 must contain("none needed: sign in with your Google or Wikimedia account, as you do now")
        val text = flash(r).get("users-added").get
        text must contain("Existing accounts added to the contest: 1.")
        text must not(contain("without a way to sign in yet"))
        text must not(contain("Invitations"))

        mail.sent.clear()
        status(addWithGoogle(mail, admin, contestId, bothEmail, Seq("localhost"))) === SEE_OTHER
        AccountTokenJdbc.findByUser(both.getId) must beEmpty
        mail.sent.map(_._2.email).toSeq === Seq(bothEmail)
        mail.sent.head._4 must contain("the password you already use in WLX Jury")

        mail.sent.clear()
        val gone = addWithGoogle(mail, admin, contestId, unlinkedEmail, Seq("localhost"))
        status(gone) === SEE_OTHER
        roles(unlinked.getId) === Seq(UserContest(unlinked.getId, contestId, "jury"))
        AccountTokenJdbc.findByUser(unlinked.getId).map(t => (t.purpose, t.role)) ===
          Seq((AccountTokenJdbc.Invitation, None))
        mail.sent.map(_._2.email).toSeq === Seq(unlinkedEmail)
        mail.sent.head._4 must contain("/invitation/")
        flash(gone).get("users-added") must beSome(contain("Of those who joined, without a way to sign in yet: 1."))
      }
    }

    "send the password invitation where the account's provider isn't offered: not configured, or not on this host" in {
      testDbApp { implicit app =>
        val offEmail = Unique.email("off")
        val elsewhereEmail = Unique.email("elsewhere")
        implicit val mat: Materializer = app.materializer
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        def googleOnly(email: String) = {
          val a = account(email, None, "no", password = None, verified = true)
          UserIdentityJdbc.create(UserIdentity("google", "g-" + email, a.getId, Some(email)))
          a
        }
        val off = googleOnly(offEmail)
        val elsewhere = googleOnly(elsewhereEmail)
        val mail = new RecordingMail

        // Google not configured (the test config): an invitation sets a password
        val r = add(mail, admin, contestId, offEmail)
        status(r) === SEE_OTHER
        roles(off.getId) === Seq(UserContest(off.getId, contestId, "jury"))
        AccountTokenJdbc.findByUser(off.getId).map(t => (t.purpose, t.role)) === Seq((AccountTokenJdbc.Invitation, None))
        mail.recipients === Seq(offEmail)
        mail.sent.head._4 must contain("/invitation/")
        flash(r).get("users-added") must beSome(contain("Of those who joined, without a way to sign in yet: 1."))

        // Google offered on another host only
        mail.sent.clear()
        status(addWithGoogle(mail, admin, contestId, elsewhereEmail, Seq("jury.other.example"))) === SEE_OTHER
        AccountTokenJdbc.findByUser(elsewhere.getId).map(t => (t.purpose, t.role)) ===
          Seq((AccountTokenJdbc.Invitation, None))
        mail.sent.head._4 must contain("/invitation/")
      }
    }

    "mail no greeting for an add with No role, nor for a role without access" in {
      testDbApp { implicit app =>
        val noroleEmail = Unique.email("norole")
        val boardEmail = Unique.email("board")
        val jurorEmail = Unique.email("juror")
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        val noRole = account(noroleEmail, None, "no", verified = true)
        val board = account(boardEmail, None, "no", verified = true)
        val juror = account(jurorEmail, None, "no", verified = true)
        val mail = new RecordingMail

        status(add(mail, admin, contestId, noroleEmail, User.NO_ROLE)) === SEE_OTHER
        status(add(mail, admin, contestId, boardEmail, User.BOARD_ROLE)) === SEE_OTHER
        roles(noRole.getId) === Seq(UserContest(noRole.getId, contestId, User.NO_ROLE))
        roles(board.getId) === Seq(UserContest(board.getId, contestId, User.BOARD_ROLE))
        mail.sent must beEmpty
        // a Juror still gets it
        status(add(mail, admin, contestId, jurorEmail)) === SEE_OTHER
        mail.recipients === Seq(jurorEmail)
        roles(juror.getId) === Seq(UserContest(juror.getId, contestId, "jury"))
      }
    }

    "let a role without access join directly" in {
      testDbApp { implicit app =>
        val boardEmail = Unique.email("board")
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        val unverified = account(boardEmail, None, "no")
        val mail = new RecordingMail

        status(add(mail, admin, contestId, boardEmail, "board")) === SEE_OTHER
        roles(unverified.getId) === Seq(UserContest(unverified.getId, contestId, "board"))
        mail.sent must beEmpty
      }
    }

    "not join an account by an unverified wiki account: not added, to confirm in the add row" in {
      testDbApp { implicit app =>
        val claimerEmail = Unique.email("claimer")
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        // set its own wiki account to someone else's before S2 made it read-only
        val victimWiki = s"Victim wiki${Unique.tag()}" // a wiki account no other example has
        val claimer = account(claimerEmail, None, "no", wikiAccount = Some(victimWiki))
        val mail = new RecordingMail

        val result = importUsers(mail, admin, contestId, s"User:${victimWiki.replace(' ', '_')}")
        status(result) === SEE_OTHER
        flash(result).get("users-added") must beSome(
          contain("Not added yet, as the wiki account is on an account that has not verified it: 1."))
        roles(claimer.getId) must beEmpty
        mail.sent must beEmpty
        // no account added for the wiki account: the claimer's only
        sql"SELECT id FROM users WHERE REPLACE(wiki_account, '_', ' ') = $victimWiki".map(_.long(1)).list() ===
          List(claimer.getId)

        // a role without access: harmless, joins
        status(importUsers(mail, admin, contestId, s"User:$victimWiki", "board")) === SEE_OTHER
        roles(claimer.getId) === Seq(UserContest(claimer.getId, contestId, "board"))
      }
    }
  }

  /** The edit form's fields of the account, with the role and nothing mailed. */
  private def editForm(u: User, role: String): Seq[(String, String)] =
    Seq("id" -> u.getId.toString, "fullname" -> u.fullname, "email" -> u.email, "roles" -> role)

  "a role change of a member who has an access role, email unverified or not [A-08]" should {
    "be given at once, by an admin or root, the password, the sign-in and the unverified email as they were" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        val actors = Seq("admin" -> admin, "root" -> verifiedRoot())
        val changes = Seq("jury" -> "organizer", "jury" -> "admin", "organizer" -> "admin", "organizer" -> "jury",
          "admin" -> "organizer")
        val mail = new RecordingMail
        foreach(for ((by, actor) <- actors; (from, to) <- changes) yield (by, actor, from, to)) {
          case (by, actor, from, to) =>
            val member = account(Unique.email(s"$by-$from-$to"), Some(contestId), from, password = Some("their-password"))
            val result = save(mail, actor, contestId, editForm(member, to): _*)
            status(result) === SEE_OTHER
            flash(result).get("users-added") must beNone
            roles(member.getId) === Seq(UserContest(member.getId, contestId, to))
            AccountTokenJdbc.findByUser(member.getId) must beEmpty
            PasswordSignIns.login(member.email, "their-password", PasswordUse.On).flatMap(_.id) === member.id
            User.findById(member.getId).map(u => (u.emailVerified, u.authVersion)) === Some((false, member.authVersion))
        }
        mail.sent must beEmpty
      }
    }

    "be given at once to a member without an email too" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        val wikiName = s"Wiki juror${Unique.tag()}" // a wiki account no other example has
        val wiki = TestData.createAccount(User(wikiName, "", None, Set("jury"), Some(hash("pw")), Some(contestId),
          wikiAccount = Some(wikiName)))
        status(save(new RecordingMail, admin, contestId,
          editForm(wiki, "organizer") :+ ("wikiAccount" -> wikiName): _*)) === SEE_OTHER
        roles(wiki.getId) === Seq(UserContest(wiki.getId, contestId, "organizer"))
      }
    }

    "say that the role applies already where an invitation is mailed too" in {
      testDbApp { implicit app =>
        val memberEmail = Unique.email("member")
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        val member = account(memberEmail, Some(contestId), "jury")
        val mail = new RecordingMail
        val result = save(mail, admin, contestId, editForm(member, "admin") :+ ("sendInvitation" -> "true"): _*)
        flash(result).get("users-added") must beSome(contain("the role applies already"))
        mail.recipients === Seq(memberEmail)
        roles(member.getId) === Seq(UserContest(member.getId, contestId, "admin"))
      }
    }

    "revoke a role that waits for an earlier invitation" in {
      testDbApp { implicit app =>
        val memberEmail = Unique.email("member")
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        val member = account(memberEmail, Some(contestId), "jury")
        val (_, waiting) = TestData.createLink(member.getId, AccountTokenJdbc.Invitation, member.email, Some(contestId),
          Some("organizer"), admin.id)
        status(save(new RecordingMail, admin, contestId, editForm(member, "admin"): _*)) === SEE_OTHER
        status(accept(waiting, "new-password")) === NOT_FOUND
        roles(member.getId) === Seq(UserContest(member.getId, contestId, "admin"))
      }
    }

    "wait for an invitation from a role without access, also if the account has an access role in another contest" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2)
        val (contestId, otherId, admin) = (ac.contests(0).getId, ac.contests(1).getId, ac.admin)
        foreach(User.INACTIVE_ROLES.toSeq.sorted) { from =>
          val member = account(Unique.email(from), Some(contestId), from)
          TestData.addMembership(member.getId, otherId, "admin")
          status(save(new RecordingMail, admin, contestId, editForm(member, "jury"): _*)) === SEE_OTHER
          roles(member.getId).map(m => m.contestId -> m.role).toSet === Set(contestId -> from, otherId -> "admin")
          AccountTokenJdbc.findByUser(member.getId).map(t => (t.contestId, t.role, t.unsent)) ===
            Seq((Some(contestId), Some("jury"), true))
        }
      }
    }

    "change nothing for who may not change roles: another contest's admin, an organizer, a juror, no role" in {
      testDbApp { implicit app =>
        val memberEmail = Unique.email("member")
        val otherAdminEmail = Unique.email("other-admin")
        val Seq(contestId, otherId) = newContests(2).map(_.getId)
        val member = account(memberEmail, Some(contestId), "jury")
        val actors = Seq(account(otherAdminEmail, Some(otherId), "admin", verified = true) -> otherId) ++
          Seq("organizer", "jury", "no").map(r =>
            account(Unique.email(s"actor-$r"), Some(contestId), r, verified = true) -> contestId)
        foreach(actors) { case (actor, sessionContest) =>
          implicit val mat: Materializer = app.materializer
          status(call(userController(new RecordingMail).saveUser(),
            FakeRequest(POST, "/users/save").signedInAs(actor, Some(sessionContest))
              .withFormUrlEncodedBody(("contest" -> contestId.toString) +: editForm(member, "admin"): _*).withCSRFToken))
          roles(member.getId) === Seq(UserContest(member.getId, contestId, "jury"))
        }
      }
    }

    "be refused if the access role was taken away while the save waited" in {
      testDbApp { implicit app =>
        val memberEmail = Unique.email("member")
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        val member = account(memberEmail, Some(contestId), "jury")
        val (release, held) = (new CountDownLatch(1), new CountDownLatch(1))
        val demotion = Future {
          DB.localTx { s =>
            User.lockRow(member.getId)(s)
            UserContestJdbc.updateRole(member.getId, contestId, User.NO_ROLE)(s)
            held.countDown()
            release.await(60, TimeUnit.SECONDS)
          }
        }
        held.await(30, TimeUnit.SECONDS)
        val saved = save(new RecordingMail, admin, contestId, editForm(member, "admin"): _*)
        val waited = LockWaits.lockWait(saved)
        release.countDown()
        Await.result(demotion, 30.seconds)
        waited === "LOCK WAIT"
        status(saved) === BAD_REQUEST
        contentAsString(saved) must contain("role in the contest, or their account, was changed meanwhile")
        roles(member.getId) === Seq(UserContest(member.getId, contestId, User.NO_ROLE))
      }
    }
  }

  "an admin's role change for an unverified member with a password and no access role [A-08]" should {
    "become an invitation, the role given once accepted; a direct change revokes it" in {
      testDbApp { implicit app =>
        val memberEmail = Unique.email("member")
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        val member = account(memberEmail, Some(contestId), "no")
        val mail = new RecordingMail
        // "Send an invitation email" ticked (2026-11-12: the role's invitation is mailed only then)
        def form(role: String) = Seq("id" -> member.getId.toString, "fullname" -> member.fullname,
          "email" -> member.email, "roles" -> role, "sendInvitation" -> "true")

        val result = save(mail, admin, contestId, form("jury"): _*)
        status(result) === SEE_OTHER
        flash(result).get("users-added") must beSome(contain("An invitation has been sent."))
        roles(member.getId).map(_.role) === Seq("no")
        val first = mail.lastToken

        // set directly to board (no access): the pending jury role is revoked
        status(save(mail, admin, contestId, form("board"): _*)) === SEE_OTHER
        roles(member.getId).map(_.role) === Seq("board")
        status(accept(first, "member-password")) === NOT_FOUND

        status(save(mail, admin, contestId, form("organizer"): _*)) === SEE_OTHER
        status(accept(mail.lastToken, "member-password")) === SEE_OTHER
        roles(member.getId).map(_.role) === Seq("organizer")
      }
    }
  }

  "an admin's role change from one without access to one with access [A-08]" should {
    "leave its owner a notice in the tool, and none for a change between access roles or to one without" in {
      testDbApp { implicit app =>
        val memberEmail = Unique.email("member")
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        // added with No role: no notice then
        val member = account(memberEmail, Some(contestId), User.NO_ROLE, verified = true)
        val mail = new RecordingMail
        def form(role: String) = Seq("id" -> member.getId.toString, "fullname" -> member.fullname,
          "email" -> member.email, "roles" -> role)
        def notices = AccountNotices.pending(member.getId, 0L).map(n => (n.role, n.changedFrom))

        notices must beEmpty
        status(save(mail, admin, contestId, form("jury"): _*)) === SEE_OTHER
        roles(member.getId).map(_.role) === Seq("jury")
        notices === Seq(("jury", Some(User.NO_ROLE)))
        // between access roles, and to a role without access: nothing new
        status(save(mail, admin, contestId, form("organizer"): _*)) === SEE_OTHER
        status(save(mail, admin, contestId, form(User.BOARD_ROLE): _*)) === SEE_OTHER
        notices === Seq(("jury", Some(User.NO_ROLE)))
        // from Board to an access role: one more
        status(save(mail, admin, contestId, form("jury"): _*)) === SEE_OTHER
        notices === Seq(("jury", Some(User.BOARD_ROLE)), ("jury", Some(User.NO_ROLE)))
        mail.sent must beEmpty

        // its owner's profile says what changed
        implicit val mat: Materializer = app.materializer
        val profile = call(userController(mail).editUser(member.getId),
          FakeRequest(GET, s"/users/edit/${member.getId}").signedInAs(member, Some(contestId)).withCSRFToken)
        contentAsString(profile) must contain(s"In ${ac.contest.name} ${ac.contest.year} in")
        contentAsString(profile) must contain("changed your role to Juror.")
      }
    }
  }

  "re-sending an invitation [A-07]" should {
    "be for an admin of the contest, for an unverified member or pending invitee of it, never a root account" in {
      testDbApp { implicit app =>
        val otherAdminEmail = Unique.email("other-admin")
        val jurorEmail = Unique.email("juror")
        val memberEmail = Unique.email("member")
        val rootEmail = Unique.email("root")
        val outsiderEmail = Unique.email("outsider")
        val pendingEmail = Unique.email("pending")
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(contests = 2)
        val (contestId, otherId, admin10) = (ac.contests(0).getId, ac.contests(1).getId, ac.admin)
        val admin20 = account(otherAdminEmail, Some(otherId), "admin", verified = true)
        val juror = account(jurorEmail, Some(contestId), "jury", verified = true)
        val member = account(memberEmail, Some(contestId), "jury")
        val root = account(rootEmail, None, "no", root = true)
        TestData.addMembership(root.getId, contestId, "jury")
        val outsider = account(outsiderEmail, Some(otherId), "jury")
        val mail = new RecordingMail
        def reinvite(as: User, id: Long, contestId: Long) =
          call(userController(mail).reinvite(id, contestId),
            FakeRequest(POST, s"/users/$id/invite?contestId=$contestId").signedInAs(as,
              Some(as.contestId.getOrElse(contestId)))
              .withCSRFToken)

        status(reinvite(admin20, member.getId, contestId)) === FORBIDDEN
        status(reinvite(juror, member.getId, contestId)) === FORBIDDEN
        status(reinvite(admin10, outsider.getId, contestId)) === NOT_FOUND
        status(reinvite(admin10, root.getId, contestId)) === BAD_REQUEST
        status(reinvite(admin10, juror.getId, contestId)) === BAD_REQUEST // verified already
        mail.sent must beEmpty

        status(reinvite(admin10, member.getId, contestId)) === SEE_OTHER
        mail.recipients === Seq(memberEmail)
        AccountTokenJdbc.findByUser(member.getId).map(t => (t.contestId, t.createdBy)) ===
          Seq((Some(contestId), admin10.id))

        // a pending invitee (not a member yet) keeps the pending role in the new invitation
        val pendingAccount = account(pendingEmail, None, "no")
        status(add(mail, admin10, contestId, pendingEmail, "organizer")) === SEE_OTHER
        val firstLink = mail.lastToken
        status(reinvite(admin10, pendingAccount.getId, contestId)) === SEE_OTHER
        status(accept(firstLink, "pending-password")) === NOT_FOUND
        status(accept(mail.lastToken, "pending-password")) === SEE_OTHER
        roles(pendingAccount.getId) === Seq(UserContest(pendingAccount.getId, contestId, "organizer"))
      }
    }

    "reach a verified member whose legacy password was retired (P8), and an add of such an account invite it" in {
      testDbApp { implicit app =>
        val retiredEmail = Unique.email("retired")
        val elsewhereEmail = Unique.email("elsewhere")
        val currentEmail = Unique.email("current")
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(contests = 2)
        val (contestId, otherId, admin10) = (ac.contests(0).getId, ac.contests(1).getId, ac.admin)
        val retired = account(retiredEmail, Some(contestId), "jury", verified = true)
        val elsewhere = account(elsewhereEmail, Some(otherId), "jury", verified = true)
        val withPassword = account(currentEmail, Some(contestId), "jury", verified = true)
        sql"UPDATE users SET password = ${StoredPassword.RetiredLegacy} WHERE id IN (${retired.getId}, ${elsewhere.getId})"
          .update.apply()
        val mail = new RecordingMail
        def reinvite(id: Long) =
          call(userController(mail).reinvite(id, contestId),
            FakeRequest(POST, s"/users/$id/invite?contestId=$contestId").signedInAs(admin10,
              Some(contestId)).withCSRFToken)

        // a verified member with a usable password still needs none
        status(reinvite(withPassword.getId)) === BAD_REQUEST
        mail.sent must beEmpty

        status(reinvite(retired.getId)) === SEE_OTHER
        mail.recipients === Seq(retiredEmail)
        status(accept(mail.lastToken, "new-password")) === SEE_OTHER
        PasswordSignIns.login(retiredEmail, "new-password", PasswordUse.On).flatMap(_.id) === retired.id

        // added to another contest: an invitation, not the "use your password" greeting
        status(add(mail, admin10, contestId, elsewhereEmail)) === SEE_OTHER
        mail.recipients.last === elsewhereEmail
        AccountTokenJdbc.findByUser(elsewhere.getId).map(t => (t.purpose, t.contestId)) ===
          Seq((AccountTokenJdbc.Invitation, Some(contestId)))
        status(accept(mail.lastToken, "elsewhere-password")) === SEE_OTHER
        PasswordSignIns.login(elsewhereEmail, "elsewhere-password", PasswordUse.On).flatMap(_.id) === elsewhere.id
      }
    }

    "count the invitations that could not be mailed, and log account ids only" in {
      testDbApp { implicit app =>
        val newEmail = Unique.email("new")
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        val mail = new RecordingMail
        mail.failing = true

        val (result, lines) = accountLog(LogCapture.everyThread) {
          val r = add(mail, admin, contestId, newEmail)
          status(r)
          r
        }
        flash(result).get("users-added") must beSome(contain("Invitations that could not be sent: 1."))
        tokenRows(newEmail, admin.email).size === 1
        lines must contain(beMatching("account_token_created purpose=invitation tokenId=\\d+ accountId=\\d+ .*"))
        lines must contain(beMatching("account_mail_failed purpose=invitation tokenId=\\d+ accountId=\\d+ error=.*"))
        lines.filter(_.contains("@")) must beEmpty
      }
    }
  }

  "root's reset password (P7) [R-05]" should {
    "mail a link, keep the password until it is used, set it once, and log no email or token" in {
      testDbApp { implicit app =>
        val jurorEmail = Unique.email("juror")
        implicit val mat: Materializer = app.materializer
        val contestId = newContest().getId
        val root = verifiedRoot()
        val juror = account(jurorEmail, Some(contestId), "jury", password = Some("old-password"), verified = true)
        val mail = new RecordingMail

        val (reset, lines) = accountLog(LogCapture.everyThread) {
          val r = call(userController(mail).resetPassword(juror.getId),
            FakeRequest(POST, s"/users/resetpasswd/${juror.getId}").signedInAs(root).withCSRFToken)
          status(r)
          r
        }
        status(reset) === SEE_OTHER
        flash(reset).get("password-reset") must beSome(contain("A link to set a new password has been sent"))
        mail.recipients === Seq(jurorEmail)
        val token = mail.lastToken
        lines.filter(l => l.contains("@") || l.contains(token)) must beEmpty
        PasswordSignIns.login(jurorEmail, "old-password", PasswordUse.On) must beSome

        status(invitationPage(token)) === OK
        status(accept(token, "new-password")) === SEE_OTHER
        PasswordSignIns.login(jurorEmail, "old-password", PasswordUse.On) must beNone
        PasswordSignIns.login(jurorEmail, "new-password", PasswordUse.On) must beSome
        status(accept(token, "again-password")) === NOT_FOUND
        PasswordSignIns.login(jurorEmail, "again-password", PasswordUse.On) must beNone
        roles(juror.getId) === Seq(UserContest(juror.getId, contestId, "jury"))
      }
    }

    "be refused to anyone but root, and an expired link refused" in {
      testDbApp { implicit app =>
        val jurorEmail = Unique.email("juror")
        implicit val mat: Materializer = app.materializer
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        val juror = account(jurorEmail, Some(contestId), "jury", password = Some("old-password"), verified = true)
        val mail = new RecordingMail

        val refused = call(userController(mail).resetPassword(juror.getId),
          FakeRequest(POST, s"/users/resetpasswd/${juror.getId}").signedInAs(admin, Some(contestId)).withCSRFToken)
        status(refused) === FORBIDDEN
        mail.sent must beEmpty

        val (_, token) = TestData.createLink(juror.getId, AccountTokenJdbc.PasswordReset, juror.email)
        sql"UPDATE account_token SET expires_at = NOW(3) - INTERVAL 1 SECOND WHERE token_hash = ${AccountTokenService.hash(token)}"
          .update.apply() === 1
        status(accept(token, "new-password")) === NOT_FOUND
        PasswordSignIns.login(jurorEmail, "old-password", PasswordUse.On) must beSome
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
          FakeRequest(POST, s"/users/resetpasswd/${juror.getId}")
            .withHeaders(COOKIE -> "PLAY_SESSION=x", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> root.email, "csrfToken" -> sessionToken))
          .get
        status(refused) === FORBIDDEN
        AccountTokenJdbc.findByUser(juror.getId) must beEmpty
      }
    }
  }

  "the password hasher's limits" should {
    "apply to accepting an invitation: no turn, nothing changes" in {
      testDbApp { implicit app =>
        val inviteeEmail = Unique.email("invitee")
        val invitee = TestData.createAccount(User("Invitee", inviteeEmail))
        val (_, token) = TestData.createLink(invitee.getId, AccountTokenJdbc.Invitation, invitee.email)
        val request = FakeRequest(POST, "/invitation")
          .withFormUrlEncodedBody("token" -> token, "password" -> "p4ssword",
            "repeat.password" -> "p4ssword").withCSRFToken
        val hasher = PasswordHasher.default
        val limit = hasher.settings.maxQueued
        (1 to limit).map(_ => hasher.admit()).forall(identity) must beTrue
        try {
          implicit val mat: Materializer = app.materializer
          status(call(loginController(new RecordingMail).acceptInvitation(), request)) === SERVICE_UNAVAILABLE
        } finally (1 to limit).foreach(_ => hasher.leave())
        reloaded(invitee).password must beNone
        status(accept(token, "p4ssword")) === SEE_OTHER
      }
    }
  }

  "an import line that fails (R220-1)" should {
    "list it with a reference, add the other lines, and log the failure's class and reference only" in {
      testDbApp { implicit app =>
        val firstEmail = Unique.email("first")
        val brokenEmail = Unique.email("broken")
        val lastEmail = Unique.email("last")
        implicit val mat: Materializer = app.materializer
        val ac = adminContest()
        val (contestId, admin) = (ac.contest.getId, ac.admin)
        val failing =
          new UserService(new RecordingMail, app.configuration, passwords = PasswordUse.On, tx = PoolTxRunner,
            links = new RouteAccountLinks) {
            override protected def mailInBackground(send: => Unit): Unit = send
            override def addToContest(creator: User, formUser: User, contestOpt: Option[ContestJury],
                sendInvitation: Boolean)(
                implicit messages: Messages, linkHost: LinkHost): UserService.Added =
              if (formUser.email == brokenEmail)
                throw new SQLException(s"Duplicate entry '$brokenEmail' for key 'email'")
              else super.addToContest(creator, formUser, contestOpt, sendInvitation)
          }
        val controller = new UserController(app.injector.instanceOf[ControllerComponents], failing,
          app.injector.instanceOf[BlockingExecutionContext], passwords = PasswordUse.On, tx = PoolTxRunner,
          hasher = PasswordHasher.default)
        val (result, entries) = accountLogWithThrowables(LogCapture.everyThread) {
          val r = call(controller.importUsers(Some(contestId)),
            FakeRequest(POST, s"/admin/importusers?contestId=$contestId").signedInAs(admin, Some(contestId))
              .withFormUrlEncodedBody("sendInvitation" -> "true",
                "userstoimport" -> s"$firstEmail\n$brokenEmail\n$lastEmail",
                "role" -> "jury").withCSRFToken)
          status(r)
          r
        }
        val log = entries.map(_._1)
        val failed = log.filter(_.startsWith("user_import_line_failed"))
        // the log file's text: the lines and the exceptions logged with them
        val logged = entries.flatMap { case (line, trace) => line +: trace.toSeq }.mkString("\n")
        val reference = failed.flatMap("ref=([0-9a-f]{8}) ".r.findFirstMatchIn(_).map(_.group(1)))
        status(result) === SEE_OTHER
        redirectLocation(result) must beSome(s"/admin/importusers?contestId=$contestId")
        // the import page it goes to: the admin's own input back to them, with the log line's
        // reference; no exception text
        val page = contentAsString(call(controller.showImportUsers(Some(contestId)),
          FakeRequest(GET, s"/admin/importusers?contestId=$contestId").signedInAs(admin, Some(contestId))
            .withFlash(flash(result).data.toSeq: _*).withCSRFToken))
        page must contain(s"Line 2: $brokenEmail: an error on our side (reference ${reference.head}).")
        page must not(contain("Duplicate entry"))
        User.findByEmail(firstEmail) must not(beEmpty)
        User.findByEmail(lastEmail) must not(beEmpty)
        User.findByEmail(brokenEmail) must beEmpty
        failed === Seq(
          s"user_import_line_failed ref=${reference.head} line=2 byAccountId=${admin.getId} contestId=$contestId " +
            "error=java.sql.SQLException")
        // the exception's class and stack are logged, never its message (R220-1)
        logged must contain("java.lang.Exception: java.sql.SQLException (message not logged)")
        logged must contain("UserController")
        logged must not(contain(brokenEmail))
        logged must not(contain("Duplicate entry"))
      }
    }
  }
}
