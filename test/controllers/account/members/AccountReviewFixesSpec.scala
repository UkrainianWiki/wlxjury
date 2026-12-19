package controllers
package account.members

import db.scalikejdbc.SharedTestDb
import db.scalikejdbc.{AccountTokenJdbc, ContestJuryJdbc, User, UserContest, UserContestJdbc}
import org.apache.pekko.stream.Materializer
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test._
import play.api.{Application, Configuration}
import scalikejdbc._
import services.{AccountTokenService, LinkHost, UserService}
import testkit.CsrfTestApp.{token => csrfToken, withCsrfApp}
import testkit.Fixtures.{adminContest, verifiedRoot}
import testkit.SignIn._
import testkit.TestData
import testkit.{AccountTestSupport, AppDbSpec, RecordingMail}

import java.util.regex.Pattern
import scala.concurrent.Future

/** The fixes of S2's independent review (H1, H2, M1, M2, L1-L5, nits) and the user's later
  * decisions (old address notified; links on the request's host when it is a configured one).
  */
class AccountReviewFixesSpec extends AppDbSpec with AccountTestSupport {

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

  private def importUsers(mail: RecordingMail, admin: User, contestId: Long, lines: String, role: String = "jury")(
      implicit app: Application
  ): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(mail).importUsers(Some(contestId)),
      FakeRequest(POST, s"/admin/importusers?contestId=$contestId").signedInAs(admin, Some(contestId))
        .withFormUrlEncodedBody("sendInvitation" -> "true", "userstoimport" -> lines, "role" -> role).withCSRFToken)
  }

  private def accept(token: String, password: String)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(loginController(new RecordingMail).acceptInvitation(),
      FakeRequest(POST, "/invitation")
        .withFormUrlEncodedBody("token" -> token, "password" -> password, "repeat.password" -> password).withCSRFToken)
  }

  private def roles(userId: Long): Seq[UserContest] = UserContestJdbc.findByUser(userId)

  "H1: an add by wiki account only" should {
    "not join a verified-email account, nor a passwordless one, with an access role" in {
      testDbApp { implicit app =>
        val admin = adminContest().admin
        val verified = account("verified@example.com", None, "no", verified = true, wikiAccount = Some("Wiki one"))
        val passwordless = account("placeholder@example.com", None, "no", password = None, wikiAccount = Some("Wiki two"))
        val mail = new RecordingMail

        val result = importUsers(mail, admin, 10, "User:Wiki one\nUser:Wiki_two")
        status(result) === SEE_OTHER
        // by an import: not added, to be confirmed in the add row one by one (A-3)
        flash(result).get("users-added") must beSome(
          contain("Not added yet, as the wiki account is on an account that has not verified it: 2."))
        roles(verified.getId) must beEmpty
        roles(passwordless.getId) must beEmpty
        mail.sent must beEmpty
      }
    }
  }

  "H2: a session" should {
    "from before S2 not resolve to an account created later for the same address" in {
      testDbApp { implicit app =>
        val admin = adminContest().admin
        val old = account("victim@example.com", None, "no", password = Some("claimer"))
        DB.autoCommit(implicit s => sql"DELETE FROM users WHERE id = ${old.getId}".update.apply())

        status(add(new RecordingMail, admin, 10, "victim@example.com")) === SEE_OTHER
        val created = User.findByEmail("victim@example.com").head
        created.authVersion !== 0
        // the claimer's cookie: a name only, no version, no account id
        Secured.sessionUser("victim@example.com", None, None, None) must beNone
        status(
          route(app, FakeRequest(GET, "/").withSession(Secured.UserName -> "victim@example.com")).get) === SEE_OTHER
      }
    }

    "signed in to one account not act as another that later has its address" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val a = account("a@example.com", None, "no", password = Some("pw-a"), verified = true, root = true)
        val signedIn = call(loginController(new RecordingMail).auth(),
          FakeRequest(POST, "/auth").withFormUrlEncodedBody("login" -> "a@example.com",
            "password" -> "pw-a").withCSRFToken)
        val cookie = session(signedIn)
        cookie.get(Secured.AccountId) === a.id.map(_.toString)
        DB.autoCommit(implicit s => User.setEmail(a.getId, "a2@example.com", verified = true))
        val b = account("a@example.com", None, "no", root = true)
        DB.autoCommit(implicit s =>
          sql"UPDATE users SET auth_version = ${cookie.get(Secured.AuthVersion).get.toInt} WHERE id = ${b.getId}".update.apply())
        Secured.sessionUser("a@example.com", None, cookie.get(Secured.AuthVersion),
          cookie.get(Secured.AccountId)) must beNone
        Secured.sessionUser("a@example.com", None, cookie.get(Secured.AuthVersion), None) must beSome // the id makes the difference
      }
    }
  }

  "M1: accepting an invitation" should {
    "kill a pending email-change link the former password holder asked for" in {
      testDbApp { implicit app =>
        val admin = adminContest().admin
        val claimed = account("victim@example.com", None, "no", password = Some("claimer"))
        val (_, emailLink) =
          TestData.createLink(claimed.getId, AccountTokenJdbc.EmailChange, "claimer@example.com")
        val mail = new RecordingMail

        status(add(mail, admin, 10, "victim@example.com")) === SEE_OTHER
        status(accept(mail.lastToken, "owner-password")) === SEE_OTHER
        AccountTokenService.check(emailLink, Seq(AccountTokenJdbc.EmailChange)) must beLeft
        AccountTokenService.confirmEmailChange(emailLink) must beLeft
        User.findById(claimed.getId).map(_.email) === Some("victim@example.com")
      }
    }
  }

  "M2: an invitation in the contest's greeting" should {
    "keep the link out of the admin's text, in the app's own paragraph after it" in {
      testDbApp { implicit app =>
        val Seq(contest) = createContests(10)
        TestData.setGreeting(10,
          Greeting(Some("Hi {{RecipientName}}! Password: {{Password}} <a href=\"{{Password}}\">x</a>"), use = true))
        val admin = account("admin@example.com", Some(10), "admin", verified = true)
        val mail = new RecordingMail

        status(add(mail, admin, 10, "new@example.com")) === SEE_OTHER
        val body = mail.sent.last._4
        val token = mail.lastToken
        body.split(Pattern.quote(token), -1).length === 2 // once
        val adminText = body.substring(0, body.indexOf("\n\n"))
        adminText must not(contain(token))
        adminText must not(contain("http"))
        adminText must contain("the one you choose with the link below")
      }
    }
  }

  "L2: root's form" should {
    "not make root an account whose holder has not proven its email" in {
      testDbApp { implicit app =>
        createContests(10)
        val root = verifiedRoot()
        val unverified = account("member@example.com", Some(10), "jury")
        val fields = Seq("id" -> unverified.getId.toString, "fullname" -> unverified.fullname,
          "email" -> unverified.email, "roles" -> "jury", "root" -> "true", "root" -> "false")
        val result = save(new RecordingMail, root, 10, fields: _*)
        status(result) === BAD_REQUEST
        contentAsString(result) must contain("Root only for an account whose owner has verified its email")
        User.findById(unverified.getId).map(_.isRoot) === Some(false)
      }
    }

    "refuse an empty email for an account with a password, sending nothing" in {
      testDbApp { implicit app =>
        createContests(10)
        val root = verifiedRoot()
        val member = account("member@example.com", Some(10), "jury", verified = true)
        val mail = new RecordingMail
        status(save(mail, root, 10, "id" -> member.getId.toString, "fullname" -> member.fullname, "email" -> "",
          "wikiAccount" -> "Member", "roles" -> "jury")) === BAD_REQUEST
        mail.sent must beEmpty
        AccountTokenJdbc.findByUser(member.getId) must beEmpty
      }
    }
  }

  "L3: log lines" should {
    "mask the token of a link in a path" in {
      Secured.logPath("/invitation/abcDEF_123-xyz") === "\"/invitation/***\""
      Secured.logPath("/email/confirm/abc") === "\"/email/confirm/***\""
      Secured.logPath("/users/save") === "\"/users/save\""
    }
  }

  "L4: a pending invitation" should {
    "be cancelled by an admin of its contest only (CSRF, through the router), and give no role once cancelled" in {
      withCsrfApp { app =>
        implicit val a: Application = app
        val admin10 = adminContest(contests = Seq(10, 20), adminEmail = "admin10@example.com").admin
        val admin20 = account("admin20@example.com", Some(20), "admin", verified = true)
        val invitee = account("invitee@example.com", None, "no", password = Some("pw"))
        val (_, token) = TestData.createLink(invitee.getId, AccountTokenJdbc.Invitation, invitee.email,
          Some(10L), Some("jury"), admin10.id)
        val sessionToken = csrfToken(app)
        def cancel(as: User, contestId: Long, withToken: Boolean) =
          route(app,
            FakeRequest(POST, s"/users/${invitee.getId}/invitation/cancel?contestId=10")
              .withHeaders(COOKIE -> "PLAY_SESSION=x", ACCEPT -> "text/html")
              .withSession(Secured.UserName -> as.email, Secured.CurrentContestId -> contestId.toString,
                "csrfToken" -> sessionToken)
              .withFormUrlEncodedBody((if (withToken) Seq("csrfToken" -> sessionToken) else Nil): _*))
            .get

        status(cancel(admin10, 10, withToken = false)) === FORBIDDEN
        status(cancel(admin20, 20, withToken = true)) === FORBIDDEN
        AccountTokenService.check(token, AccountTokenJdbc.SetsPassword) must beRight
        status(cancel(admin10, 10, withToken = true)) === SEE_OTHER
        AccountTokenService.check(token, AccountTokenJdbc.SetsPassword) must beLeft
      }
    }

    "give no role if whoever sent it is no longer an admin of the contest" in {
      testDbApp { implicit app =>
        val admin = adminContest().admin
        val invitee = account("invitee@example.com", None, "no", password = Some("pw"))
        val mail = new RecordingMail
        status(add(mail, admin, 10, "invitee@example.com", "organizer")) === SEE_OTHER
        TestData.setRole(admin.getId, 10, "jury")

        status(accept(mail.lastToken, "new-password")) === SEE_OTHER
        roles(invitee.getId) must beEmpty
        User.login("invitee@example.com", "new-password") must beSome
      }
    }
  }

  "L5: email-change requests" should {
    "send at most one link a minute per account" in {
      testDbApp { implicit app =>
        val user = account("user@example.com", None, "no", verified = true)
        val mail = new RecordingMail
        val service = userService(mail)
        val messages = messagesOf
        service.requestEmailChange(user, user, "one@example.com")(messages)
        service.requestEmailChange(user, user, "two@example.com")(messages)
        mail.recipients === Seq("one@example.com")
        AccountTokenJdbc.findByUser(user.getId).count(_.live) === 1
      }
    }
  }

  "an email change" should {
    "be told to the former address, without a link or the full new address" in {
      testDbApp { implicit app =>
        val user = account("user@example.com", None, "no", verified = true)
        val (_, token) = TestData.createLink(user.getId, AccountTokenJdbc.EmailChange, "newaddress@example.org")
        val mail = new RecordingMail
        implicit val mat: Materializer = app.materializer
        status(call(loginController(mail).emailConfirm(),
          FakeRequest(POST, "/email/confirm").withFormUrlEncodedBody("token" -> token).withCSRFToken)) === OK

        mail.recipients === Seq("user@example.com")
        // from the tool's sender, never the account (whose From would be the new address)
        mail.sent.last._1.email === "no-reply@jury.wle.org.ua"
        mail.sent.last._1.email must not(contain("newaddress"))
        val body = mail.sent.last._4
        body must contain("n***@example.org")
        body must not(contain("newaddress"))
        body must not(contain("http"))
      }
    }
  }

  "mailed links" should {
    "point at the request's host only if it is a configured one, else at wlxjury.host" in {
      testDbApp { implicit app =>
        val user = TestData.createAccount(User("Invitee", "invitee@example.com"))
        val mail = new RecordingMail
        val config = Configuration("wlxjury.allowedHosts" -> "jury.wlm.org.ua, jury.wle.org.ua, .example.org")
          .withFallback(app.configuration)
        val service = userServiceWith(mail, config)
        val messages = messagesOf
        def link(host: LinkHost) = {
          service.sendPasswordLink(user, user)(messages, host)
          RecordingMail.Link.findFirstMatchIn(mail.sent.last._4).get.matched
        }
        link(LinkHost(Some("jury.wlm.org.ua"))) must startWith("https://jury.wlm.org.ua/invitation/")
        link(LinkHost(Some("JURY.WLM.ORG.UA"))) must startWith("https://jury.wlm.org.ua/invitation/")
        link(LinkHost(Some("evil.example"))) must startWith("https://jury.wle.org.ua/invitation/")
        link(LinkHost(Some("x.example.org"))) must startWith("https://jury.wle.org.ua/invitation/") // a suffix pattern
        link(LinkHost(Some("jury.wlm.org.ua:8443"))) must startWith("https://jury.wle.org.ua/invitation/")
        // without a request (a background job): the configured host
        service.sendPasswordLink(user, user)(messages)
        RecordingMail.Link.findFirstMatchIn(mail.sent.last._4).get.matched must startWith("https://jury.wle.org.ua/")
      }
    }

    "use the request's Host through the controller, and refuse a forged one" in {
      implicit val config: Map[String, String] = Map("wlxjury.allowedHosts" -> "jury.wlm.org.ua")
      testDbApp { implicit app =>
        SharedTestDbAccess.truncate()
        val admin = adminContest().admin
        val mail = new RecordingMail
        implicit val mat: Materializer = app.materializer
        def addVia(host: String, email: String) =
          status(call(userController(mail).saveUser(),
            FakeRequest(POST, "/users/save").withHeaders(HOST -> host).signedInAs(admin, Some(10))
              .withFormUrlEncodedBody("contest" -> "10", "id" -> "0", "sendInvitation" -> "true", "fullname" -> "P",
                "email" -> email, "roles" -> "jury")
              .withCSRFToken))
        addVia("jury.wlm.org.ua", "wlm@example.com") === SEE_OTHER
        RecordingMail.Link.findFirstMatchIn(mail.sent.last._4).get.matched must startWith("https://jury.wlm.org.ua/")
        addVia("attacker.example", "forged@example.com") === SEE_OTHER
        RecordingMail.Link.findFirstMatchIn(mail.sent.last._4).get.matched must startWith("https://jury.wle.org.ua/")
      }
    }
  }

  "the follow-up review" should {
    "let an admin send the invitation again to a verified member without a password" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val admin = adminContest().admin
        val member = account("member@example.com", Some(10), "jury", password = None, verified = true)
        val mail = new RecordingMail
        status(call(userController(mail).reinvite(member.getId, 10),
          FakeRequest(POST, s"/users/${member.getId}/invite?contestId=10").signedInAs(admin,
            Some(10)).withCSRFToken)) === SEE_OTHER
        mail.recipients === Seq("member@example.com")
      }
    }
  }

  "nits" should {
    "invite a passwordless account joined by email instead of greeting it with its existing password" in {
      testDbApp { implicit app =>
        val admin = adminContest().admin
        val placeholder = account("placeholder@example.com", None, "no", password = None)
        val mail = new RecordingMail
        status(add(mail, admin, 10, "placeholder@example.com")) === SEE_OTHER
        roles(placeholder.getId) === Seq(UserContest(placeholder.getId, 10, "jury"))
        mail.recipients === Seq("placeholder@example.com")
        mail.sent.last._4 must contain("/invitation/")
      }
    }
  }
}

/** The shared test database, truncated: a per-test app's (custom config) is not. */
object SharedTestDbAccess {
  def truncate(): Unit = SharedTestDb.truncateAll()
}
