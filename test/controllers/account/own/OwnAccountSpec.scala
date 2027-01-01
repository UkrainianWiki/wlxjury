package controllers
package account.own

import db.scalikejdbc.{AccountTokenJdbc, PasswordUse, User}
import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import play.api.Application
import play.api.Configuration
import play.api.i18n.Messages
import play.api.mvc.RequestHeader
import play.api.mvc.{Flash, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc._
import services.AccountTokenService
import services.CommonsLinks
import testkit.Fixtures.{adminContest, verifiedRoot}
import testkit.TestData
import testkit.{AccountTestSupport, PasswordSignIns, RecordingMail, ScopedAppDbSpec, Unique}

import scala.concurrent.Future

/** Security batch S2: one's own password or email changes only with the current password (N2),
  * a new email only once a link mailed to it is followed, without telling whether another
  * account has it (N7); one's own wiki account is read-only (another account's password:
  * [[AdminSetPasswordSpec]]); admins and root change another's email directly, password or not
  * (the maintainer, 2026-11-12: [[AccountOverrideSpec]]); wiki
  * accounts are valid, normalised, unique on change, and encoded in links (N4); sessions of an
  * older auth version are refused; deleted accounts and ambiguous wiki names sign in no one
  * (P14, P18, N4).
  */
class OwnAccountSpec extends ScopedAppDbSpec with AccountTestSupport {

  private def save(mail: RecordingMail, as: User, contestId: Option[Long], fields: (String, String)*)(implicit
      app: Application
  ): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(mail).saveUser(),
      FakeRequest(POST, "/users/save")
        .withSession(Seq(Secured.UserName -> as.email) ++ contestId.map(Secured.CurrentContestId -> _.toString): _*)
        .withFormUrlEncodedBody(fields: _*).withCSRFToken)
  }

  /** The own profile's form of `user`, with `changes`. */
  private def own(user: User, changes: (String, String)*): Seq[(String, String)] =
    (Map("id" -> user.getId.toString, "fullname" -> user.fullname, "email" -> user.email,
      "wikiAccount" -> user.wikiAccount.getOrElse("")) ++ changes).toSeq

  /** Another member's form in the contest. */
  private def other(user: User, contestId: Long, role: String, changes: (String, String)*): Seq[(String, String)] =
    (Map("id" -> user.getId.toString, "fullname" -> user.fullname, "email" -> user.email,
      "wikiAccount" -> user.wikiAccount.getOrElse(""), "roles" -> role,
      "contest" -> contestId.toString) ++ changes).toSeq

  private def reloaded(user: User): User = User.findById(user.getId).get

  private def confirm(token: String)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(loginController(new RecordingMail).emailConfirm(),
      FakeRequest(POST, "/email/confirm").withFormUrlEncodedBody("token" -> token).withCSRFToken)
  }

  "one's own password [J-32]" should {
    "change only with the right current password (N2)" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val juror = account(Unique.email("juror"), contest.id, "jury", password = Some("old-password"), verified = true)
        val mail = new RecordingMail

        val missing = save(mail, juror, contest.id, own(juror, "password" -> "new-password"): _*)
        status(missing) === BAD_REQUEST
        contentAsString(missing) must contain("The current password is not correct.")
        status(
          save(mail, juror, contest.id, own(juror, "password" -> "new-password", "currentPassword" -> "wrong"): _*)) ===
          BAD_REQUEST
        PasswordSignIns.login(juror.email, "old-password", PasswordUse.On) must beSome

        status(save(mail, juror, contest.id,
          own(juror, "password" -> "new-password", "currentPassword" -> "old-password"): _*)) === SEE_OTHER
        PasswordSignIns.login(juror.email, "new-password", PasswordUse.On) must beSome
        PasswordSignIns.login(juror.email, "old-password", PasswordUse.On) must beNone
      }
    }

    "not be needed for a change of name only" in {
      testDbApp { implicit app =>
        val user = account(Unique.email("user"), None, "no", verified = true, root = true)
        status(save(new RecordingMail, user, None, own(user, "fullname" -> "Renamed"): _*)) === SEE_OTHER
        reloaded(user).fullname === "Renamed"
      }
    }
  }

  "one's own email [J-32]" should {
    "change only with the current password, and only once the link mailed to the new address is followed" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val contest = newContest()
        val juror = account(Unique.email("juror"), contest.id, "jury", password = Some("pw-juror"), verified = true)
        val mail = new RecordingMail
        val newEmail = Unique.email("new")

        status(save(mail, juror, contest.id, own(juror, "email" -> newEmail): _*)) === BAD_REQUEST
        status(save(mail, juror, contest.id, own(juror, "email" -> newEmail, "currentPassword" -> "x"): _*)) ===
          BAD_REQUEST
        mail.sent must beEmpty

        // in another case than stored: the address is kept in lower case
        val mixedCase = newEmail.capitalize.replace("@example.com", "@Example.com")
        val requested =
          save(mail, juror, contest.id, own(juror, "email" -> mixedCase, "currentPassword" -> "pw-juror"): _*)
        status(requested) === SEE_OTHER
        redirectLocation(requested) === Some(routes.UserController.editUser(juror.getId).url)
        flash(requested).get("account-notice") must beSome(contain("A confirmation link has been sent"))
        reloaded(juror).email === juror.email
        mail.recipients === Seq(newEmail)
        val token = mail.lastToken

        val page =
          call(loginController(mail).emailConfirmPage(token), FakeRequest(GET, s"/email/confirm/$token").withCSRFToken)
        status(page) === OK
        header("Referrer-Policy", page) === Some("no-referrer")
        reloaded(juror).email === juror.email // the page changes nothing

        val confirmed = confirm(token)
        status(confirmed) === OK
        contentAsString(confirmed) must contain(s"Your email address is now $newEmail.")
        val after = reloaded(juror)
        after.email === newEmail
        after.emailVerified must beTrue
        after.authVersion === 1
        Secured.sessionUser(newEmail, None, Some("0"), None) must beNone
        PasswordSignIns.login(newEmail, "pw-juror", PasswordUse.On) must beSome

        status(confirm(token)) === NOT_FOUND
      }
    }

    "answer the same whether another account has the new address, sending nothing then (N7)" in {
      testDbApp { implicit app =>
        val contest = newContest()
        // two accounts: one change a minute per account (L5)
        val juror = account(Unique.email("juror"), contest.id, "jury", password = Some("pw-juror"), verified = true)
        val other = account(Unique.email("other"), contest.id, "jury", password = Some("pw-other"), verified = true)
        val (takenEmail, freeEmail) = (Unique.email("taken"), Unique.email("free"))
        account(takenEmail, contest.id, "jury")
        val mail = new RecordingMail

        val taken =
          save(mail, juror, contest.id, own(juror, "email" -> takenEmail, "currentPassword" -> "pw-juror"): _*)
        val free =
          save(mail, other, contest.id, own(other, "email" -> freeEmail, "currentPassword" -> "pw-other"): _*)

        status(taken) === status(free)
        flash(taken) === flash(free)
        redirectLocation(taken).map(_.replaceAll("[0-9]+", "N")) === redirectLocation(free).map(
          _.replaceAll("[0-9]+", "N"))
        mail.recipients === Seq(freeEmail)
        reloaded(juror).email === juror.email
      }
    }

    "not be taken by a confirmation once another account has the address" in {
      testDbApp { implicit app =>
        val juror = account(Unique.email("juror"), None, "no", verified = true)
        val later = Unique.email("later")
        val (_, token) = TestData.createLink(juror.getId, AccountTokenJdbc.EmailChange, later)
        account(later, None, "no")

        status(confirm(token)) === NOT_FOUND
        reloaded(juror).email === juror.email
      }
    }
  }

  "one's own wiki account [J-32]" should {
    "be read-only until the Commons login verifies it" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val name = Unique.wikiName("Juror")
        val juror = account(Unique.email("juror"), contest.id, "jury", verified = true, wikiAccount = Some(name))
        val result = save(new RecordingMail, juror, contest.id, own(juror, "wikiAccount" -> "Someone else"): _*)
        status(result) === BAD_REQUEST
        reloaded(juror).wikiAccount === Some(name)
        status(save(new RecordingMail, juror, contest.id, own(juror, "fullname" -> "Renamed"): _*)) === SEE_OTHER
        reloaded(juror).wikiAccount === Some(name)
      }
    }
  }

  "another account [S-09]" should {
    // its password, set by an admin or root where a link to share would be allowed: AdminSetPasswordSpec

    "have its email changed by an admin directly, password or not; an invitee's new invitation only if asked for" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (contest, admin) = (ac.contest, ac.admin)
        val juror = account(Unique.email("juror"), contest.id, "jury", password = Some("pw-juror"))
        val mail = new RecordingMail
        val (fixed, tpyo, typo) = (Unique.email("fixed"), Unique.email("tpyo"), Unique.email("typo"))

        // the maintainer's decision of 2026-11-12: no longer "only by its owner"
        status(save(mail, admin, contest.id, other(juror, contest.getId, "jury", "email" -> fixed): _*)) === SEE_OTHER
        reloaded(juror).email === fixed
        reloaded(juror).emailVerified must beFalse
        PasswordSignIns.login(fixed, "pw-juror", PasswordUse.On) must beSome
        mail.sent must beEmpty // its former address was unverified: no notice

        // the add row with a typo; the invitation to it is replaced by one to the fixed address
        status(save(mail, admin, contest.id, "id" -> "0", "sendInvitation" -> "true", "fullname" -> "Typo",
          "email" -> tpyo, "roles" -> "jury", "contest" -> contest.getId.toString)) === SEE_OTHER
        val typoToken = mail.lastToken
        val invitee = User.findByEmail(tpyo).head
        val unticked = save(mail, admin, contest.id,
          other(invitee.copy(contestId = contest.id), contest.getId, "jury",
            "email" -> typo): _*)
        status(unticked) === SEE_OTHER
        flash(unticked).get("users-added") must beSome(contain("No invitation was emailed"))
        reloaded(invitee).email === typo
        reloaded(invitee).emailVerified must beFalse
        mail.recipients === Seq(tpyo)
        AccountTokenService.check(typoToken, AccountTokenJdbc.SetsPassword) must beLeft

        status(save(mail, admin, contest.id,
          other(reloaded(invitee).copy(contestId = contest.id), contest.getId, "jury",
            "sendInvitation" -> "true"): _*)) === SEE_OTHER
        mail.recipients.last === typo
        AccountTokenService.check(mail.lastToken, AccountTokenJdbc.SetsPassword) must beRight
      }
    }

    "have its email changed by root directly, keeping its password, with a notice to a verified former address" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val root = verifiedRoot()
        val juror = account(Unique.email("juror"), contest.id, "jury", password = Some("pw-juror"), verified = true)
        val mail = new RecordingMail
        val moved = Unique.email("moved")

        status(save(mail, root, None, other(juror, contest.getId, "jury", "email" -> moved): _*)) === SEE_OTHER
        reloaded(juror).email === moved
        PasswordSignIns.login(moved, "pw-juror", PasswordUse.On) must beSome
        mail.recipients === Seq(juror.email)
        mail.sent.last._4 must not(contain("http"))
      }
    }

    "have its wiki account set by an admin only valid, normalised, not another account's, and unverified (N4)" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (contest, admin) = (ac.contest, ac.admin)
        val juror = account(Unique.email("juror"), contest.id, "jury", verified = true)
        // wiki accounts are unique on change: names no other example has
        val wikiTag = Unique.tag()
        account(Unique.email("other"), contest.id, "jury", wikiAccount = Some(s"Taken name$wikiTag"))
        val mail = new RecordingMail

        Seq("Bad#name", "a[b]", "x|y", "Name/sub", "a@b", "a:b", "x" * 86).foreach { name =>
          status(save(mail, admin, contest.id,
            other(juror, contest.getId, "jury", "wikiAccount" -> name): _*)) === BAD_REQUEST
        }
        status(save(mail, admin, contest.id,
          other(juror, contest.getId, "jury", "wikiAccount" -> s"taken_name$wikiTag"): _*)) === BAD_REQUEST
        reloaded(juror).wikiAccount must beNone

        status(save(mail, admin, contest.id,
          other(juror, contest.getId, "jury", "wikiAccount" -> s"User:new_juror  name$wikiTag"): _*)) ===
          SEE_OTHER
        reloaded(juror).wikiAccount === Some(s"New juror name$wikiTag")
        reloaded(juror).wikiAccountVerified must beFalse
        User.normalizeWikiAccount("ärger & co?") === Right(Some("Ärger & co?"))
        User.normalizeWikiAccount("  ") === Right(None)
      }
    }
  }

  "the users page" should {
    "URL-encode a wiki account in its Commons links, and show unverified emails" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (contest, admin) = (ac.contest, ac.admin)
        // stored before names were validated
        val name = Unique.wikiName("A&preload=x?y#z")
        val n = name.split(' ').last
        val juror = account(Unique.email("juror"), contest.id, "jury", wikiAccount = Some(name))
        implicit val request: RequestHeader = FakeRequest(GET, "/admin/users").withCSRFToken
        implicit val flash: Flash = Flash()
        implicit val messages: Messages = messagesOf
        val html = views.html.users(admin, Seq(juror.copy(hasWikiEmail = true)),
          userController(new RecordingMail).editUserForm, Some(contest), mailOn = true).body

        html must contain(s"User:A%26preload%3Dx%3Fy%23z_$n")
        html must contain(s"Special:EmailUser/A%26preload%3Dx%3Fy%23z_$n?")
        html must not(contain("User_talk:A&preload"))
        html must contain("email-unverified")
        html must contain(routes.UserController.reinvite(juror.getId, contest.getId).url)
      }
    }

    "ask a juror without wiki email to enable it, with the configured preload page" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (contest, admin) = (ac.contest, ac.admin)
        val name = Unique.wikiName("Juror A")
        val link = name.replace(' ', '_')
        val juror = account(Unique.email("juror"), contest.id, "jury", wikiAccount = Some(name))
        implicit val request: RequestHeader = FakeRequest(GET, "/admin/users").withCSRFToken
        implicit val flash: Flash = Flash()
        implicit val messages: Messages = messagesOf
        val links = new CommonsLinks(
          Configuration("wlxjury.commons.enableEmailPreload" -> "Commons:Other page/Text"))
        val html = views.html.users(admin, Seq(juror.copy(hasWikiEmail = false, accountValid = true)),
          userController(new RecordingMail).editUserForm, Some(contest), mailOn = true, commonsLinks = links).body

        html must contain(
          s"User_talk:$link&amp;action=edit&amp;section=new&amp;preload=Commons%3AOther_page%2FText&amp;")
        html must not(contain(s"Special:EmailUser/$link"))
      }
    }
  }

  "an unverified email's hint" should {
    "tell the owner whom to ask, and an admin what an invitation does" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (contest, admin) = (ac.contest, ac.admin)
        val juror = account(Unique.email("juror"), contest.id, "jury", password = Some("pw-juror"))
        def hint(as: User) = {
          val result = route(app,
            FakeRequest(GET, s"/users/edit/${juror.getId}?contestId=${contest.getId}")
              .withSession(Secured.UserName -> as.email,
                Secured.CurrentContestId -> contest.getId.toString).withCSRFToken)
            .get
          (status(result) === OK, Jsoup.parse(contentAsString(result)).select("p.email-unverified").text)
        }
        val (ownStatus, own) = hint(juror)
        val (otherStatus, others) = hint(admin)
        ownStatus and otherStatus and
          (own must contain("ask your contest admin")) and (own must not(
            contain("Accepting an invitation sent by email proves it"))) and
          (others must contain("Accepting an invitation sent by email proves it")) and (others must not(
            contain("ask your contest admin")))
      }
    }
  }

  "sessions and sign-in" should {
    "refuse a session of another auth version" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val juror = account(Unique.email("juror"), contest.id, "jury", verified = true)
        Secured.sessionUser(juror.email, None, None, None) must beSome
        sql"UPDATE users SET auth_version = 2 WHERE id = ${juror.getId}".update.apply()
        Secured.sessionUser(juror.email, None, None, None) must beNone
        Secured.sessionUser(juror.email, None, Some("1"), None) must beNone
        Secured.sessionUser(juror.email, None, Some("garbage"), None) must beNone
        Secured.sessionUser(juror.email, None, Some("2"), None) must beSome
        status(route(app, FakeRequest(GET, "/").withSession(Secured.UserName -> juror.email)).get) === SEE_OTHER
      }
    }
  }
}
