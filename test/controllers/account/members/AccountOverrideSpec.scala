package controllers
package account.members

import db.scalikejdbc.PasswordUse
import db.scalikejdbc.{
  AccountChange,
  AccountChangeJdbc,
  AccountTokenJdbc,
  PoolTxRunner,
  User,
  UserContestJdbc,
  UserIdentity,
  UserIdentityJdbc
}
import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.{ControllerComponents, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc._
import services.AccountTokenService
import services.PasswordSignIn
import testkit.Fixtures.{adminContest, verifiedRoot}
import testkit.SignIn._
import testkit.TestData
import testkit.{AccountTestSupport, RecordingMail, ScopedAppDbSpec, Unique}
import views.ExternalLinksCheck

import scala.concurrent.Future
import scala.util.Try

/** The maintainer's decisions of 2026-11-12 on account management after 26.11:
  *  1. an admin who may edit an account ([[UserController.canEditAccount]]), or root, changes its
  *     email directly, password or not: unverified, the password kept, sessions ended;
  *  2. invitations are mailed on an add, an import and an edit only if "Send an invitation
  *     email" is ticked (unticked by default);
  *  3. a verified former address gets a short notice (the new address masked, who changed it);
  *  4. the account change log (V96): written with each change to another person's account,
  *     never for a refused one, and read only by the contest's admins and root.
  * One's own email change still goes through the link ([[OwnAccountSpec]]).
  */
class AccountOverrideSpec extends ScopedAppDbSpec with AccountTestSupport {

  private def save(mail: RecordingMail, by: User, contestId: Option[Long], fields: (String, String)*)(implicit
      app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(mail).saveUser(),
      FakeRequest(POST, "/users/save").signedInAs(by, contestId)
        .withFormUrlEncodedBody(fields: _*).withCSRFToken)
  }

  private def importUsers(mail: RecordingMail, by: User, contestId: Long, fields: (String, String)*)(implicit
      app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(mail).importUsers(Some(contestId)),
      FakeRequest(POST, s"/admin/importusers?contestId=$contestId").signedInAs(by, Some(contestId))
        .withFormUrlEncodedBody(fields: _*).withCSRFToken)
  }

  /** Another member's edit form in the contest, as the page fills it, with `changes`. */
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

  private def changesPage(by: User, contestId: Long, session: Option[Long])(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(new AccountChangeController(app.injector.instanceOf[ControllerComponents], PoolTxRunner).changes(contestId),
      FakeRequest(GET, s"/admin/account-changes?contestId=$contestId").signedInAs(by, session).withCSRFToken)
  }

  private def usersPage(by: User, contestId: Long)(implicit app: Application): String = {
    implicit val mat: Materializer = app.materializer
    contentAsString(call(userController(new RecordingMail).users(Some(contestId)),
      FakeRequest(GET, s"/admin/users?contestId=$contestId").signedInAs(by, Some(contestId)).withCSRFToken))
  }

  private def reloaded(user: User): User = User.findById(user.getId).get

  private def log(userId: Long): Seq[AccountChange] = AccountChangeJdbc.findByUser(userId, None, 100)

  private def authVersion(id: Long): Int =
    sql"SELECT auth_version FROM users WHERE id = $id".map(_.int(1)).single().get

  "the users page's links to Commons" should {
    "open in a new tab, the user page's with Commons' mark, the talk and email buttons unmarked" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val jane = Unique.wikiName("Jane Doe")
        account(Unique.email("wiki"), Some(contestId), "jury", wikiAccount = Some(jane))
        val doc = Jsoup.parse(usersPage(admin, contestId))
        // the user page and the talk page, the name in a link's form (`_` for a space)
        val link = jane.replace(' ', '_')
        (doc.select(s"a[href^=https://commons.wikimedia.org/wiki/User:$link]").size === 1) and
          (doc.select(s"a[href*=User_talk:$link]").size must be_>=(1)) and
          (ExternalLinksCheck.problems(doc) must beEmpty) and
          // and the guide's help links (HelpLinks), on GitHub
          (ExternalLinksCheck.sites(doc) === Set("commons", "other"))
      }
    }
  }

  "an admin's change of another account's email" should {
    "be made directly for an account with a password and a verified address, which keeps the password" in {
      testDbApp { implicit app =>
        val contestId = newContest().getId
        val admin =
          account(Unique.email("admin"), Some(contestId), "admin", verified = true).copy(fullname = "Anna Admin")
        User.updateUser(admin.getId, "Anna Admin", None)
        val juror =
          account(Unique.email("placeholder"), Some(contestId), "jury", password = Some("pw-juror"), verified = true)
        UserIdentityJdbc.create(UserIdentity("google", s"g-1${Unique.tag()}", juror.getId, Some(juror.email), None))
        val version = authVersion(juror.getId)
        val mail = new RecordingMail
        // typed with capitals, stored in lower case
        val newEmail = Unique.email("juror", "example.org")
        val typed = newEmail.capitalize.replace("@example.org", "@Example.org")

        val result = save(mail, admin, Some(contestId),
          form(juror, Some(contestId), "jury", "email" -> typed,
            "comment" -> "address from the WLE team list"): _*)
        status(result) === SEE_OTHER
        val notice = flash(result).get("users-added").getOrElse("")
        notice must contain(newEmail)
        notice must contain("current password")
        notice must contain("notice was emailed to the former address")

        val changed = reloaded(juror)
        changed.email === newEmail
        changed.emailVerified must beFalse
        // the same password, with the new address; the old address signs in no more
        PasswordSignIn.login(newEmail, "pw-juror", PasswordUse.On) must beSome
        PasswordSignIn.login(juror.email, "pw-juror", PasswordUse.On) must beNone
        authVersion(juror.getId) must not(beEqualTo(version))
        UserIdentityJdbc.findByUser(juror.getId) must beEmpty
        // its existing membership stays: it still votes in its rounds
        UserContestJdbc.findByUser(juror.getId).map(m => (m.contestId, m.role)) === Seq((contestId, "jury"))

        // no invitation (unticked), only the short notice to the former, verified address
        mail.recipients === Seq(juror.email)
        val body = mail.sent.head._4
        body must contain("j***@example.org")
        body must contain("Anna Admin")
        body must not(contain("http"))
        body must not(contain(newEmail))
        AccountTokenJdbc.findByUser(juror.getId) must beEmpty

        val entries = log(juror.getId)
        entries.map(e => (e.field, e.oldValue, e.newValue, e.mailSent, e.contestId, e.actorId, e.comment)) ===
          Seq((AccountChangeJdbc.Email, Some(juror.email), Some(newEmail), Some(true), Some(contestId),
            admin.getId, Some("address from the WLE team list")))
      }
    }

    "send no notice when the former address was unverified, and an invitation only if ticked" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val first = account(Unique.email("first"), Some(contestId), "jury", password = Some("pw-1"))
        val second = account(Unique.email("second"), Some(contestId), "jury", password = Some("pw-2"))
        val (firstNew, secondNew) = (Unique.email("first.new"), Unique.email("second.new"))
        val mail = new RecordingMail

        status(save(mail, admin, Some(contestId), form(first, Some(contestId), "jury", "email" -> firstNew): _*)) ===
          SEE_OTHER
        mail.sent must beEmpty
        reloaded(first).email === firstNew
        PasswordSignIn.login(firstNew, "pw-1", PasswordUse.On) must beSome
        log(first.getId).map(e => (e.field, e.mailSent)) === Seq((AccountChangeJdbc.Email, Some(false)))

        val ticked = save(mail, admin, Some(contestId),
          form(second, Some(contestId), "jury", "email" -> secondNew,
            "sendInvitation" -> "true"): _*)
        status(ticked) === SEE_OTHER
        flash(ticked).get("users-added") must beSome(contain("An invitation has been sent"))
        mail.recipients === Seq(secondNew)
        AccountTokenService.check(mail.lastToken, AccountTokenJdbc.SetsPassword) must beRight
        // until the invitation is used, the password still signs in
        PasswordSignIn.login(secondNew, "pw-2", PasswordUse.On) must beSome
        log(second.getId).map(e => (e.field, e.mailSent)) ===
          Seq((AccountChangeJdbc.Invitation, Some(true)), (AccountChangeJdbc.Email, Some(false)))
      }
    }

    "be made directly by root, for an account in a contest root is not in" in {
      testDbApp { implicit app =>
        val contestId = newContest().getId
        val root = verifiedRoot()
        val juror = account(Unique.email("juror"), Some(contestId), "jury", password = Some("pw-juror"), verified = true)
        val moved = Unique.email("moved")
        val mail = new RecordingMail

        status(save(mail, root, None, form(juror, Some(contestId), "jury", "email" -> moved): _*)) === SEE_OTHER
        reloaded(juror).email === moved
        PasswordSignIn.login(moved, "pw-juror", PasswordUse.On) must beSome
        mail.recipients === Seq(juror.email) // the notice only, no confirmation link
        mail.sent.head._4 must not(contain("http"))
        log(juror.getId).map(e => (e.field, e.actorId, e.contestId)) === Seq(
          (AccountChangeJdbc.Email, root.getId, Some(contestId)))
      }
    }

    "be refused, writing and logging nothing, for a taken address, for an account the admin may not edit, " +
      "with a password set, or with a comment over 500 characters" in {
        testDbApp { implicit app =>
          val ac = adminContest(contests = 2)
          val (admin, contestId, otherId) = (ac.admin, ac.contest.getId, ac.contests(1).getId)
          val juror =
            account(Unique.email("juror"), Some(contestId), "jury", password = Some("pw-juror"), verified = true)
          val taken = account(Unique.email("taken"), Some(contestId), "jury")
          // also in another contest: only its role here may change
          val shared = account(Unique.email("shared"), Some(contestId), "jury", password = Some("pw"), verified = true)
          val newEmail = Unique.email("new")
          TestData.addMembership(shared.getId, otherId, "jury")
          val mail = new RecordingMail

          // the taken address in capitals
          val takenResult =
            save(mail, admin, Some(contestId),
              form(juror, Some(contestId), "jury", "email" -> taken.email.toUpperCase): _*)
          status(takenResult) === BAD_REQUEST
          contentAsString(takenResult) must contain("This email is already used by another account.")
          val other = save(mail, admin, Some(contestId), form(shared, Some(contestId), "jury", "email" -> newEmail): _*)
          status(other) === BAD_REQUEST
          contentAsString(other) must contain("also in other contests")
          val withPassword = save(mail, admin, Some(contestId),
            form(juror, Some(contestId), "jury", "email" -> newEmail,
              "password" -> "chosen-password"): _*)
          status(withPassword) === BAD_REQUEST
          val longComment = save(mail, admin, Some(contestId),
            form(juror, Some(contestId), "jury", "email" -> newEmail,
              "comment" -> "x" * 501): _*)
          status(longComment) === BAD_REQUEST
          // the comment is shown again, with its error
          Jsoup.parse(contentAsString(longComment)).select("input[name=comment]").attr("value") === "x" * 501

          reloaded(juror).email === juror.email
          reloaded(shared).email === shared.email
          PasswordSignIn.login(juror.email, "pw-juror", PasswordUse.On) must beSome
          mail.sent must beEmpty
          // the changes by the example's admin, of its accounts or in its contests: other examples' rows stay
          sql"""SELECT COUNT(*) FROM account_change WHERE actor_id = ${admin.getId}
                OR user_id IN (${Seq(juror, taken, shared).map(_.getId)}) OR contest_id IN ($contestId, $otherId)"""
            .map(_.long(1)).single() === Some(0L)
        }
      }
  }

  "one's own email change" should {
    "still go through the link mailed to the new address, and not be in the change log" in {
      testDbApp { implicit app =>
        val contestId = newContest().getId
        val juror = account(Unique.email("juror"), Some(contestId), "jury", password = Some("pw-juror"), verified = true)
        val mine = Unique.email("mine")
        val mail = new RecordingMail
        status(save(mail, juror, Some(contestId), "id" -> juror.getId.toString, "fullname" -> juror.fullname,
          "email" -> mine, "currentPassword" -> "pw-juror")) === SEE_OTHER
        reloaded(juror).email === juror.email
        mail.recipients === Seq(mine)
        val body = mail.sent.head._4
        // what it is about: the account's profile, the site
        body must contain("profile page in WLX Jury (jury.wle.org.ua)")
        body must contain("/email/confirm/")
        log(juror.getId) must beEmpty
      }
    }
  }

  "the invitation mail" should {
    "not be sent on an add or an import unless asked for, and say so" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val mail = new RecordingMail
        val (newEmail, importedEmail, mailed, imported2) =
          (Unique.email("new"), Unique.email("imported"), Unique.email("mailed"), Unique.email("imported2"))

        val added = save(mail, admin, Some(contestId), "id" -> "0", "fullname" -> "New", "email" -> newEmail,
          "roles" -> "jury", "contest" -> contestId.toString)
        status(added) === SEE_OTHER
        flash(added).get("users-added") must beSome(contain("Invitations not emailed, as chosen: 1"))
        val imported = importUsers(mail, admin, contestId, "userstoimport" -> importedEmail, "role" -> "jury")
        status(imported) === SEE_OTHER
        flash(imported).get("users-added") must beSome(contain("Invitations not emailed, as chosen: 1"))
        mail.sent must beEmpty
        val created = User.findByEmail(newEmail).head
        AccountTokenJdbc.findByUser(created.getId) must beEmpty
        log(created.getId).map(e => (e.field, e.newValue)) ===
          Seq((AccountChangeJdbc.Role, Some("jury")), (AccountChangeJdbc.AccountCreated, Some(newEmail)))
        // the member's row offers the envelope and a link to share instead
        val page = Jsoup.parse(usersPage(admin, contestId))
        page.select(s"form[action=/users/${created.getId}/invite?contestId=$contestId]").size === 1
        page.select(s"form[action=/users/${created.getId}/invitation/share?contestId=$contestId]").size === 1
        page.select("input#add-user-send-invitation[form=add-user]").hasAttr("checked") must beFalse

        status(save(mail, admin, Some(contestId), "id" -> "0", "fullname" -> "Mailed", "email" -> mailed,
          "roles" -> "jury", "contest" -> contestId.toString, "sendInvitation" -> "true")) === SEE_OTHER
        status(importUsers(mail, admin, contestId, "userstoimport" -> imported2, "role" -> "jury",
          "sendInvitation" -> "true")) === SEE_OTHER
        mail.recipients === Seq(mailed, imported2)
      }
    }

    "keep an invitation an existing account needs unsent, shown as not sent, until the admin sends it" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2)
        val (admin, contestId, otherId) = (ac.admin, ac.contest.getId, ac.contests(1).getId)
        // an unverified account with a password elsewhere: an access role waits for an invitation (O2)
        val known = account(Unique.email("known"), Some(otherId), "jury", password = Some("pw"))
        val mail = new RecordingMail

        val added = save(mail, admin, Some(contestId), "id" -> "0", "fullname" -> "Known", "email" -> known.email,
          "roles" -> "jury", "contest" -> contestId.toString)
        status(added) === SEE_OTHER
        mail.sent must beEmpty
        UserContestJdbc.findByUser(known.getId).map(_.contestId) === Seq(otherId)
        val pending = AccountTokenJdbc.findByUser(known.getId)
        pending.map(t => (t.purpose, t.role, t.unsent, t.live)) === Seq(
          (AccountTokenJdbc.Invitation, Some("jury"), true, true))
        val page = Jsoup.parse(usersPage(admin, contestId))
        page.select("table.pending-invitations tbody tr").text must contain("Not sent")
        page.select("table.pending-invitations button.reinvite").text === "Send the invitation"
        log(known.getId).map(e => (e.field, e.newValue, e.mailSent)) ===
          Seq((AccountChangeJdbc.Invitation, Some("jury"), Some(false)))

        implicit val mat: Materializer = app.materializer
        status(call(userController(mail).reinvite(known.getId, contestId),
          FakeRequest(POST, s"/users/${known.getId}/invite").signedInAs(admin,
            Some(contestId)).withCSRFToken)) === SEE_OTHER
        mail.recipients === Seq(known.email)
        AccountTokenJdbc.findByUser(known.getId).filter(_.live).map(t => (t.role, t.unsent)) === Seq(
          (Some("jury"), false))
      }
    }
  }

  "the account change log" should {
    "record a role change, a name and a password set, with the comment" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val juror = account(Unique.email("juror"), Some(contestId), "jury", verified = true)
        val mail = new RecordingMail
        status(save(mail, admin, Some(contestId),
          form(juror, Some(contestId), "organizer", "fullname" -> "Juror Renamed",
            "comment" -> "moved to the organizers"): _*)) === SEE_OTHER
        status(
          save(mail, admin, Some(contestId),
            form(reloaded(juror), Some(contestId), "organizer", "password" -> "chosen-pw"): _*)) ===
          SEE_OTHER
        log(juror.getId).map(e => (e.field, e.oldValue, e.newValue, e.comment)).toSet === Set(
          (AccountChangeJdbc.Password, None, None, None),
          (AccountChangeJdbc.Role, Some("jury"), Some("organizer"), Some("moved to the organizers")),
          (AccountChangeJdbc.Name, Some(juror.email), Some("Juror Renamed"), Some("moved to the organizers")))
      }
    }

    "be shown to the contest's admins and root only" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2)
        val (admin, contestId, otherId) = (ac.admin, ac.contest.getId, ac.contests(1).getId)
        val organizer = account(Unique.email("organizer"), Some(contestId), "organizer", verified = true)
        val juror = account(Unique.email("juror"), Some(contestId), "jury", password = Some("pw"), verified = true)
        val otherAdmin = account(Unique.email("other.admin"), Some(otherId), "admin", verified = true)
        // another juror: the changed one's sessions ended with its email
        val juror2 = account(Unique.email("juror2"), Some(contestId), "jury", password = Some("pw"), verified = true)
        val root = verifiedRoot()
        val jNew = Unique.email("j.new")
        status(save(new RecordingMail, admin, Some(contestId),
          form(juror, Some(contestId), "jury", "email" -> jNew,
            "comment" -> "typo fixed"): _*)) === SEE_OTHER
        // root's change outside a contest: not in the contest's log
        AccountChangeJdbc.create(juror.getId, root.getId, None, AccountChangeJdbc.SessionsEnded)

        val forAdmin = changesPage(admin, contestId, Some(contestId))
        status(forAdmin) === OK
        val page = Jsoup.parse(contentAsString(forAdmin))
        page.select("table.account-changes tbody tr").size === 1
        page.select("table.account-changes tbody tr").text must contain(jNew)
        page.select("table.account-changes tbody tr").text must contain("typo fixed")
        page.select("table.account-changes tbody tr").text must contain("notice to the former address queued")
        status(changesPage(root, contestId, None)) === OK

        status(changesPage(organizer, contestId, Some(contestId))) === FORBIDDEN
        status(changesPage(juror2, contestId, Some(contestId))) === FORBIDDEN
        status(changesPage(otherAdmin, contestId, Some(otherId))) === FORBIDDEN
        contentAsString(changesPage(otherAdmin, contestId, Some(otherId))) must not(contain(jNew))

        // the edit page: the admin, this contest's entries; root, all of them
        val adminEdit = Jsoup.parse(editPage(admin, juror.getId, Some(contestId)))
        adminEdit.select("#account-changes tbody tr").size === 1
        // at the page's width, not in the form's narrow column; on a narrow screen it scrolls in its
        // own box, a region the keyboard can focus, named by the section's heading
        adminEdit.select("#edit-user").size === 1
        adminEdit.select("#edit-user #account-changes").size === 0
        adminEdit.select("div.row > section.col-12#account-changes").size === 1
        val box = adminEdit.select("#account-changes > div.table-responsive").first()
        box.select("> table.account-changes").size === 1
        (box.attr("tabindex"), box.attr("role"), box.attr("aria-labelledby")) === (("0", "region",
          "account-changes-title"))
        // the contest's own page keeps its plain box
        Jsoup.parse(contentAsString(forAdmin)).select("div.table-responsive[role]").size === 0
        val rootEdit = Jsoup.parse(editPage(root, juror.getId, Some(contestId)))
        rootEdit.select("#account-changes tbody tr").size === 2
        // the users page links to it
        Jsoup.parse(usersPage(admin, contestId)).select("a.account-changes-link").attr("href") ===
          s"/admin/account-changes?contestId=$contestId"
      }
    }
  }

  "the review of 2026-11-12" should {
    "not let an admin hand a co-admin's account to an address they set: no invitation, no re-send, no link" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val Seq(contestId, otherId) = newContests(2).map(_.getId)
        val adminA = account(Unique.email("a"), Some(contestId), "admin", verified = true)
        TestData.addMembership(adminA.getId, otherId, "admin")
        val adminB = account(Unique.email("b"), Some(contestId), "admin", password = Some("pw-b"), verified = true)
        val alias = Unique.email("a.alias")
        val mail = new RecordingMail

        // B's contests are all A's: A may change the address (canEditAccount), but not hand it a password
        val changed = save(mail, adminA, Some(contestId),
          form(adminB, Some(contestId), "admin", "email" -> alias,
            "sendInvitation" -> "true"): _*)
        status(changed) === SEE_OTHER
        flash(changed).get("users-added") must beSome(contain("No invitation can be sent to this account."))
        reloaded(adminB).email === alias
        mail.recipients === Seq(adminB.email) // the notice to B's former address only

        val resent = call(userController(mail).reinvite(adminB.getId, contestId),
          FakeRequest(POST, s"/users/${adminB.getId}/invite").signedInAs(adminA, Some(contestId)).withCSRFToken)
        status(resent) === BAD_REQUEST
        status(call(userController(mail).shareInvitation(adminB.getId, contestId),
          FakeRequest(POST, s"/users/${adminB.getId}/invitation/share").signedInAs(adminA,
            Some(contestId)).withCSRFToken)) === FORBIDDEN
        // nor through an add of the new address to A's other contest (O2)
        val added = save(mail, adminA, Some(otherId), "id" -> "0", "fullname" -> "B", "email" -> alias,
          "roles" -> "jury", "contest" -> otherId.toString, "sendInvitation" -> "true")
        status(added) === SEE_OTHER
        flash(added).get("users-added") must beSome(contain("Accounts no invitation can be sent to"))
        mail.recipients === Seq(adminB.email)
        AccountTokenJdbc.findByUser(adminB.getId).filter(_.live) must beEmpty
        PasswordSignIn.login(alias, "pw-b", PasswordUse.On) must beSome

        // root may: the address is the one root wants
        val root = verifiedRoot()
        status(call(userController(mail).reinvite(adminB.getId, contestId),
          FakeRequest(POST, s"/users/${adminB.getId}/invite").signedInAs(root,
            Some(contestId)).withCSRFToken)) === SEE_OTHER
        mail.recipients.last === alias
      }
    }

    "refuse an admin's change of a root account's email, and of one that worked in another contest" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2)
        val (admin, contestId, otherId) = (ac.admin, ac.contest.getId, ac.contests(1).getId)
        val rootAccount = account(Unique.email("chief"), None, "no", root = true, verified = true)
        TestData.addMembership(rootAccount.getId, contestId, "jury")
        val past = account(Unique.email("past"), Some(contestId), "jury", password = Some("pw"), verified = true)
        val roundId = sql"INSERT INTO round (number, contest_id, rates, created_at) VALUES (1, $otherId, 1, NOW())"
          .updateAndReturnGeneratedKey.apply()
        sql"INSERT INTO round_user (user_id, round_id, role, active) VALUES (${past.getId}, $roundId, 'jury', 0)"
          .update.apply()
        val mail = new RecordingMail

        val forRoot =
          save(mail, admin, Some(contestId),
            form(rootAccount, Some(contestId), "jury", "email" -> Unique.email("x")): _*)
        status(forRoot) === BAD_REQUEST
        val forPast =
          save(mail, admin, Some(contestId), form(past, Some(contestId), "jury", "email" -> Unique.email("y")): _*)
        status(forPast) === BAD_REQUEST
        contentAsString(forPast) must contain("also in other contests")
        reloaded(rootAccount).email === rootAccount.email
        reloaded(past).email === past.email
        mail.sent must beEmpty
        // the changes by the example's admin, of its accounts or in its contests: other examples' rows stay
        sql"""SELECT COUNT(*) FROM account_change WHERE actor_id = ${admin.getId}
              OR user_id IN (${rootAccount.getId}, ${past.getId}) OR contest_id IN ($contestId, $otherId)"""
          .map(_.long(1)).single() === Some(0L)
      }
    }

    "decide inside the transaction: a taken address, an address changed meanwhile, the unique key" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val juror = account(Unique.email("juror"), Some(contestId), "jury", password = Some("pw"), verified = true)
        val other = account(Unique.email("other"), Some(contestId), "jury")
        val service = userService(new RecordingMail)
        DB.localTx(implicit s =>
          service.changeEmailByAdmin(admin, juror.getId, other.email.toUpperCase, Some(contestId), None)) ===
          Left("error.email.already.exist")
        DB.localTx(implicit s =>
          service.changeEmailByAdmin(admin, juror.getId, Unique.email("new"), Some(contestId), None,
            expectedOld = Some(Unique.email("stale")))) === Left("user.email.changed.meanwhile")
        reloaded(juror).email === juror.email
        log(juror.getId) must beEmpty

        // only users.email's duplicate key reads as a taken address, not any integrity violation (user 999999
        // and actor 1: ids no account has, the database's start at 1,000,000)
        val duplicate = Try(sql"UPDATE users SET email = ${other.email} WHERE id = ${juror.getId}".update.apply())
          .failed.get
        UserController.isDuplicateKey(duplicate) must beTrue
        val foreignKey =
          Try(sql"INSERT INTO account_change (user_id, actor_id, field) VALUES (999999, 1, 'email')".update.apply())
            .failed.get
        UserController.isDuplicateKey(foreignKey) must beFalse
      }
    }

    "log root's change in the account's contest only, never root's session contest" in {
      testDbApp { implicit app =>
        val Seq(contestId, otherId) = newContests(2).map(_.getId)
        val root = verifiedRoot()
        val admin20 = account(Unique.email("admin20"), Some(otherId), "admin", verified = true)
        val loose = account(Unique.email("loose"), None, "no", password = Some("pw"), verified = true)
        val looseNew = Unique.email("loose.new")
        val mail = new RecordingMail
        status(save(mail, root, Some(otherId), "id" -> loose.getId.toString, "fullname" -> "Loose One",
          "email" -> looseNew)) === SEE_OTHER
        reloaded(loose).email === looseNew
        log(loose.getId).map(e => (e.field, e.contestId)).toSet ===
          Set((AccountChangeJdbc.Email, None), (AccountChangeJdbc.Name, None))
        val page = Jsoup.parse(contentAsString(changesPage(admin20, otherId, Some(otherId))))
        page.select("table.account-changes tbody tr").size === 0
        page.text must not(contain("loose"))
      }
    }

    "not revert an address changed meanwhile from a stale page, and refuse an edit of it" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val juror = account(Unique.email("juror"), Some(contestId), "jury", password = Some("pw"), verified = true)
        val moved = Unique.email("moved")
        val mail = new RecordingMail
        // the page showed the juror's address; someone else changed it since
        sql"UPDATE users SET email = $moved WHERE id = ${juror.getId}".update.apply()
        status(save(mail, admin, Some(contestId),
          form(juror, Some(contestId), "jury", "fullname" -> "Renamed",
            "emailWas" -> juror.email): _*)) === SEE_OTHER
        reloaded(juror).email === moved
        reloaded(juror).fullname === "Renamed"
        val edited = save(mail, admin, Some(contestId),
          form(juror, Some(contestId), "jury", "email" -> Unique.email("mine"),
            "emailWas" -> juror.email): _*)
        status(edited) === BAD_REQUEST
        contentAsString(edited) must contain("changed by someone else meanwhile")
        reloaded(juror).email === moved
      }
    }
  }

  "the follow-up review of 2026-11-12" should {
    "not let an admin hand a co-admin who signs in only with Google to an address they set" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val contestId = newContest().getId
        val adminA = account(Unique.email("a"), Some(contestId), "admin", verified = true)
        // accepted with Google: no password, an identity
        val adminB = account(Unique.email("b"), Some(contestId), "admin", password = None, verified = true)
        UserIdentityJdbc.create(
          UserIdentity("google", s"b-subject${Unique.tag()}", adminB.getId, Some(adminB.email), None))
        val mail = new RecordingMail

        val changed = save(mail, adminA, Some(contestId),
          form(adminB, Some(contestId), "admin", "email" -> Unique.email("a.alias"),
            "sendInvitation" -> "true"): _*)
        status(changed) === SEE_OTHER
        flash(changed).get("users-added") must beSome(contain("No invitation can be sent to this account."))
        User.emailSetByAdmin(adminB.getId) must beTrue
        // its identity is unlinked (a tombstone): it still counts as an account that signed in
        UserIdentityJdbc.findByUser(adminB.getId) must beEmpty
        status(call(userController(mail).reinvite(adminB.getId, contestId),
          FakeRequest(POST, s"/users/${adminB.getId}/invite").signedInAs(adminA,
            Some(contestId)).withCSRFToken)) === BAD_REQUEST
        mail.recipients === Seq(adminB.email)
        AccountTokenJdbc.findByUser(adminB.getId).filter(_.live) must beEmpty
      }
    }

    "mark an address only when a non-root admin sets it, and clear it once its owner proves it" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val root = verifiedRoot()
        val juror = account(Unique.email("juror"), Some(contestId), "jury", password = Some("pw"), verified = true)
        val other = account(Unique.email("other"), Some(contestId), "jury", password = Some("pw"), verified = true)
        val jurorNew = Unique.email("juror.new")
        val mail = new RecordingMail

        status(
          save(mail, root, None, form(other, Some(contestId), "jury", "email" -> Unique.email("other.new")): _*)) ===
          SEE_OTHER
        User.emailSetByAdmin(other.getId) must beFalse

        status(save(mail, admin, Some(contestId),
          form(juror, Some(contestId), "jury", "email" -> jurorNew,
            "sendInvitation" -> "true"): _*)) === SEE_OTHER
        User.emailSetByAdmin(juror.getId) must beTrue
        // the juror is the admin's alone: invited all the same; using the link proves the address
        mail.recipients.last === jurorNew
        implicit val mat: Materializer = app.materializer
        status(call(loginController(new RecordingMail).acceptInvitation(),
          FakeRequest(POST, "/invitation")
            .withFormUrlEncodedBody("token" -> mail.lastToken, "password" -> "new-pw", "repeat.password" -> "new-pw")
            .withCSRFToken)) === SEE_OTHER
        User.emailSetByAdmin(juror.getId) must beFalse
        reloaded(juror).emailVerified must beTrue
      }
    }
  }
}
