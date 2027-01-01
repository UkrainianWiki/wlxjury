package controllers
package account.own

import db.scalikejdbc.StoredPassword
import db.scalikejdbc.{
  AccountTokenJdbc,
  ContestJuryJdbc,
  PasswordUse,
  PoolTxRunner,
  QuietSession,
  QuietTxRunner,
  User,
  UserIdentityJdbc
}
import modules.BlockingExecutionContext
import org.specs2.matcher.MatchResult
import play.api.Application
import play.api.mvc.{ControllerComponents, Result, Results, Session}
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc.DB
import services.PasswordHasher
import services.oauth.{ExternalProfile, OAuthProviders, OAuthSettings}
import testkit.Fixtures.verifiedRoot
import testkit.{PasswordSignIns, RecordingMail, ScopedAppDbSpec, TestData, Unique}

import scala.concurrent.Future

/** A new email address or password of one's own where the account has no password to use: a sign-in at a provider a
  * short time ago is the proof ([[ProviderProof]]), and "Confirm with ..." on the profile gives one. With a usable
  * password the current one is asked for, as before (OwnAccountSpec).
  */
class ProviderProofSpec extends ScopedAppDbSpec with OwnProfileRequests {

  private val NewPassword = "a-first-password"
  private val Needed = "Confirm that it is you first, with Google or Wikimedia."
  private val OwnOff = "Your account can't use a password: passwords are switched off for it."
  private val OthersSaved = "Your other changes were saved; the password was not set."
  private val EmailKept = "Your email address was not changed."
  private val Explain = "To change your email address or set a password, first confirm that it is you:"
  private val ExplainEmail = "To change your email address, first confirm that it is you:"
  private val LinkFirst =
    "Link a Google or Wikimedia account under “Linked accounts” first, then confirm that it is you."
  private val NonceSession = OAuthController.LinkNonceKey -> "profile-nonce"

  private def seconds: Long = SessionLifetime.nowSeconds()

  /** The user's session with a proof of `age` seconds, by default of its own version. */
  private def proven(user: User, age: Long = 0, version: Option[Int] = None): Session =
    signedInAs(user) + (ProviderProof.SessionKey -> s"${seconds - age}:${version.getOrElse(user.authVersion)}")

  private def endSessions(user: User): Unit = DB.localTx(implicit s => User.endSessionsIn(user.getId)): Unit

  private def proofOf(session: Session): Option[String] = session.get(ProviderProof.SessionKey)

  /** Refused on the form, where the current password's error is; nothing written or mailed. */
  private def refused(result: Future[Result], user: User, mail: RecordingMail, text: String): MatchResult[Any] = {
    val page = pageOf(result)
    val account = stored(user)
    (status(result) === BAD_REQUEST) and (page.select("form[action=/users/save]").text must contain(text)) and
      (account.password === user.password) and (account.email === user.email) and
      (account.fullname === user.fullname) and (account.authVersion === user.authVersion) and
      (AccountTokenJdbc.findByUser(user.getId) must beEmpty) and (mail.sent must beEmpty)
  }

  "a holder without a usable password, passwords allowed [J-42]" should {

    "set a first password with a fresh proof, which counts no more" in testDbApp { implicit app =>
      forall(Seq(juror(), retired(StoredPassword.RetiredLegacy))) { user =>
        val before = proven(user)
        val result = save(user, before, profiles(), "password" -> NewPassword)
        val session = after(result, before)
        val account = stored(user)

        (status(result) === SEE_OTHER) and (PasswordSignIns.login(user.email, NewPassword,
          PasswordUse.On) must beSome) and
          (account.authVersion === user.authVersion + 1) and (actsAs(session) === Some(user.getId)) and
          (ProviderProof.valid(session, account) must beFalse) and
          // a second one needs the password now, whatever the proof
          (status(save(account, session, profiles(), "password" -> "another-one")) === BAD_REQUEST)
      }
    }

    "ask for a new email address with one, the link mailed" in testDbApp { implicit app =>
      val user = juror()
      val mail = new RecordingMail
      val address = Unique.email("new")
      val result = save(user, proven(user), profiles(mail), "email" -> address)
      (status(result) === SEE_OTHER) and (mail.recipients === Seq(address)) and (stored(user).email === user.email)
    }

    "set a first password and ask for a new email address in one save, with one proof" in testDbApp { implicit app =>
      val user = juror()
      val mail = new RecordingMail
      val address = Unique.email("new")
      val result = save(user, proven(user), profiles(mail), "password" -> NewPassword, "email" -> address)
      (status(result) === SEE_OTHER) and (PasswordSignIns.login(user.email, NewPassword,
        PasswordUse.On) must beSome) and
        (mail.recipients === Seq(address)) and (stored(user).email === user.email) and
        (AccountTokenJdbc.findByUser(user.getId).filter(_.live).map(_.email) === Seq(address))
    }

    "be refused without one, with one too old, of an earlier version, of a later time or malformed" in testDbApp {
      implicit app =>
        val user = { val u = juror(); endSessions(u); stored(u) }
        def malformed(value: String) = signedInAs(user) + (ProviderProof.SessionKey -> value)
        val sessions = Seq(signedInAs(user), proven(user, age = ProviderProof.ValidSeconds + 5),
          proven(user, version = Some(user.authVersion - 1)), proven(user, age = -60),
          malformed(""), malformed(seconds.toString), malformed(s"$seconds:"), malformed(s"x:${user.authVersion}"))
        forall(sessions) { session =>
          val mail = new RecordingMail
          refused(save(user, session, profiles(mail), "fullname" -> "Renamed", "password" -> NewPassword), user, mail,
            Needed) and
            refused(save(user, session, profiles(mail), "fullname" -> "Renamed", "email" -> Unique.email("new")), user,
              mail, Needed)
        }
    }

    "keep the proof when a save is refused for another reason" in testDbApp { implicit app =>
      val user = juror()
      val session = proven(user)
      val result = save(user, session, profiles(), "email" -> "")
      (status(result) === BAD_REQUEST) and
        (status(save(user, after(result, session), profiles(), "password" -> NewPassword)) === SEE_OTHER)
    }

    "change the name without a proof" in testDbApp { implicit app =>
      val user = juror()
      (status(save(user, signedInAs(user), profiles(), "fullname" -> "Renamed")) === SEE_OTHER) and
        (stored(user).fullname === "Renamed")
    }

    "see the confirm buttons of the accounts linked, and the new password's field once confirmed" in testDbApp {
      implicit app =>
        val user = juror()
        link(user, OAuthProviders.Google): Unit
        val opened = open(user, signedInAs(user))
        val before = pageOf(opened)
        val nonce = after(opened, Session())(OAuthController.LinkNonceKey)
        val confirmed = pageOf(open(user, proven(user)))
        (before.select("#confirm-identity").text must contain(Explain)) and
          (before.select("#confirm-google").attr("href") === s"/oauth/google/confirm?n=$nonce") and
          (before.select("#confirm-google").text === "Confirm with Google") and
          (before.select("#confirm-wikimedia").size === 0) and
          (before.select("input[type=password]").size === 0) and
          (confirmed.select("#confirm-google").size === 0) and
          (confirmed.select("input[type=password]").size === 1) and
          (confirmed.select("input#password").size === 1)
    }

    "be told to link an account first where none is linked, instead of being asked to confirm" in testDbApp {
      implicit app =>
        val user = juror()
        val opened = pageOf(open(user, signedInAs(user)))
        val refusedPage = pageOf(save(user, signedInAs(user), profiles(), "password" -> NewPassword))
        (opened.select("#confirm-identity").text === LinkFirst) and
          (refusedPage.select("#confirm-identity").text must contain(LinkFirst)) and
          // nothing to link on a host that offers no provider
          (pageOf(open(user, signedInAs(user), OAuthSettings.disabled)).select("#confirm-identity").text === Needed)
    }

    "be told why they can't link one, where linking would be refused" in testDbApp { implicit app =>
      val c = contestWith(passwordsOn = false)
      val user = account(Unique.email("juror"), Some(c), "jury", Some(Secret))
      val shown = pageOf(open(user, signedInAs(user))).select("#confirm-identity").text
      (shown must contain("Your email isn't confirmed yet. Ask your contest admin to send you an invitation")) and
        (shown must not(contain(LinkFirst)))
    }

    "see no button on a host that offers no provider, and be refused there" in testDbApp { implicit app =>
      val user = juror()
      link(user, OAuthProviders.Google): Unit
      val page = pageOf(open(user, signedInAs(user), OAuthSettings.disabled))
      val mail = new RecordingMail
      (page.select("a[href*=/confirm]").size === 0) and
        refused(save(user, signedInAs(user), profiles(mail, OAuthSettings.disabled), "password" -> NewPassword), user,
          mail, Needed)
    }
  }

  "a holder whose passwords are switched off [J-42]" should {

    "ask for a new email address with a fresh proof, whatever password is stored" in testDbApp { implicit app =>
      forall(Seq(None, Some(Secret))) { password =>
        val user = juror(password, passwordsOn = false)
        val mail = new RecordingMail
        val address = Unique.email("new")
        (status(save(user, proven(user), profiles(mail), "email" -> address)) === SEE_OTHER) and
          (mail.recipients === Seq(address)) and (stored(user).password === user.password)
      }
    }

    "be refused it with the current password alone" in testDbApp { implicit app =>
      val user = juror(Some(Secret), passwordsOn = false)
      val mail = new RecordingMail
      refused(save(user, signedInAs(user), profiles(mail), "email" -> Unique.email("new"), "currentPassword" -> Secret),
        user, mail, Needed)
    }

    "be refused a new password, a proof or not, also beside a new email address" in testDbApp { implicit app =>
      val user = juror(Some(Secret), passwordsOn = false)
      val mail = new RecordingMail
      forall(Seq(proven(user), signedInAs(user))) { session =>
        refused(
          save(user, session, profiles(mail), "password" -> NewPassword, "currentPassword" -> Secret,
            "fullname" -> "Renamed"),
          user, mail, OwnOff) and
          refused(save(user, session, profiles(mail), "password" -> NewPassword, "email" -> Unique.email("new")), user,
            mail, OwnOff)
      }
    }

    "see no password field: the text and the confirm buttons" in testDbApp { implicit app =>
      val user = juror(Some(Secret), passwordsOn = false)
      Seq(OAuthProviders.Google, OAuthProviders.Wikimedia).foreach(link(user, _))
      val page = pageOf(open(user, signedInAs(user)))
      val confirmed = pageOf(open(user, proven(user)))
      (page.select("#confirm-identity").text must contain(OwnOff)) and
        (page.select("#confirm-explain").text === ExplainEmail) and
        (page.select("#confirm-google, #confirm-wikimedia").size === 2) and
        (page.select("input[type=password]").size === 0) and
        (confirmed.select("#confirm-identity").text must contain(OwnOff)) and
        (confirmed.select("input[type=password], #confirm-google, #confirm-wikimedia").size === 0)
    }
  }

  "a password switched off while its holder sets a new one" should {

    /** Switches the contest off once, just before the password's own transaction: after every check of the form. */
    final class SwitchedOffFirst(contestId: Long) extends PoolTxRunner {
      override val quiet: QuietTxRunner = new QuietTxRunner {
        override def localTx[A](f: QuietSession => A): A = {
          ContestJuryJdbc.setPasswordsOn(contestId, on = false): Unit
          PoolTxRunner.quiet.localTx(f)
        }
        override def autoCommit[A](f: QuietSession => A): A = PoolTxRunner.quiet.autoCommit(f)
      }
    }

    "leave it as it was, and say why; another change of the save stays, and is said" in testDbApp { implicit app =>
      forall(Seq(None, Some("Renamed"))) { name =>
        val c = contestWith(passwordsOn = true)
        val user = account(Unique.email("juror"), Some(c), "jury", Some(Secret), verified = true)
        val mail = new RecordingMail
        val changes = Seq("password" -> NewPassword, "currentPassword" -> Secret, "email" -> Unique.email("new")) ++
          name.map("fullname" -> _)
        val result = save(user, signedInAs(user), profiles(mail, tx = new SwitchedOffFirst(c)), changes: _*)
        val page = pageOf(result)
        val now = stored(user)
        (status(result) === BAD_REQUEST) and (page.select("#password_error").text === OwnOff) and
          (page.select("input[type=password]").size === 0) and
          (page.text.contains(OthersSaved) === name.nonEmpty) and (page.text.contains(EmailKept) === true) and
          (now.password === user.password) and (now.authVersion === user.authVersion) and
          (now.fullname === name.getOrElse(user.fullname)) and (now.email === user.email) and
          (mail.sent must beEmpty)
      }
    }
  }

  "a holder with a usable password [J-32]" should {
    "still need it, a fresh proof or not" in testDbApp { implicit app =>
      val user = juror(Some(Secret))
      val mail = new RecordingMail
      val page = pageOf(open(user, proven(user)))
      refused(save(user, proven(user), profiles(mail), "password" -> NewPassword), user, mail,
        "The current password is not correct.") and
        (page.select("input#currentPassword, input#password").size === 2) and
        (page.select("#confirm-identity").size === 0) and
        (status(save(user, signedInAs(user), profiles(), "password" -> NewPassword, "currentPassword" -> Secret)) ===
          SEE_OTHER)
    }
  }

  /** Leaves for `profile`'s provider to confirm, from the own profile. */
  private def leave(oauth: OAuthController, provider: String, session: Session,
      n: Option[String] =
        Some("profile-nonce"),
      site: Option[String] = None)(implicit app: Application): Future[Result] = {
    val request = get(s"/oauth/$provider/confirm", session = session + NonceSession)
    call(oauth.confirm(provider, n), site.fold(request)(s => request.withHeaders("Sec-Fetch-Site" -> s)))
  }

  private def comeBack(oauth: OAuthController, provider: String, session: Session)(implicit
      app: Application): Future[Result] =
    call(oauth.callback(provider), get(s"/oauth/$provider/callback?${good(session.data)}", session = session))

  /** Confirms as `profile` from `user`'s session; `meanwhile` changes the browser's session while at the provider. */
  private def confirmAs(profile: ExternalProfile, session: Session, meanwhile: Session => Session = identity)(implicit
      app: Application): Future[Result] = {
    val oauth = signingIn(profile)
    comeBack(oauth, profile.provider, meanwhile(sessionOf(leave(oauth, profile.provider, session))))
  }

  /** Back on a page with `error`, without a proof; the browser's account and the identities as they were. */
  private def notConfirmed(result: Future[Result], error: String, acts: Option[Long]): MatchResult[Any] = {
    val session = sessionOf(result)
    (status(result) === SEE_OTHER) and (flash(result).get(OAuthController.FlashError) === Some(error)) and
      (proofOf(session) must beNone) and (OAuthController.FlowKeys.flatMap(session.get) must beEmpty) and
      (actsAs(session) === acts)
  }

  "confirming from the profile [J-42]" should {

    "stamp the session with an identity of the account: no new session" in testDbApp { implicit app =>
      forall(Seq(OAuthProviders.Google, OAuthProviders.Wikimedia)) { provider =>
        val user = juror()
        val subject = link(user, provider)
        val before = signedInAs(user) + (SessionLifetime.IssuedAt -> (seconds - 5000).toString)

        val result = confirmAs(ExternalProfile(provider, subject), before)
        val session = sessionOf(result)

        (redirectLocation(result) === Some(routes.UserController.editUser(user.getId).url)) and
          (flash(result).get(OAuthController.FlashSuccess) === Some("profile.confirmed")) and
          (ProviderProof.valid(session, user) must beTrue) and
          (session.data - ProviderProof.SessionKey === (before + NonceSession).data) and
          (stored(user).authVersion === user.authVersion)
      }
    }

    "say so on the profile, naming only the email address where passwords are switched off" in testDbApp {
      implicit app =>
        def said(user: User) = {
          link(user, OAuthProviders.Google): Unit
          pageOf(call(profiles().editUser(user.getId),
            get(s"/users/${user.getId}", session = proven(user))
              .withFlash(OAuthController.FlashSuccess -> "profile.confirmed").withCSRFToken))
            .select("[role=status]").text
        }
        (said(juror()) === "Confirmed. You can change your email address or password for the next 10 minutes.") and
          (said(juror(passwordsOn = false)) === "Confirmed. You can change your email address for the next 10 minutes.")
    }

    "refuse another account's identity, an unknown one and one unlinked" in testDbApp { implicit app =>
      val user = juror()
      val other = juror()
      val others = link(other, OAuthProviders.Google)
      val unknown = s"unknown${Unique.tag()}"
      val unlinked = link(user, OAuthProviders.Google)
      UserIdentityJdbc.delete(user.getId, OAuthProviders.Google, unlinked) must beTrue
      forall(Seq(others, unknown, unlinked)) { subject =>
        // an email that is the account's own proves nothing either
        val result = confirmAs(googleProfile(subject, user.email), signedInAs(user))
        notConfirmed(result, "oauth.confirm.other", acts = Some(user.getId)) and
          (redirectLocation(result) === Some(routes.UserController.editUser(user.getId).url)) and
          (UserIdentityJdbc.findByUser(user.getId) must beEmpty) and
          (UserIdentityJdbc.find(OAuthProviders.Google, others).map(_.userId) === Some(other.getId))
      }
    }

    "not stamp a session that ended, or became another account's, while at the provider" in testDbApp { implicit app =>
      val user = juror()
      val subject = link(user, OAuthProviders.Google)
      val other = juror()
      val profile = ExternalProfile(OAuthProviders.Google, subject)

      val changed = confirmAs(profile, signedInAs(user), s => Session(s.data ++ signedInAs(other).data))
      val signedOut = confirmAs(profile, signedInAs(user), _ -- SessionLifetime.SignInKeys)
      val ended = confirmAs(profile, signedInAs(user), { s => endSessions(user); s })

      notConfirmed(changed, "oauth.failed", acts = Some(other.getId)) and
        notConfirmed(signedOut, "oauth.failed", acts = None) and notConfirmed(ended, "oauth.failed", acts = None)
    }

    "leave only from the own profile: its nonce, and not another site's request" in testDbApp { implicit app =>
      val user = juror()
      val oauth = signingIn(ExternalProfile(OAuthProviders.Google, "nobody"))
      def start(n: Option[String], site: Option[String]) = leave(oauth, "google", signedInAs(user), n, site)
      val profile = Some(routes.UserController.editUser(user.getId).url)
      forall(Seq(None -> None, Some("guessed") -> None, Some("profile-nonce") -> Some("cross-site"),
        Some("profile-nonce") -> Some("same-site"))) { case (n, site) =>
        val result = start(n, site)
        (redirectLocation(result) === profile) and (sessionOf(result).get(OAuthController.StateKey) must beNone)
      } and
        (redirectLocation(start(Some("profile-nonce"), Some("same-origin"))) must beSome(
          startWith("https://google.example/")))
    }

    "need a signed-in user" in testDbApp { implicit app =>
      val result = leave(signingIn(ExternalProfile(OAuthProviders.Google, "nobody")), "google", Session())
      redirectLocation(result) must beSome(startWith(routes.LoginController.login(None).url))
    }
  }

  "a proof [J-04]" should {

    "come with a Google or Wikimedia sign-in" in testDbApp { implicit app =>
      forall(Seq(OAuthProviders.Google, OAuthProviders.Wikimedia)) { provider =>
        val user = juror()
        val oauth = signingIn(ExternalProfile(provider, link(user, provider)))
        val left = sessionOf(call(oauth.login(provider), get(s"/oauth/$provider/login")))
        val session = sessionOf(comeBack(oauth, provider, left))
        (actsAs(session) === Some(user.getId)) and (ProviderProof.valid(session, user) must beTrue)
      }
    }

    "come with a link accepted with Google" in testDbApp { implicit app =>
      val user = juror()
      val (_, token) = TestData.createLink(user.getId, AccountTokenJdbc.PasswordReset, user.email,
        createdBy = Some(verifiedRoot().getId))
      val oauth = signingIn(ExternalProfile(OAuthProviders.Google, s"g${Unique.tag()}"))
      val page = Session(OAuthController.offer(token, "n1").toMap)
      val left = sessionOf(call(oauth.accept("google", Some("n1")), get("/oauth/google/accept", session = page)))
      val session = sessionOf(comeBack(oauth, "google", left))
      (actsAs(session) === Some(user.getId)) and (ProviderProof.valid(session, stored(user)) must beTrue)
    }

    "come with an account chosen after a Wikimedia sign-in" in testDbApp { implicit app =>
      val user = account(Unique.email("chosen"), Some(contestWith(passwordsOn = true)), "jury", Some(Secret),
        verified = true, wikiAccount = Some(Unique.wikiName("Chosen")))
      val chooser = new OAuthChooserController(app.injector.instanceOf[BlockingExecutionContext],
        app.injector.instanceOf[ControllerComponents], ThemeCookies.default, userService(new RecordingMail),
        PasswordUse.On, PoolTxRunner, hasher = PasswordHasher.default)
      val (flow, keys) = OAuthChooserController.start(
        ExternalProfile(OAuthProviders.Wikimedia, s"w${Unique.tag()}", username = user.wikiAccount), Seq(user), None)
      val choice = Session(keys.toMap)
      val option = choice(OAuthChooserController.Options).split(":").head
      val session = sessionOf(call(chooser.choose(),
        FakeRequest(POST, "/oauth/choose").withSession(choice.data.toSeq: _*).withFormUrlEncodedBody("flow" -> flow,
          "option" -> option, "proof" -> "password", "password" -> Secret).withCSRFToken))
      (actsAs(session) === Some(user.getId)) and (ProviderProof.valid(session, stored(user)) must beTrue)
    }

    "not come with a password's sign-in" in testDbApp { implicit app =>
      val user = juror(Some(Secret))
      val session = sessionOf(call(loginController(new RecordingMail).auth(),
        FakeRequest(POST, "/auth").withFormUrlEncodedBody("login" -> user.email, "password" -> Secret).withCSRFToken))
      (actsAs(session) === Some(user.getId)) and (proofOf(session) must beNone)
    }

    "not come with linking an account from the profile" in testDbApp { implicit app =>
      val user = juror()
      val subject = s"g${Unique.tag()}"
      val oauth = signingIn(ExternalProfile(OAuthProviders.Google, subject))
      val left = sessionOf(call(oauth.link("google", Some("profile-nonce")),
        get("/oauth/google/link", session = signedInAs(user) + NonceSession)))
      val result = comeBack(oauth, "google", left)
      (flash(result).get(OAuthController.FlashSuccess) === Some("oauth.linked")) and
        linked(OAuthProviders.Google, subject) and (proofOf(sessionOf(result)) must beNone)
    }

    "end with an unlinking, in the session that did it too" in oauthApp { implicit app => implicit oauth =>
      val user = juror()
      val subject = link(user, OAuthProviders.Google)
      link(user, OAuthProviders.Wikimedia): Unit
      val before = proven(user)
      val session = after(
        call(controller.unlink("google"),
          FakeRequest(POST, "/oauth/google/unlink").withHeaders(HOST -> Host).withSession(before.data.toSeq: _*)
            .withFormUrlEncodedBody("subject" -> subject)),
        before)
      (linked(OAuthProviders.Google, subject) must beFalse) and (actsAs(session) === Some(user.getId)) and
        (ProviderProof.valid(session, stored(user)) must beFalse)
    }

    "not be added to an answer that starts no session" in {
      val user = User("Ann", "ann@example.org", id = Some(1L), authVersion = 3)
      val started = ProviderProof.ofSignIn(Results.Redirect("/").withSession("a" -> "b"), user).newSession
      (ProviderProof.ofSignIn(Results.Redirect("/"), user).newSession must beNone) and
        (started.flatMap(_.get("a")) === Some("b")) and
        (started.exists(ProviderProof.valid(_, user)) must beTrue)
    }

    "end after its time, or with another version, and leave with the sign-in" in {
      val user = User("Ann", "ann@example.org", id = Some(1L), authVersion = 3)
      val session = Session(Map(ProviderProof.SessionKey -> "1000:3"))
      (ProviderProof.valid(session, user, now = 1000) must beTrue) and
        (ProviderProof.valid(session, user, now = 1600) must beTrue) and
        (ProviderProof.valid(session, user, now = 1601) must beFalse) and
        (ProviderProof.valid(session, user, now = 999) must beFalse) and
        (ProviderProof.valid(session, user.copy(authVersion = 4), now = 1000) must beFalse) and
        (SessionLifetime.SignInKeys must contain(ProviderProof.SessionKey))
    }
  }
}
