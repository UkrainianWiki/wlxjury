package controllers
package account.signin

import db.scalikejdbc.{ContestJuryJdbc, PasswordUse, PoolTxRunner, User, UserIdentityJdbc}
import modules.{BlockingExecutionContext, SignInExecutionContext}
import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.specs2.matcher.MatchResult
import play.api.mvc.{ControllerComponents, Result, Session}
import play.api.test.CSRFTokenHelper._
import play.api.test._
import play.api.{Application, Configuration}
import services.oauth.{ExternalProfile, OAuthProviders, OAuthSettings}
import testkit.{AccountTestSupport, PasswordSignIns, RecordingMail, ScopedAppDbSpec, TestData, TestPasswords, Unique}

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import scala.concurrent.Future

/** Signing in where passwords are switched off, for a contest or the installation ([[PasswordUse]]): the right password
  * is refused as a wrong one is, the sign-in page offers what is left, and the account chooser takes no password.
  * `/setup`, which needs a database without accounts, is `controllers.site.SetupSpec`'s; that the refused password
  * still waits for the hasher, [[PasswordHasherBusySpec]]'s.
  */
class PasswordSwitchSignInSpec extends ScopedAppDbSpec with AccountTestSupport {

  private implicit def materializer(implicit app: Application): Materializer = app.materializer

  private val Host = "jury.example.org"
  private val RightPassword = TestPasswords.Secret
  private val WrongPassword = "not-it"
  private val Refused = "Invalid user or password"
  private val OtherWays = "You can also sign in with one of the buttons above."

  private val bothProviders = new OAuthSettings(Configuration.from(Map(
    "oauth.google.clientId" -> "google-client",
    "oauth.google.clientSecret" -> "google-secret",
    "oauth.google.hosts" -> Seq(Host),
    "oauth.wikimedia.clients" -> Seq(Map("host" -> Host, "clientId" -> "wm-client", "clientSecret" -> "wm-secret")))))

  private def controller(passwords: PasswordUse = PasswordUse.On, offered: OAuthSettings = OAuthSettings.disabled)(
      implicit app: Application): LoginController =
    new LoginController(userService(new RecordingMail), app.injector.instanceOf[ControllerComponents],
      app.injector.instanceOf[SignInExecutionContext], oauthSettings = offered, passwords = passwords,
      tx = PoolTxRunner, hasher = PasswordSignIns.hasherFor(passwords))

  private def signIn(login: String, password: String, to: LoginController)(implicit app: Application): Future[Result] =
    call(to.auth(),
      FakeRequest(POST, "/auth").withHeaders(HOST -> Host)
        .withFormUrlEncodedBody("login" -> login, "password" -> password).withCSRFToken)

  private def signInPage(of: LoginController)(implicit app: Application): Document = {
    val result = call(of.login(), FakeRequest(GET, "/auth").withHeaders(HOST -> Host).withCSRFToken)
    status(result) === OK
    Jsoup.parse(contentAsString(result))
  }

  private def signedInAs(result: Future[Result]): Option[String] = session(result).get(Secured.AccountId)

  /** The page's whole text, without the CSRF token and the login as typed. */
  private def pageOf(result: Future[Result], login: String): String =
    contentAsString(result)
      .replaceAll("""(name="csrfToken" value=")[^"]*""", "$1")
      .replaceAll("""(data-csrf-token=")[^"]*""", "$1")
      .replace(login, "")

  /** The right password of `user` is refused by `to` exactly as a wrong one, and as an unknown login is. */
  private def refusedAsWrong(user: User, to: LoginController)(implicit app: Application): MatchResult[Any] = {
    val unknown = Unique.email("unknown")
    val right = signIn(user.email, RightPassword, to)
    val page = pageOf(right, user.email)
    (status(right) === BAD_REQUEST) and (signedInAs(right) must beNone) and (page must contain(Refused)) and
      (page === pageOf(signIn(user.email, WrongPassword, to), user.email)) and
      (page === pageOf(signIn(unknown, RightPassword, to), unknown))
  }

  private def contest(on: Boolean): Long = {
    val id = newContest().getId
    switch(id, on)
    id
  }

  private def switch(contestId: Long, on: Boolean): Unit = ContestJuryJdbc.setPasswordsOn(contestId, on): Unit

  private def juror(contestId: Long): User = account(Unique.email("juror"), Some(contestId), "jury", verified = true)

  "a password, its account's only contest switched off" should {

    "be refused as a wrong one, the page the same" in testDbApp { implicit app =>
      val user = juror(contest(on = false))
      refusedAsWrong(user, controller()) and refusedAsWrong(user, controller(offered = bothProviders))
    }

    "give the page a wrong one gave while the contest was on" in testDbApp { implicit app =>
      val id = contest(on = true)
      val user = juror(id)
      val before = pageOf(signIn(user.email, WrongPassword, controller()), user.email)
      switch(id, on = false)
      pageOf(signIn(user.email, RightPassword, controller()), user.email) === before
    }

    "sign in again once it is switched on" in testDbApp { implicit app =>
      val id = contest(on = false)
      val user = juror(id)
      signedInAs(signIn(user.email, RightPassword, controller())) must beNone
      switch(id, on = true)
      signedInAs(signIn(user.email, RightPassword, controller())) === Some(user.getId.toString)
    }

    "leave a legacy hash as it is, which signs in and is replaced once it is on" in testDbApp { implicit app =>
      val id = contest(on = false)
      val legacy =
        MessageDigest.getInstance("SHA-1").digest(RightPassword.getBytes(UTF_8)).map(b => f"${b & 0xff}%02x").mkString
      val user = TestData.createAccount(User("Legacy", Unique.email("legacy"), password = Some(legacy)))
      TestData.addMembership(user.getId, id, "jury")
      def stored = User.findById(user.getId).flatMap(_.password)

      refusedAsWrong(user, controller())
      stored === Some(legacy)

      switch(id, on = true)
      signedInAs(signIn(user.email, RightPassword, controller())) === Some(user.getId.toString)
      stored must not(beSome(legacy))
    }

    "not end a session made before" in testDbApp { implicit app =>
      val id = contest(on = true)
      val user = juror(id)
      val made = session(signIn(user.email, RightPassword, controller()))
      switch(id, on = false)
      val page = call(controller().signedInPage,
        FakeRequest(GET, "/auth/signed-in").withSession(made.data.toSeq: _*).withCSRFToken)
      status(page) === OK
    }
  }

  "a password" should {

    "sign in with one contest on and one off" in testDbApp { implicit app =>
      val user = juror(contest(on = false))
      TestData.addMembership(user.getId, contest(on = true), "jury")
      signedInAs(signIn(user.email, RightPassword, controller())) === Some(user.getId.toString)
    }

    "be refused for any account, root too, the installation switched off" in testDbApp { implicit app =>
      val root = account(Unique.email("root"), None, "jury", verified = true, root = true)
      val loner = TestData.createAccount(User("Loner", Unique.email("loner"), password = Some(hash(RightPassword))))
      val users = Seq(root, loner, juror(contest(on = true)))
      forall(users)(user => signedInAs(signIn(user.email, RightPassword, controller())) must beSome)
      forall(users) { user =>
        refusedAsWrong(user, controller(PasswordUse.Off, bothProviders)) and
          refusedAsWrong(user, controller(PasswordUse.Off))
      }
    }
  }

  "a refused sign-in" should {
    "name the other ways only where the host offers a provider" in testDbApp { implicit app =>
      val user = juror(contest(on = true))
      def hint(to: LoginController) =
        Jsoup.parse(contentAsString(signIn(user.email, WrongPassword, to))).select(".signin-password-link-hint").text
      (hint(controller(offered = bothProviders)) must endWith(OtherWays)) and
        (hint(controller()) must startWith("Forgot your password")) and
        (hint(controller()) must not(contain(OtherWays)))
    }

    "name no link for a new password, whoever asks, the installation switched off" in testDbApp { implicit app =>
      val user = juror(contest(on = true))
      def hint(login: String, to: LoginController) =
        Jsoup.parse(contentAsString(signIn(login, WrongPassword, to))).select(".signin-password-link-hint").text
      forall(Seq(user.email, Unique.email("unknown"))) { login =>
        (hint(login, controller(PasswordUse.Off, bothProviders)) === OtherWays) and
          (hint(login, controller(PasswordUse.Off)) === "")
      }
    }
  }

  "the sign-in page" should {

    def buttons(page: Document) = page.select("a#oauth-google, a#oauth-wikimedia").size
    def fields(page: Document) = page.select("input[name=login], input[name=password]").size
    val or = "or with your jury login"

    "have the form and the providers' buttons, the installation on" in testDbApp { implicit app =>
      val page = signInPage(controller(offered = bothProviders))
      (buttons(page) === 2) and (fields(page) === 2) and (page.text must contain(or))
    }

    "have only the buttons, the installation off" in testDbApp { implicit app =>
      val page = signInPage(controller(PasswordUse.Off, bothProviders))
      (buttons(page) === 2) and (fields(page) === 0) and (page.select("form[action=/auth]").size === 0) and
        (page.text must not(contain(or)))
    }

    "say that this address has no way to sign in, the installation off and no provider offered" in testDbApp {
      implicit app =>
        val page = signInPage(controller(PasswordUse.Off))
        (buttons(page) === 0) and (fields(page) === 0) and
          (page.text must contain("Passwords are switched off here, and this address offers no other way to sign in."))
    }
  }

  "the account chooser" should {

    /** The chooser's page, and a POST of `user`'s right password, in a choice of `user` alone. */
    def chosen(user: User, passwords: PasswordUse)(implicit app: Application): (Document, Future[Result], String) = {
      val chooser = new OAuthChooserController(app.injector.instanceOf[BlockingExecutionContext],
        app.injector.instanceOf[ControllerComponents], ThemeCookies.default, userService(new RecordingMail), passwords,
        PoolTxRunner, hasher = PasswordSignIns.hasherFor(passwords))
      val subject = s"wm${Unique.tag()}"
      val profile = ExternalProfile(OAuthProviders.Wikimedia, subject, username = user.wikiAccount)
      val (flow, keys) = OAuthChooserController.start(profile, Seq(user), None)
      val choice = Session(keys.toMap)
      val option = choice(OAuthChooserController.Options).split(":").head
      val page = call(chooser.page(flow),
        FakeRequest(GET, "/oauth/choose").withSession(choice.data.toSeq: _*).withCSRFToken)
      val document = Jsoup.parse(contentAsString(page))
      val posted = call(chooser.choose(),
        FakeRequest(POST, "/oauth/choose").withSession(choice.data.toSeq: _*)
          .withFormUrlEncodedBody("flow" -> flow, "option" -> option, "proof" -> "password", "password" -> RightPassword)
          .withCSRFToken)
      status(posted): Unit
      (document, posted, subject)
    }

    def listed(contestId: Long): User =
      account(Unique.email("listed"), Some(contestId), "jury", verified = true,
        wikiAccount = Some(Unique.wikiName("Listed")))

    "offer and take no password proof where the account may use none" in testDbApp { implicit app =>
      def refused(user: User, passwords: PasswordUse) = {
        val (page, posted, subject) = chosen(user, passwords)
        (page.select("input[name=password]").size === 0) and
          (page.select("input[name=proof][value=mail]").size === 1) and
          (flash(posted).get(OAuthController.FlashError) === Some("oauth.choose.proof.needed")) and
          (signedInAs(posted) must beNone) and (UserIdentityJdbc.find("wikimedia", subject) must beNone)
      }
      refused(listed(contest(on = false)), PasswordUse.On) and
        refused(listed(contest(on = true)), PasswordUse.Off)
    }

    "offer and take it where the account may" in testDbApp { implicit app =>
      val user = listed(contest(on = true))
      val (page, posted, subject) = chosen(user, PasswordUse.On)
      (page.select("input[name=password]").size === 1) and (signedInAs(posted) === Some(user.getId.toString)) and
        (UserIdentityJdbc.find("wikimedia", subject).map(_.userId) === Some(user.getId))
    }
  }
}
