package controllers
package account.members.passwords

import ch.qos.logback.classic.Level
import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.{AccountTokenJdbc, PasswordUse, User, UserContest, UserContestJdbc, UserIdentity, UserIdentityJdbc}
import modules.BlockingExecutionContext
import org.apache.pekko.stream.Materializer
import play.api.mvc.{ControllerComponents, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test._
import play.api.{Application, Configuration}
import scalikejdbc._
import services.ShareLinkService
import services.oauth.OAuthSettings
import services.{AccountTokenService, ApiTokenService, PasswordHasher}
import testkit.CsrfTestApp.{token => csrfToken, withCsrfApp}
import testkit.Fixtures.{adminContest, verifiedRoot}
import testkit.SignIn._
import testkit.TestData
import testkit.{AccountTestSupport, LogCapture, PasswordSignIns, RecordingMail, ScopedAppDbSpec, Unique}

import scala.concurrent.Future

/** "Set password" on another account's edit page (the maintainer, 2026-11-10: "while we test and
  * learn new ways of login and reset password, let's keep good old user password edited by an
  * admin/root"): allowed exactly where a password link to share would be (root for anyone, an
  * admin for an active juror or organizer who is theirs alone), and with what using that link
  * does: the email and wiki account unverified, every session ended, API tokens revoked,
  * identities unlinked, unused links revoked.
  */
class AdminSetPasswordSpec extends ScopedAppDbSpec with AccountTestSupport {

  private def save(by: User, contestId: Option[Long], fields: (String, String)*)(implicit
      app: Application): Future[Result] = saveWith(userController(new RecordingMail), by, contestId, fields: _*)

  private def saveWith(controller: UserController, by: User, contestId: Option[Long], fields: (String, String)*)(
      implicit
      app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(controller.saveUser(),
      FakeRequest(POST, "/users/save").signedInAs(by, contestId).withFormUrlEncodedBody(fields: _*)
        .withCSRFToken)
  }

  /** The edit form of `user` as the page fills it, in `contestId` with `role`, and `changes`. */
  private def form(user: User, contestId: Option[Long], role: String, changes: (String, String)*)
      : Seq[(String, String)] =
    (Map("id" -> user.getId.toString, "fullname" -> user.fullname, "email" -> user.email,
      "wikiAccount" -> user.wikiAccount.getOrElse(""), "roles" -> role) ++
      contestId.map(c => "contest" -> c.toString) ++ changes).toSeq

  private def editPage(by: User, id: Long, contestId: Option[Long])(implicit app: Application): String = {
    implicit val mat: Materializer = app.materializer
    contentAsString(call(userController(new RecordingMail).editUser(id, contestId),
      FakeRequest(GET, s"/users/edit/$id").signedInAs(by, contestId).withCSRFToken))
  }

  private def reloaded(user: User): User = User.findById(user.getId).get

  private def roles(userId: Long): Seq[UserContest] = UserContestJdbc.findByUser(userId)

  private def storedHash(user: User): String =
    sql"SELECT password FROM users WHERE id = ${user.getId}".map(_.string(1)).single().get

  /** The part of a bcrypt hash that names it: `$2b$`, the cost and the salt. A line with the whole
    * hash, or with one cut off after the salt, contains it.
    */
  private def hashPrefix(hash: String): String = hash.take(29)

  "an admin or root setting another account's password [S-09]" should {
    "set it for an admin's juror: they sign in with it, their sessions end, the email is unverified, logged by id" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val jurorWiki = Unique.wikiName("Juror wiki")
        // the example's own, so its hash (made once per JVM for a password, testkit.TestPasswords) is too
        val oldPassword = s"old-password${Unique.tag()}"
        val juror =
          account(Unique.email("juror"), Some(contestId), "jury", password = Some(oldPassword), verified = true,
            wikiAccount = Some(jurorWiki))
        sql"UPDATE users SET wiki_account_verified_at = NOW(3) WHERE id = ${juror.getId}".update.apply()
        val apiToken = TestData.createApiToken(juror.getId, "tool", Some(30))
        UserIdentityJdbc.create(UserIdentity("google", s"juror-subject${Unique.tag()}", juror.getId))
        TestData.createLink(juror.getId, AccountTokenJdbc.PasswordReset, juror.email)
        val oldVersion = Some(reloaded(juror).authVersion.toString)
        Secured.sessionUser(juror.email, Some(contestId.toString), oldVersion, juror.id.map(_.toString)) must beSome

        // the field, with its help, in the form that has the CSRF token
        val page = editPage(admin, juror.getId, Some(contestId))
        page must contain("id=\"set-password\"")
        page must contain("autocomplete=\"new-password\"")
        page must contain("Give it to them in person.")
        page must contain("csrfToken")

        val newPassword = s"given-password${Unique.tag()}" // the example's own: no other spec's line can name it
        val before = storedHash(juror)
        val (result, lines, named) = accountLogNaming(LogCapture.ids(accounts = Seq(juror.getId))) {
          val r = save(admin, Some(contestId), form(juror, Some(contestId), "jury", "password" -> newPassword): _*)
          status(r)
          r
        }
        status(result) === SEE_OTHER
        redirectLocation(result) === Some(routes.UserController.users(Some(contestId)).url)
        flash(result).get("users-added") must beSome(contain("Password set."))
        val stored = storedHash(juror) // read before a sign-in, which may rehash it
        PasswordSignIns.login(juror.email, newPassword, PasswordUse.On).flatMap(_.id) === juror.id
        PasswordSignIns.login(juror.email, oldPassword, PasswordUse.On) must beNone
        Secured.sessionUser(juror.email, Some(contestId.toString), oldVersion, juror.id.map(_.toString)) must beNone
        ApiTokenService.authenticate(apiToken) must beNone
        UserIdentityJdbc.findByUser(juror.getId) must beEmpty
        AccountTokenJdbc.findByUser(juror.getId).filter(_.live) must beEmpty
        val after = reloaded(juror)
        after.emailVerified must beFalse
        after.wikiAccountVerified must beFalse
        after.wikiAccount === Some(jurorWiki)
        roles(juror.getId) === Seq(UserContest(juror.getId, contestId, "jury"))
        lines must contain(beMatching(s"password_set_by_admin accountId=${juror.getId} byAccountId=${admin.getId} " +
          s"contestId=$contestId emailProven=false sessionsEnded=true apiTokensRevoked=1 identitiesUnlinked=1 linksRevoked=1 " +
          "memberships="))
        // ids only: on no thread the example's addresses, the password, or the hash before or after the
        // save, whole or cut off (its first 29 characters: the algorithm, the cost and the salt)
        named.naming(juror.email, admin.email, oldPassword, newPassword, hashPrefix(before),
          hashPrefix(stored)) must beEmpty
      }
    }

    "let root set anyone's: an admin's, another root's" in {
      testDbApp { implicit app =>
        val contestId = newContest().getId
        val root = verifiedRoot()
        val otherRoot = verifiedRoot(Unique.email("root2"))
        val admin =
          account(Unique.email("admin"), Some(contestId), "admin", password = Some("old-admin"), verified = true)
        editPage(root, otherRoot.getId, None) must contain("id=\"set-password\"")

        val (results, lines) = accountLog(LogCapture.ids(accounts = Seq(admin.getId, otherRoot.getId))) {
          val a = save(root, Some(contestId), form(admin, Some(contestId), "admin", "password" -> "admin-password"): _*)
          val r = save(root, None, form(otherRoot, None, "no", "root" -> "true", "password" -> "root-password"): _*)
          (status(a), status(r))
        }
        results === ((SEE_OTHER, SEE_OTHER))
        PasswordSignIns.login(admin.email, "admin-password", PasswordUse.On).flatMap(_.id) === admin.id
        PasswordSignIns.login(otherRoot.email, "root-password", PasswordUse.On).flatMap(_.id) === otherRoot.id
        reloaded(otherRoot).isRoot must beTrue
        reloaded(otherRoot).emailVerified must beFalse
        roles(admin.getId) === Seq(UserContest(admin.getId, contestId, "admin"))
        lines must contain(
          beMatching(s"password_set_by_admin accountId=${admin.getId} byAccountId=${root.getId} contestId=$contestId .*"))
        lines must contain(beMatching(
          s"password_set_by_admin accountId=${otherRoot.getId} byAccountId=${root.getId} emailProven=false .*"))
      }
    }

    "refuse an admin for root, another admin, a member of another contest, someone outside their contest, a pending invitee or themselves" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2)
        val (admin10, contestId, otherId) = (ac.admin, ac.contest.getId, ac.contests(1).getId)
        val coAdmin =
          account(Unique.email("coadmin"), Some(contestId), "admin", password = Some("pw-coadmin"), verified = true)
        val admin20 = account(Unique.email("admin20"), Some(otherId), "admin", verified = true)
        val root = account(Unique.email("root"), None, "no", password = Some("pw-root"), root = true, verified = true)
        TestData.addMembership(root.getId, contestId, "jury")
        val both = account(Unique.email("both"), Some(contestId), "jury", password = Some("pw-both"), verified = true)
        TestData.addMembership(both.getId, otherId, "jury")
        val outsider =
          account(Unique.email("outsider"), Some(otherId), "jury", password = Some("pw-outsider"), verified = true)
        val juror10 =
          account(Unique.email("juror10"), Some(contestId), "jury", password = Some("pw-juror10"), verified = true)
        val pending = account(Unique.email("pending"), None, "no", password = Some("pw-pending"))
        val mail = new RecordingMail
        implicit val mat: Materializer = app.materializer
        status(call(userController(mail).saveUser(),
          FakeRequest(POST, "/users/save").signedInAs(admin10, Some(contestId))
            .withFormUrlEncodedBody("contest" -> contestId.toString, "id" -> "0", "fullname" -> "Pending",
              "email" -> pending.email,
              "roles" -> "jury").withCSRFToken)) === SEE_OTHER // invited, the role pending (O2)
        roles(pending.getId) must beEmpty

        val targets = Seq(coAdmin -> "pw-coadmin", root -> "pw-root", both -> "pw-both", outsider -> "pw-outsider",
          juror10 -> "pw-juror10", pending -> "pw-pending")
        val versions = targets.map { case (u, _) => u.getId -> reloaded(u).authVersion }.toMap
        def set(by: User, contestId: Long, target: User, role: String) =
          status(save(by, Some(contestId), form(target, Some(contestId), role, "password" -> "taken-over"): _*))

        // 403 through the denial page: the shared link's rule
        set(admin10, contestId, coAdmin, "admin") === FORBIDDEN
        set(admin10, contestId, root, "jury") === FORBIDDEN
        set(admin10, contestId, both, "jury") === FORBIDDEN
        // not in the admin's contest, or only invited to it: not an account they can edit
        set(admin10, contestId, outsider, "jury") === NOT_FOUND
        set(admin20, otherId, juror10, "jury") === NOT_FOUND
        set(admin10, contestId, pending, "jury") === NOT_FOUND
        // themselves: their own profile's rule, the current password
        val own = save(admin10, Some(contestId), form(admin10, Some(contestId), "admin", "password" -> "taken-over"): _*)
        status(own) === BAD_REQUEST
        contentAsString(own) must contain("The current password is not correct.")

        targets.map { case (u, password) =>
          PasswordSignIns.login(u.email, password, PasswordUse.On).flatMap(_.id)
        } === targets.map(_._1.id)
        targets.map { case (u, _) => reloaded(u).authVersion } === targets.map { case (u, _) => versions(u.getId) }
        PasswordSignIns.login(admin10.email, "taken-over", PasswordUse.On) must beNone
        // no field where it would be refused
        editPage(admin10, coAdmin.getId, Some(contestId)) must not(contain("id=\"set-password\""))
        editPage(admin10, both.getId, Some(contestId)) must not(contain("id=\"set-password\""))
        editPage(admin10, root.getId, Some(contestId)) must not(contain("id=\"set-password\""))
      }
    }

    "refuse an organizer or a juror posting another's password" in {
      testDbApp { implicit app =>
        val contestId = newContest().getId
        val organizer =
          account(Unique.email("organizer"), Some(contestId), "organizer", password = Some("pw-organizer"),
            verified = true)
        val juror = account(Unique.email("juror"), Some(contestId), "jury", password = Some("pw-juror"), verified = true)

        status(save(organizer, Some(contestId),
          form(juror, Some(contestId), "jury", "password" -> "taken-over"): _*)) === FORBIDDEN
        status(
          save(juror, Some(contestId),
            form(organizer, Some(contestId), "organizer", "password" -> "taken-over"): _*)) === FORBIDDEN
        PasswordSignIns.login(juror.email, "pw-juror", PasswordUse.On).flatMap(_.id) === juror.id
        PasswordSignIns.login(organizer.email, "pw-organizer", PasswordUse.On).flatMap(_.id) === organizer.id
        PasswordSignIns.login(juror.email, "taken-over", PasswordUse.On) must beNone
        PasswordSignIns.login(organizer.email, "taken-over", PasswordUse.On) must beNone
      }
    }

    "change nothing for a blank password, and refuse one over 72 bytes or with an email change" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val juror =
          account(Unique.email("juror"), Some(contestId), "jury", password = Some("old-password"), verified = true)
        val version = reloaded(juror).authVersion

        status(save(admin, Some(contestId),
          form(juror, Some(contestId), "jury", "password" -> "", "fullname" -> "Renamed"): _*)) ===
          SEE_OTHER
        reloaded(juror).fullname === "Renamed"
        reloaded(juror).authVersion === version
        reloaded(juror).emailVerified must beTrue

        val tooLong = save(admin, Some(contestId), form(juror, Some(contestId), "jury", "password" -> "x" * 73): _*)
        status(tooLong) === BAD_REQUEST
        contentAsString(tooLong) must contain("The password is too long")
        contentAsString(tooLong) must contain("id=\"set-password\"") // the field again, with its error

        val withEmail = save(admin, Some(contestId),
          form(juror, Some(contestId), "jury", "password" -> "new-password", "email" -> Unique.email("other")): _*)
        status(withEmail) === BAD_REQUEST
        contentAsString(withEmail) must contain("in separate saves")

        PasswordSignIns.login(juror.email, "old-password", PasswordUse.On).flatMap(_.id) === juror.id
        reloaded(juror).email === juror.email
        reloaded(juror).authVersion === version
        reloaded(juror).emailVerified must beTrue
      }
    }

    "refuse root too for an account without an email where Wikimedia sign-in is offered, and say why" in {
      testDbApp { implicit app =>
        val ac = adminContest(root = true)
        val (root, admin, contestId) = (ac.root, ac.admin, ac.contest.getId)
        val wiki = TestData.createAccount(
          User("Wiki juror", "", None, Set("jury"), None, Some(contestId),
            wikiAccount = Some(Unique.wikiName("Wiki juror"))))
        // Wikimedia sign-in offered: an account without an email signs in with it, no password
        val settings = new OAuthSettings(Configuration.from(Map(
          "oauth.wikimedia.clients" -> Seq(Map("host" -> "jury.example", "clientId" -> "wm", "clientSecret" -> "secret")))))
        val controller = new UserController(app.injector.instanceOf[ControllerComponents], userService(new RecordingMail),
          app.injector.instanceOf[BlockingExecutionContext], ThemeCookies.default, settings, passwords = PasswordUse.On,
          tx = PoolTxRunner, hasher = PasswordHasher.default)

        for (by <- Seq(root, admin)) {
          val refused =
            saveWith(controller, by, Some(contestId),
              form(wiki, Some(contestId), "jury", "password" -> "wiki-password"): _*)
          status(refused) === BAD_REQUEST
          contentAsString(refused) must contain("No password can be set for this account")
          contentAsString(refused) must not(contain("id=\"set-password\""))
        }
        reloaded(wiki).password must beNone
      }
    }

    "still refuse with password.others.not.allowed a deleted account, root's post included" in {
      testDbApp { implicit app =>
        val contestId = newContest().getId
        val root = verifiedRoot()
        val juror =
          account(Unique.email("juror"), Some(contestId), "jury", password = Some("old-password"), verified = true)
        sql"UPDATE users SET deleted_at = NOW(3) WHERE id = ${juror.getId}".update.apply()
        val before = reloaded(juror)

        val refused = save(root, None, form(juror, None, "no", "password" -> "taken-over"): _*)
        status(refused) === BAD_REQUEST
        contentAsString(refused) must contain("This account&#x27;s password can&#x27;t be set")
        reloaded(juror).password === before.password
        reloaded(juror).authVersion === before.authVersion
        reloaded(juror).emailVerified must beTrue
      }
    }

    "refuse a role change in the same save, so that nobody becomes an admin or organizer with a password the setter chose" in {
      testDbApp { implicit app =>
        val ac = adminContest(root = true)
        val (root, admin, contestId) = (ac.root, ac.admin, ac.contest.getId)
        val juror =
          account(Unique.email("juror"), Some(contestId), "jury", password = Some("old-password"), verified = true)
        val version = reloaded(juror).authVersion

        // root's Root field ticked is a role change too (root is no role value)
        for ((by, role, rootField) <- Seq((admin, "admin", None), (admin, "organizer", None), (root, "admin", None),
            (root, "jury", Some("true")))) {
          val refused = save(by, Some(contestId),
            form(juror, Some(contestId), role,
              ("password" -> "chosen-password") +: rootField.map("root" -> _).toSeq: _*): _*)
          status(refused) === BAD_REQUEST
          contentAsString(refused) must contain("Change the role and set the password in separate saves.")
        }
        roles(juror.getId) === Seq(UserContest(juror.getId, contestId, "jury"))
        reloaded(juror).isRoot must beFalse
        PasswordSignIns.login(juror.email, "old-password", PasswordUse.On).flatMap(_.id) === juror.id
        PasswordSignIns.login(juror.email, "chosen-password", PasswordUse.On) must beNone
        reloaded(juror).authVersion === version
        reloaded(juror).emailVerified must beTrue
      }
    }

    "let root set the password of an account in no contest, the role list's first option posted with it" in {
      testDbApp { implicit app =>
        val root = verifiedRoot()
        val loner = account(Unique.email("loner"), None, "no", password = Some("old-password"), verified = true)
        UserContestJdbc.findByUser(loner.getId) must beEmpty

        val result = save(root, None, form(loner, None, User.FORM_ROLES.head, "password" -> "loner-password"): _*)
        status(result) === SEE_OTHER
        PasswordSignIns.login(loner.email, "loner-password", PasswordUse.On).flatMap(_.id) === loner.id
        UserContestJdbc.findByUser(loner.getId) must beEmpty
        reloaded(loner).isRoot must beFalse
      }
    }

    "refuse under the account's lock once the account joined a contest the admin doesn't run" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2)
        val (admin, contestId, otherId) = (ac.admin, ac.contest.getId, ac.contests(1).getId)
        val juror =
          account(Unique.email("juror"), Some(contestId), "jury", password = Some("old-password"), verified = true)
        val actor = User.findInContest(admin.getId, contestId).get
        // the controller's check passed on the page; the account joins the other contest before the save
        TestData.addMembership(juror.getId, otherId, "jury")
        val (result, lines) = accountLog(LogCapture.ids(accounts = Seq(juror.getId))) {
          AccountTokenService.setPasswordByAdmin(actor, juror.getId, Some(contestId), hash("late-password"),
            wikimediaSignIn = false, passwords = PasswordUse.On)
        }
        result must beLeft(ShareLinkService.OtherContest: ShareLinkService.Refusal)
        lines must contain(s"password_set_by_admin_refused reason=share_link_other_contest accountId=${juror.getId} " +
          s"byAccountId=${admin.getId}")
        PasswordSignIns.login(juror.email, "old-password", PasswordUse.On).flatMap(_.id) === juror.id
        reloaded(juror).emailVerified must beTrue
      }
    }

    "log the 403 on security.authz, and refuse an inactive member" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val coAdmin =
          account(Unique.email("coadmin"), Some(contestId), "admin", password = Some("pw-coadmin"), verified = true)
        val inactive =
          account(Unique.email("inactive"), Some(contestId), "no", password = Some("pw-inactive"), verified = true)

        val (statuses, logged) = LogCapture.ids(accounts = Seq(admin.getId)).events("security.authz") {
          Seq(
            status(save(admin, Some(contestId), form(coAdmin, Some(contestId), "admin", "password" -> "taken-over"): _*)),
            status(save(admin, Some(contestId), form(inactive, Some(contestId), "no", "password" -> "taken-over"): _*)))
        }
        val lines = logged.filter(_.getLevel == Level.WARN).map(_.getFormattedMessage) // the denials' level
        statuses === Seq(FORBIDDEN, FORBIDDEN)
        lines must contain(beMatching(s"authorization_denied ref=\\w{8} accountId=${admin.getId} method=POST " +
          s"path=\"/users/save\" .*targetContestId=$contestId resource=\"account:${coAdmin.getId}\" .*" +
          "reason=share_link_target_role.*"))
        lines must contain(beMatching(s"authorization_denied .*resource=\"account:${inactive.getId}\" .*" +
          "reason=share_link_reset_not_active_member.*"))
        PasswordSignIns.login(coAdmin.email, "pw-coadmin", PasswordUse.On).flatMap(_.id) === coAdmin.id
        PasswordSignIns.login(inactive.email, "pw-inactive", PasswordUse.On).flatMap(_.id) === inactive.id
      }
    }

    "need the CSRF token, through the router" in {
      withCsrfApp { app =>
        implicit val a: Application = app
        val root = verifiedRoot()
        val juror = account(Unique.email("juror"), None, "no", password = Some("old-password"), verified = true)
        val sessionToken = csrfToken(app)
        val refused = route(app,
          FakeRequest(POST, "/users/save")
            .withHeaders(COOKIE -> "PLAY_SESSION=x", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> root.email, "csrfToken" -> sessionToken)
            .withFormUrlEncodedBody(form(juror, None, "no", "password" -> "taken-over"): _*))
          .get
        status(refused) === FORBIDDEN
        PasswordSignIns.login(juror.email, "old-password", PasswordUse.On).flatMap(_.id) === juror.id
        PasswordSignIns.login(juror.email, "taken-over", PasswordUse.On) must beNone
      }
    }
  }
}
