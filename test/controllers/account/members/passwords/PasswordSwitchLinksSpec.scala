package controllers
package account.members.passwords

import controllers.account.signin.FakeOAuth
import db.scalikejdbc.StoredPassword
import db.scalikejdbc.{
  AccountToken,
  AccountTokenJdbc,
  ContestJuryJdbc,
  PasswordUse,
  PoolTxRunner,
  User,
  UserContestJdbc,
  UserIdentity,
  UserIdentityJdbc
}
import modules.{BlockingExecutionContext, SignInExecutionContext}
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.specs2.matcher.MatchResult
import play.api.i18n.{Lang, Messages, MessagesApi}
import play.api.mvc.{ControllerComponents, EssentialAction, Result, Session}
import play.api.test.CSRFTokenHelper._
import play.api.test._
import play.api.{Application, Configuration}
import scalikejdbc._
import services.UserService.{JoinedContest, Mail}
import services.oauth.{OAuthProviders, OAuthSettings}
import services.{AccountTokenService, LinkHost, ShareLinkService, UserService}
import testkit.Fixtures.verifiedRoot
import testkit.SignIn._
import testkit.{LogCapture, OfflineWikiAccounts, PasswordSignIns, RecordingMail, ScopedAppDbSpec, TestData, Unique}
import ua.org.wikimedia.wlx.jury.ContestJury

import java.time.ZonedDateTime
import scala.concurrent.Future

/** Links, resets, "Set password" and invitations where passwords are switched off for an account, by its contests or the
  * installation ([[PasswordUse]]): no password is set or offered, an invitation is, and Google or Wikimedia accepts it.
  * "Off" is an account whose only contest is off, its email verified, with a password. The switch going off while a
  * password is being set is [[PasswordSwitchLinkLockSpec]]'s.
  */
class PasswordSwitchLinksSpec extends ScopedAppDbSpec with FakeOAuth {

  private val SwitchedOff =
    "This account can't use a password: passwords are switched off for it. Send an invitation " +
      "from a contest's users page instead: it is accepted with Google or Wikimedia."
  private val RootSwitchedOff = "This root account can't use a password: passwords are switched off. It signs in " +
    "with a linked Google or Wikimedia account."
  private val PageOff = "Passwords are switched off here. Sign in with one of the buttons."
  private val PageNoProvider =
    "Passwords are switched off here, and this address offers no other way to sign in. Ask your contest admin."

  /** The app's configuration, its links on [[Host]], which offers both providers. */
  private def offering(implicit app: Application): Configuration =
    Configuration.from(Map(
      "wlxjury.host" -> s"https://$Host/",
      "oauth.google.clientId" -> "google-client",
      "oauth.google.clientSecret" -> "google-secret",
      "oauth.google.hosts" -> Seq(Host),
      "oauth.wikimedia.clients" -> Seq(Map("host" -> Host, "clientId" -> "wm-client", "clientSecret" -> "wm-secret"))))
      .withFallback(app.configuration)

  private def users(mail: RecordingMail = new RecordingMail, passwords: PasswordUse = PasswordUse.On)(implicit
      app: Application): UserController =
    new UserController(app.injector.instanceOf[ControllerComponents], userServiceWith(mail, offering, passwords),
      app.injector.instanceOf[BlockingExecutionContext], oauthSettings = settings, passwords = passwords,
      tx = PoolTxRunner, hasher = PasswordSignIns.hasherFor(passwords)) with OfflineWikiAccounts

  private def login(offered: OAuthSettings = settings, passwords: PasswordUse = PasswordUse.On)(implicit
      app: Application): LoginController =
    new LoginController(userService(new RecordingMail), app.injector.instanceOf[ControllerComponents],
      app.injector.instanceOf[SignInExecutionContext], oauthSettings = offered, passwords = passwords,
      tx = PoolTxRunner, hasher = PasswordSignIns.hasherFor(passwords))

  private def switch(contestId: Long, on: Boolean): Unit = ContestJuryJdbc.setPasswordsOn(contestId, on): Unit

  private def contest(on: Boolean): ContestJury = {
    val created = newContest()
    switch(created.getId, on)
    created
  }

  private def juror(contestId: Long, verified: Boolean = true): User =
    account(Unique.email("juror"), Some(contestId), "jury", verified = verified)

  private def adminOf(contestId: Long): User = account(Unique.email("admin"), Some(contestId), "admin", verified = true)

  private def stored(user: User): User = User.findById(user.getId).get

  private def hashOf(user: User): Option[String] = stored(user).password

  private def linksOf(user: User): Seq[AccountToken] = AccountTokenJdbc.findByUser(user.getId)

  private def live(token: String): Boolean =
    AccountTokenJdbc.findByHash(AccountTokenService.hash(token)).exists(_.live)

  private def post(action: EssentialAction, by: User, contestId: Option[Long], fields: (String, String)*)(implicit
      app: Application): Future[Result] =
    call(action,
      FakeRequest(POST, "/users").withHeaders(HOST -> Host).signedInAs(by, contestId)
        .withFormUrlEncodedBody(fields: _*).withCSRFToken)

  private def page(action: EssentialAction, by: User, contestId: Option[Long])(implicit app: Application): Document = {
    val result =
      call(action, FakeRequest(GET, "/users").withHeaders(HOST -> Host).signedInAs(by, contestId).withCSRFToken)
    status(result) === OK
    parsed(result)
  }

  private def parsed(result: Future[Result]): Document = Jsoup.parse(contentAsString(result))

  /** The edit form of `user`, a juror of the contest, as its page fills it, with `changes`. */
  private def form(user: User, contestId: Long, changes: (String, String)*): Seq[(String, String)] =
    (Map("id" -> user.getId.toString, "fullname" -> user.fullname, "email" -> user.email,
      "wikiAccount" -> user.wikiAccount.getOrElse(""), "roles" -> "jury", "contest" -> contestId.toString) ++
      changes).toSeq

  /** An invitation of `user` into the contest, `role` waiting for it, mailed by an admin of it. */
  private def invitation(user: User, into: ContestJury, role: Option[String] = None): String =
    TestData.createLink(user.getId, AccountTokenJdbc.Invitation, user.email, into.id, role,
      Some(adminOf(into.getId).getId))._2

  private def open(token: String, in: LoginController)(implicit app: Application): Future[Result] =
    call(in.invitation(token), get(s"/invitation/$token").withCSRFToken)

  private def setPassword(token: String, password: String, in: LoginController, repeat: Option[String] = None)(implicit
      app: Application): Future[Result] =
    call(in.acceptInvitation(),
      FakeRequest(POST, "/invitation").withHeaders(HOST -> Host).withFormUrlEncodedBody("token" -> token,
        "password" -> password, "repeat.password" -> repeat.getOrElse(password)).withCSRFToken)

  private def buttons(page: Document): Int = page.select("a#oauth-google, a#oauth-wikimedia").size
  private def fields(page: Document): Int = page.select("input[type=password]").size

  /** The link's page again, 409: the reason and the buttons, no form; the link is as it was. */
  private def refusedHere(result: Future[Result], token: String): MatchResult[Any] = {
    val page = parsed(result)
    (status(result) === CONFLICT) and (page.select("[role=alert]").text === PageOff) and (buttons(page) === 2) and
      (fields(page) === 0) and (session(result).get(Secured.AccountId) must beNone) and
      (header(CACHE_CONTROL, result) === Some("no-store")) and (live(token) must beTrue)
  }

  /** Accepts the link with a Google account of another address: signed in as `user`, the account linked to them, the
    * link used.
    */
  private def acceptedWithGoogle(token: String, user: User)(implicit app: Application, oauth: ExampleOAuth)
      : MatchResult[Any] = {
    val subject = subj("g")
    google.profile = googleProfile(subject, Unique.email("personal", "gmail.com"))

    val opened = await(open(token, login())).newSession.getOrElse(Session())
    val nonce = opened.get(OAuthController.AcceptNonceKey)
    val start = call(controller.accept("google", nonce),
      get(routes.OAuthController.accept("google", nonce).url, session = opened))
    val away = sessionOf(start)
    val back = call(controller.callback("google"), get(s"/oauth/google/callback?${good(away.data)}", session = away))

    (sessionOf(back).get(Secured.AccountId) === Some(user.getId.toString)) and
      (UserIdentityJdbc.find("google", subject).map(_.userId) === Some(user.getId)) and (live(token) must beFalse)
  }

  /** An invitation of `user` into the contest whose sender is no longer an admin of it: accepted, it gives no role. */
  private def invitationOfFormerAdmin(user: User, into: ContestJury): String = {
    val token = invitation(user, into, Some("jury"))
    AccountTokenJdbc.findByHash(AccountTokenService.hash(token)).flatMap(_.createdBy)
      .foreach(TestData.removeMembership(_, into.getId))
    token
  }

  "Set password on an off account" should {

    "not be shown, and be refused with the reason when sent by hand, to its contest's admin and to root" in testDbApp {
      implicit app =>
        val off = contest(on = false)
        val c = off.getId
        val user = juror(c)
        val before = hashOf(user)
        forall(Seq(adminOf(c), verifiedRoot())) { by =>
          val shown = page(users().editUser(user.getId, Some(c)), by, Some(c))
          val sent = post(users().saveUser(), by, Some(c), form(user, c, "password" -> "a-new-password"): _*)
          (shown.select("#set-password, #share-password-link, button[form=reset-password]").size === 0) and
            (shown.select("#passwords-off").text === SwitchedOff) and
            (status(sent) === BAD_REQUEST) and (parsed(sent).text must contain(SwitchedOff)) and
            (parsed(sent).select("#set-password").size === 0) and
            (hashOf(user) === before) and (stored(user).emailVerified must beTrue)
        }
    }

    "be offered and taken while the contest is on" in testDbApp { implicit app =>
      val c = contest(on = true).getId
      val user = juror(c)
      val by = adminOf(c)
      val shown = page(users().editUser(user.getId, Some(c)), by, Some(c))
      (shown.select("#set-password").size === 1) and (shown.select("#passwords-off").size === 0) and
        (status(post(users().saveUser(), by, Some(c), form(user, c, "password" -> "a-new-password"): _*)) ===
          SEE_OTHER) and
        (PasswordSignIns.login(user.email, "a-new-password", PasswordUse.On).flatMap(_.id) === user.id)
    }

    "be refused under the account's lock, the switch gone off after the form's check" in testDbApp { _ =>
      val c = contest(on = true).getId
      val user = juror(c)
      val before = hashOf(user)
      val actor = User.findInContest(adminOf(c).getId, c).get
      switch(c, on = false)
      val refused = AccountTokenService.setPasswordByAdmin(actor, user.getId, Some(c), hash("late-password"),
        wikimediaSignIn = false, passwords = PasswordUse.On)
      (refused must beLeft(ShareLinkService.PasswordsOff: ShareLinkService.Refusal)) and (hashOf(user) === before)
    }

    "be refused where only an invitation that gives no role any more allowed it: nothing changed" in testDbApp { _ =>
      val user = juror(contest(on = false).getId)
      val before = stored(user)
      val token = invitationOfFormerAdmin(user, contest(on = true))
      PasswordUse.On.allowed(user.getId) must beTrue
      val refused = AccountTokenService.setPasswordByAdmin(verifiedRoot(), user.getId, None, hash("useless-password"),
        wikimediaSignIn = false, passwords = PasswordUse.On)
      (refused must beLeft(ShareLinkService.PasswordsOff: ShareLinkService.Refusal)) and
        (stored(user).password === before.password) and (stored(user).authVersion === before.authVersion) and
        (live(token) must beTrue)
    }
  }

  "a password link of an off account" should {

    "be refused with the reason, mailed by root or shared: no link, no mail, an earlier link left" in testDbApp {
      implicit app =>
        val c = contest(on = false).getId
        val user = juror(c)
        val root = verifiedRoot()
        val (_, earlier) = TestData.createLink(user.getId, AccountTokenJdbc.PasswordReset, user.email,
          createdBy = root.id)
        UserIdentityJdbc.create(UserIdentity("google", s"g${Unique.tag()}", user.getId))
        val mail = new RecordingMail

        val reset = post(users(mail).resetPassword(user.getId), root, Some(c))
        val shared = Seq(adminOf(c), root).map(by =>
          post(users(mail).sharePasswordLink(user.getId, Some(c)), by, Some(c)))

        (flash(reset).get("password-reset") === Some(SwitchedOff)) and
          forall(shared)(r => (status(r) === BAD_REQUEST) and (parsed(r).text must contain(SwitchedOff))) and
          (linksOf(user).size === 1) and (live(earlier) must beTrue) and (mail.sent must beEmpty) and
          (UserIdentityJdbc.findByUser(user.getId).size === 1)
    }

    "be refused for root too, the installation off, and made for them whatever their contests, it on" in testDbApp {
      implicit app =>
        val root = verifiedRoot()
        val other = verifiedRoot()
        TestData.addMembership(other.getId, contest(on = false).getId, "jury")
        def reset(passwords: PasswordUse) =
          flash(post(users(passwords = passwords).resetPassword(other.getId), root, None)).get("password-reset")
        (reset(PasswordUse.Off) === Some(RootSwitchedOff)) and (linksOf(other) must beEmpty) and
          (reset(PasswordUse.On) must beSome(startWith("A link to set a new password has been sent"))) and
          (linksOf(other).size === 1)
    }

    "say of a root account how it signs in, not to send it an invitation, which it can't get" in testDbApp {
      implicit app =>
        val (by, other) = (verifiedRoot(), verifiedRoot())
        val c = contest(on = true).getId
        TestData.addMembership(other.getId, c, "jury")
        val before = hashOf(other)
        val to = users(passwords = PasswordUse.Off)
        val shown = page(to.editUser(other.getId, Some(c)), by, Some(c))
        val sent = post(to.saveUser(), by, Some(c),
          form(other, c, "password" -> "a-new-password", "root" -> "true",
            "rootWas" -> "true"): _*)
        val shared = post(to.sharePasswordLink(other.getId, Some(c)), by, Some(c))
        (shown.select("#passwords-off").text === RootSwitchedOff) and
          forall(Seq(sent, shared))(r =>
            (status(r) === BAD_REQUEST) and (parsed(r).text must contain(RootSwitchedOff)) and
              (parsed(r).text must not(contain(SwitchedOff)))) and
          (hashOf(other) === before) and (linksOf(other) must beEmpty)
    }

    "take a provider only, made before the switch went off" in testDbApp { implicit app =>
      val c = contest(on = true).getId
      val user = juror(c)
      val Right((_, token, _)) = ShareLinkService.create(User.findInContest(adminOf(c).getId, c).get, user.getId,
        AccountTokenJdbc.PasswordReset, Some(c), wikimediaSignIn = true, passwords = PasswordUse.On): @unchecked
      switch(c, on = false)
      val opened = open(token, login())
      (status(opened) === OK) and (fields(parsed(opened)) === 0) and (buttons(parsed(opened)) === 2) and
        (parsed(opened).select("fieldset").text.toLowerCase must not(contain("password")))
    }
  }

  "the users page" should {

    def invites(shown: Document, user: User, c: Long): (Int, Int) =
      (shown.select(s"form[action=${routes.UserController.reinvite(user.getId, c).url}]").size,
        shown.select(s"form[action=${routes.UserController.shareInvitation(user.getId, c).url}]").size)

    "offer the invitation, mailed or shared, for an off account, and not for one that can use its password" in
      testDbApp { implicit app =>
        val c = contest(on = false).getId
        val admin = adminOf(c)
        val user = juror(c)
        // a member of a contest that is on too: its password signs in
        val elsewhere = juror(c)
        TestData.addMembership(elsewhere.getId, contest(on = true).getId, "jury")
        def shown(passwords: PasswordUse = PasswordUse.On) =
          page(users(passwords = passwords).users(Some(c)), admin, Some(c))
        val whileOff = shown()
        val installationOff = shown(PasswordUse.Off)
        switch(c, on = true)
        val whileOn = shown()
        (invites(whileOff, user, c) === ((1, 1))) and (invites(whileOff, elsewhere, c) === ((0, 0))) and
          (invites(installationOff, elsewhere, c)._1 === 1) and (invites(whileOn, user, c) === ((0, 0)))
      }

    "send or share it for an off account, not for one that can use its password" in testDbApp { implicit app =>
      val c = contest(on = false).getId
      val admin = adminOf(c)
      val user = juror(c)
      val mail = new RecordingMail
      def sent() = status(post(users(mail).reinvite(user.getId, c), admin, Some(c)))
      def shared() = status(post(users(mail).shareInvitation(user.getId, c), admin, Some(c)))

      (sent() === SEE_OTHER) and (mail.recipients === Seq(user.email)) and (shared() === OK) and {
        switch(c, on = true)
        (sent() === BAD_REQUEST) and (shared() === BAD_REQUEST) and (mail.sent.size === 1)
      }
    }

    "let exactly those send or share it who may for an unverified account" in testDbApp { implicit app =>
      /** The answers, for a target made in a contest that is on or off, to each actor's two requests. */
      def answers(on: Boolean): Seq[(String, Int, Int)] = {
        val c = contest(on).getId
        val other = contest(on).getId
        val (admin, root) = (adminOf(c), verifiedRoot())
        val actors = Seq("admin" -> admin, "root" -> root, "another contest's admin" -> adminOf(other),
          "organizer" -> account(Unique.email("org"), Some(c), "organizer", verified = true), "juror" -> juror(c))
        // off: verified, its password switched off; on: unverified, as today
        def target(role: String, elsewhere: Boolean = false, addressByAdmin: Boolean = false, isRoot: Boolean = false) = {
          val user = account(Unique.email("target"), if (isRoot) None else Some(c), role, verified = !on, root = isRoot)
          if (isRoot) TestData.addMembership(user.getId, c, "jury"): Unit
          if (elsewhere) TestData.addMembership(user.getId, other, "jury"): Unit
          if (addressByAdmin)
            sql"UPDATE users SET email_set_by_admin_at = NOW(3) WHERE id = ${user.getId}".update(): Unit
          user
        }
        val targets = Seq("juror" -> target("jury"), "co-admin" -> target("admin"),
          "root" -> target("jury", isRoot = true),
          "elsewhere" -> target("jury", elsewhere = true),
          "elsewhere, address by an admin" -> target("jury", elsewhere = true, addressByAdmin = true),
          "co-admin, address by an admin" -> target("admin", addressByAdmin = true))
        for ((who, by) <- actors; (whom, user) <- targets) yield {
          val current = by.contestId.orElse(Some(c))
          (s"$who: $whom", status(post(users().reinvite(user.getId, c), by, current)),
            status(post(users().shareInvitation(user.getId, c), by, current)))
        }
      }
      val today = answers(on = true)
      (today.map(_._2).toSet must containAllOf(Seq(SEE_OTHER, BAD_REQUEST, FORBIDDEN))) and
        (today.map(_._3).toSet must containAllOf(Seq(OK, FORBIDDEN))) and (answers(on = false) === today)
    }
  }

  "an off account's invitation" should {

    "be accepted with a Google account: signed in, it linked, the password cleared" in oauthApp {
      implicit app => implicit oauth =>
        val off = contest(on = false)
        val user = juror(off.getId)
        val token = invitation(user, off)
        acceptedWithGoogle(token, user) and (hashOf(user) must beNone)
    }

    "open on the buttons, no password form, its text naming no password" in testDbApp { implicit app =>
      val off = contest(on = false)
      val opened = open(invitation(juror(off.getId), off), login())
      val text = parsed(opened).select("fieldset").text
      (status(opened) === OK) and (buttons(parsed(opened)) === 2) and (fields(parsed(opened)) === 0) and
        (parsed(opened).select("form[action=/invitation]").size === 0) and
        (text must contain("Google or Wikimedia")) and (text.toLowerCase must not(contain("password")))
    }

    "say where nobody can sign in, on a host that offers no provider" in testDbApp { implicit app =>
      val off = contest(on = false)
      val user = juror(off.getId)
      val token = invitation(user, off)
      val opened = open(token, login(OAuthSettings.disabled))
      val sent = setPassword(token, "a-new-password", login(OAuthSettings.disabled))
      def says(result: Future[Result]) = {
        val page = parsed(result)
        (page.text must contain(PageNoProvider)) and (page.text must not(contain(PageOff))) and (buttons(
          page) === 0) and
          (fields(page) === 0)
      }
      (status(opened) === OK) and says(opened) and (status(sent) === CONFLICT) and says(sent) and
        (live(token) must beTrue)
    }

    "refuse a password sent after the switch went off, the link unused, no role given" in testDbApp { implicit app =>
      val into = contest(on = true)
      val user = TestData.createAccount(User("Ivy", Unique.email("ivy")))
      val token = invitation(user, into, Some("jury"))
      parsed(open(token, login())).select("input[type=password]").size === 2
      switch(into.getId, on = false)

      // two different ones too: there is no form to correct
      refusedHere(setPassword(token, "a-new-password", login()), token) and
        refusedHere(setPassword(token, "a-new-password", login(), repeat = Some("another-password")), token) and
        (hashOf(user) must beNone) and (UserContestJdbc.findByUser(user.getId) must beEmpty)
    }

    "tell nothing of a link that is invalid for another reason" in testDbApp { implicit app =>
      val off = contest(on = false)
      val token = invitation(juror(off.getId), off)
      sql"UPDATE account_token SET revoked_at = NOW(3) WHERE token_hash = ${AccountTokenService.hash(token)}".update()
      val unknown = AccountTokenService.generate()
      forall(Seq(token, unknown)) { t =>
        val sent = setPassword(t, "a-new-password", login())
        (status(sent) === NOT_FOUND) and (parsed(sent).text must not(contain("switched off")))
      }
    }

    "into a contest that is on, set a password that signs in then" in testDbApp { implicit app =>
      val user = juror(contest(on = false).getId)
      val into = contest(on = true)
      val token = invitation(user, into, Some("jury"))
      val sent = setPassword(token, "a-new-password", login())
      (session(sent).get(Secured.AccountId) === Some(user.getId.toString)) and
        (PasswordSignIns.login(user.email, "a-new-password", PasswordUse.On).flatMap(_.id) === user.id)
    }

    "into a contest that is on, by a former admin of it, set no password: no role comes with it" in oauthApp {
      implicit app => implicit oauth =>
        val off = contest(on = false).getId
        val user = juror(off)
        val before = hashOf(user)
        val token = invitationOfFormerAdmin(user, contest(on = true))
        def dropped[T](body: => T): (T, Int) = {
          val (result, lines) = LogCapture.ids(accounts = Seq(user.getId)).lines("security.account")(body)
          (result, lines.count(_.startsWith("invitation_role_dropped")))
        }
        // undone: no log line says that a role was dropped, until a provider's acceptance drops it
        val (refused, droppedThen) = dropped(refusedHere(setPassword(token, "a-new-password", login()), token))
        refused and (droppedThen === 0) and (hashOf(user) === before) and
          (UserContestJdbc.findByUser(user.getId).map(_.contestId) === Seq(off)) and {
            val (accepted, droppedNow) = dropped(acceptedWithGoogle(token, user))
            accepted and (droppedNow === 1)
          }
    }

    "be the way back of a member with only a password and a wiki account, once an admin adds their address" in
      oauthApp { implicit app => implicit oauth =>
        val c = contest(on = true).getId
        val user = TestData.createAccount(User("Wiki", "", password = Some(hash("secret")),
          wikiAccount = Some(Unique.wikiName("Wiki"))))
        TestData.addMembership(user.getId, c, "jury")
        val (admin, mail) = (adminOf(c), new RecordingMail)
        switch(c, on = false)
        def mailed() = status(post(users(mail).reinvite(user.getId, c), admin, Some(c)))
        def shared() = status(post(users(mail).shareInvitation(user.getId, c), admin, Some(c)))

        ((mailed(), shared()) === ((BAD_REQUEST, BAD_REQUEST))) and {
          val email = Unique.email("wiki")
          status(post(users(mail).saveUser(), admin, Some(c), form(user, c, "email" -> email): _*)) === SEE_OTHER
          (stored(user).email === email) and (mailed() === SEE_OTHER) and (mail.recipients.last === email) and
            acceptedWithGoogle(mail.lastToken, user)
        }
      }

    "replace a retired legacy hash where the contest is on; where it is off only a provider accepts it" in testDbApp {
      implicit app =>
        def retired(c: ContestJury): (User, String) = {
          val user = TestData.createAccount(User("Old", Unique.email("old"),
            password = Some(StoredPassword.RetiredLegacy), emailVerifiedAt = Some(ZonedDateTime.now)))
          TestData.addMembership(user.getId, c.getId, "jury")
          (user, invitation(user, c))
        }
        val (replaced, link) = retired(contest(on = true))
        val (kept, offLink) = retired(contest(on = false))
        (status(setPassword(link, "a-new-password", login())) === SEE_OTHER) and
          (PasswordSignIns.login(replaced.email, "a-new-password", PasswordUse.On).flatMap(_.id) === replaced.id) and
          refusedHere(setPassword(offLink, "a-new-password", login()), offLink) and
          (hashOf(kept) === Some(StoredPassword.RetiredLegacy))
    }
  }

  "adding a person" should {

    def add(user: User, into: ContestJury, mail: RecordingMail, send: Boolean = true,
        passwords: PasswordUse = PasswordUse.On)(implicit app: Application): UserService.Added =
      userServiceWith(mail, offering, passwords).addToContest(adminOf(into.getId),
        User(user.fullname, user.email, roles = Set("jury")), Some(into), sendInvitation = send)(messagesOf,
        LinkHost(Some(Host)))

    "mail a new invitee of a contest that is off a way to sign in, and no password or login" in testDbApp {
      implicit app =>
        val mail = new RecordingMail
        add(User("New", Unique.email("new")), contest(on = false), mail)
        val text = mail.sent.head._4
        (text must contain("sign in with Google or Wikimedia")) and (text.toLowerCase must not(contain("password"))) and
          (text must not(contain("login")))
    }

    "say in the contest's own greeting that no password is needed" in testDbApp { implicit app =>
      val (mail, into) = (new RecordingMail, contest(on = false))
      TestData.setGreeting(into.getId, Greeting(Some("Password: {{Password}}"), use = true))
      add(User("New", Unique.email("new")), ContestJuryJdbc.findById(into.getId).get, mail)
      mail.sent.head._4 must startWith("Password: none needed: sign in with Google or Wikimedia at the link below\n\n" +
        "Follow this link within 7 days to sign in with Google or Wikimedia:\nhttps://")
    }

    "say it where Save on the greeting page stored the tool's own greeting, which names a login" in testDbApp {
      implicit app =>
        val (mail, on, off) = (new RecordingMail, contest(on = true), contest(on = false))
        val toolsOwn = offering.get[String]("wlxjury.greeting")
        // as a browser posts the text area: CRLF, and a blank line at its end
        val saved = Greeting(Some(toolsOwn.replace("\r\n", "\n").replace("\n", "\r\n") + "\r\n "), use = true)
        Seq(on, off).foreach { into =>
          TestData.setGreeting(into.getId, saved)
          add(User("New", Unique.email("new")), ContestJuryJdbc.findById(into.getId).get, mail)
        }
        val Seq(toOn, toOff) = mail.sent.map(_._4).toSeq: @unchecked
        (toOn must contain("with login: ")) and (toOff must contain("sign in with Google or Wikimedia")) and
          (toOff.toLowerCase must not(contain("password"))) and (toOff must not(contain("login")))
    }

    "tell its owner, in the mail that a role was given, of no password" in testDbApp { implicit app =>
      val off = contest(on = false)
      val user = juror(contest(on = false).getId)
      val refused = juror(contest(on = false).getId)
      sql"UPDATE users SET email_set_by_admin_at = NOW(3) WHERE id = ${refused.getId}".update()
      val mail = new RecordingMail
      val admin = adminOf(off.getId)
      def told(account: User) = {
        mail.sent.clear()
        val added = userServiceWith(mail, offering).addAccountToContest(admin, account.getId, off, "jury",
          tellOwner = true)(messagesOf, LinkHost(Some(Host)))
        (added.added, mail.sent.map(_._4).toSeq)
      }
      (told(user) must beLike { case (JoinedContest(_, Mail.NotAsked), Seq(text)) =>
        (text must contain("To sign in, open the invitation or link the contest's admins send you.")) and
          (text.toLowerCase must not(contain("password")))
      }) and (told(refused) must beLike { case (JoinedContest(_, Mail.NotPossible), Seq(text)) =>
        (text must contain("To sign in, you need a link that only the tool's root administrator can create")) and
          (text.toLowerCase must not(contain("password")))
      })
    }

    "mail both ways where the contest is on and the host offers providers" in testDbApp { implicit app =>
      val mail = new RecordingMail
      add(User("New", Unique.email("new")), contest(on = true), mail)
      mail.sent.head._4 must contain("to sign in with Google or Wikimedia, or to set a password")
    }

    "offer or mail an invitation to an off account that joins another contest that is off" in testDbApp {
      implicit app =>
        val user = juror(contest(on = false).getId)
        val (mail, second) = (new RecordingMail, contest(on = false))
        (add(user, second, mail, send = false) must beLike { case JoinedContest(_, Mail.NotAsked) => ok }) and
          (mail.sent must beEmpty) and
          (add(user, contest(on = false), mail) must beLike { case JoinedContest(_, Mail.Sent) => ok }) and
          (mail.sent.head._4 must contain("sign in with Google or Wikimedia"))
    }

    "need none for an off account with a linked Google account: it signs in with that" in testDbApp { implicit app =>
      val user = juror(contest(on = false).getId)
      UserIdentityJdbc.create(UserIdentity("google", s"g${Unique.tag()}", user.getId))
      val (mail, into) = (new RecordingMail, contest(on = false))
      TestData.setGreeting(into.getId, Greeting(Some("Password: {{Password}}"), use = true))
      (add(user, ContestJuryJdbc.findById(into.getId).get, mail) must beLike {
        case JoinedContest(_, Mail.NotNeeded) => ok
      }) and (mail.sent.head._4 must contain("none needed: sign in with your Google or Wikimedia account"))
    }

    "greet an off account that joins a contest that is on with the password it has" in testDbApp { implicit app =>
      val user = juror(contest(on = false).getId)
      val (mail, into) = (new RecordingMail, contest(on = true))
      TestData.setGreeting(into.getId, Greeting(Some("Password: {{Password}}"), use = true))
      (add(user, ContestJuryJdbc.findById(into.getId).get, mail) must beLike {
        case JoinedContest(_, Mail.NotNeeded) => ok
      }) and (mail.sent.head._4 === "Password: the password you already use in WLX Jury")
    }
  }

  "an edit of an off account" should {

    "invite it, saying how it signs in, and say nothing of its password as its address changes" in testDbApp {
      implicit app =>
        val c = contest(on = false).getId
        val user = juror(c)
        val (admin, mail) = (adminOf(c), new RecordingMail)
        val invited =
          post(users(mail).saveUser(), admin, Some(c), form(user, c, "sendInvitation" -> "true"): _*)
        val changed =
          post(users(mail).saveUser(), admin, Some(c), form(user, c, "email" -> Unique.email("changed")): _*)
        (flash(invited).get("users-added") === Some("An invitation has been sent. With its link the person signs in " +
          "with Google or Wikimedia; the role applies already.")) and (mail.sent.count(
          _._4.contains("/invitation/")) === 1) and
          (flash(changed).get("users-added") must beSome(contain("No invitation was emailed"))) and
          (flash(changed).get("users-added") must beSome(not(contain("their current password"))))
    }
  }

  "the edit form of an off account, shown again" should {

    "say why there is no password to set, and offer root no reset, whatever the save was refused for" in testDbApp {
      implicit app =>
        val (off, on) = (contest(on = false).getId, contest(on = true).getId)
        val root = verifiedRoot()
        def again(user: User, c: Long, change: (String, String)) = {
          val sent = post(users().saveUser(), root, Some(c), form(user, c, change): _*)
          status(sent) === BAD_REQUEST
          val page = parsed(sent)
          (page.select("#passwords-off").text, page.select("button[form=reset-password]").size,
            page.select("#set-password").size)
        }
        // refused as the form is read, and by a check of the save
        val taken = juror(on)
        val changes = Seq("fullname" -> "", "roles" -> "root", "email" -> taken.email)
        val (offUser, onUser) = (juror(off), juror(on))
        forall(changes)(change =>
          (again(offUser, off, change) === ((SwitchedOff, 0, 0))) and (again(onUser, on, change) === (("", 1, 1))))
    }
  }

  "the page of a link to share" should {

    def shared(c: Long, passwords: PasswordUse)(implicit app: Application): String = {
      val user = account(Unique.email("invitee"), Some(c), "jury", password = None)
      parsed(post(users(passwords = passwords).shareInvitation(user.getId, c), adminOf(c), Some(c))).text
    }

    "say what the link does for the account" in testDbApp { implicit app =>
      val on = shared(contest(on = true).getId, PasswordUse.On)
      val off = shared(contest(on = false).getId, PasswordUse.On)
      (on must contain("A link to set a password or sign in")) and
        (on must contain("Anyone with this link can set this account's password or sign in to it with their own " +
          "Google or Wikimedia account")) and
        (off must contain("A link to sign in")) and (off must contain("with their own Google or Wikimedia account")) and
        (off must not(contain("set the account's password"))) and (off must not(contain("set this account's password")))
    }
  }

  "a link's wording" should {
    val keys = Seq("invitation.body", "invitation.body.tool", "invitation.link", "invitation.sent.role.given",
      "invitation.password.placeholder", "share.link.title", "share.link.invitation.help", "share.link.warning")

    "follow what the account may use and the providers of the link's host, else those configured" in testDbApp {
      implicit app =>
        val (on, off) = (juror(contest(on = true).getId), juror(contest(on = false).getId))
        // links on wlxjury.host, which offers none; Google on another host
        val elsewhere = Configuration.from(Map("wlxjury.host" -> "https://none.example.org/",
          "oauth.google.clientId" -> "google-client", "oauth.google.clientSecret" -> "google-secret",
          "oauth.google.hosts" -> Seq(Host)))
          .withFallback(app.configuration)
        def of(user: User, configuration: Configuration) = {
          val wording = userServiceWith(new RecordingMail, configuration).linkWordingOf(user)(implicitly, LinkHost.None)
          (wording.password, wording.providers.toSet)
        }
        (of(on, offering) === ((true, OAuthProviders.All.toSet))) and
          (of(off, offering) === ((false, OAuthProviders.All.toSet))) and
          (of(on, elsewhere) === ((true, Set()))) and
          // never one nobody can sign in with here
          (of(off, elsewhere) === ((false, Set("google")))) and
          // none anywhere: a password is all there is, once it is switched on
          (of(off, app.configuration) === ((true, Set())))
    }

    "be whole in each language: every placeholder filled, only the providers offered named" in testDbApp {
      implicit app =>
        val api = app.injector.instanceOf[MessagesApi]
        val args = Seq("a1", "a2", "a3", "a4")
        forall(for (l <- Seq("en", "uk", "ru", "fr"); key <- keys; password <- Seq(true, false)) yield (l, key, password)) {
          case (l, key, password) =>
            implicit val messages: Messages = api.preferred(Seq(Lang(l)))
            val `given` = key match {
              case "invitation.body"      => args
              case "invitation.body.tool" => args.take(3)
              case "invitation.link"      => args.take(2)
              case _                      => Nil
            }
            val text = UserService.LinkWording(password, Seq("google")).text(key, `given`: _*)
            (text must not(contain("{"))) and (text must not(contain("a5"))) and (text !== key) and
              (forall(`given`)(a => text must contain(a))) and
              (text must not(contain(messages("oauth.provider.wikimedia")))) and
              (key == "share.link.title" || text.contains("Google") must beTrue)
        }
    }
  }

  "root for an account without an email" should {
    "be refused with what to do first" in testDbApp { implicit app =>
      val c = contest(on = true).getId
      val user = TestData.createAccount(User("Wiki", "", password = Some(hash("secret")),
        wikiAccount = Some(Unique.wikiName("Wiki"))))
      TestData.addMembership(user.getId, c, "jury")
      val sent = post(users().saveUser(), verifiedRoot(), Some(c),
        form(user, c) ++ Seq("root" -> "true", "root" -> "false", "rootWas" -> "false"): _*)
      (status(sent) === BAD_REQUEST) and
        (parsed(sent).text must contain("Add an email address first, then send an invitation."))
    }
  }
}
