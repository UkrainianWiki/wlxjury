package controllers
package account.signin

import db.scalikejdbc.{AccountTokenJdbc, PasswordUse, User, UserIdentity, UserIdentityJdbc}
import org.specs2.matcher.MatchResult
import play.api.mvc.{Result, Session}
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import play.api.{Application, Configuration}
import scalikejdbc._
import services.AccountTokenService
import services.oauth.{ExternalProfile, OAuthProviders, OAuthSettings}
import testkit.Fixtures.verifiedRoot
import testkit.{LogCapture, RecordingMail, ScopedAppDbSpec, TestData, Unique}
import ua.org.wikimedia.wlx.jury.ContestJury

import scala.concurrent.Future

/** Accepting an invitation or a password link by signing in with Google or Wikimedia ([[OAuthController]]'s mode
  * `accept`): from the link's own page only, the link that page showed, for the link's account whoever is signed in
  * in this browser. What the acceptance itself proves and refuses is `services.AcceptLinkByProviderSpec`'s.
  */
class OAuthAcceptSpec extends ScopedAppDbSpec with FakeOAuth {

  /** An account without a password and an invitation mailed to it, into the contest if one is given. */
  private def invited(contest: Option[ContestJury] = None, wikiAccount: Option[String] = None): (User, String) = {
    val user = TestData.createAccount(
      User("Ivy", Unique.email("ivy"), password = None, wikiAccount = wikiAccount))
    val (_, token) = TestData.createLink(user.getId, AccountTokenJdbc.Invitation, user.email,
      contest.flatMap(_.id), contest.map(_ => "jury"), Some(verifiedRoot().getId))
    (user, token)
  }

  /** `from`'s session once the link's page is open in it. */
  private def pageOf(token: String, nonce: String = "n1", from: Session = Session()): Session =
    Session(from.data ++ OAuthController.offer(token, nonce))

  private def start(page: Session, nonce: Option[String] = Some("n1"), provider: String = "google",
      site: Option[String] = None, host: String = Host)(
      implicit app: Application, oauth: ExampleOAuth): Future[Result] = {
    val request = get(routes.OAuthController.accept(provider, nonce).url, host = host, session = page)
    call(controller.accept(provider, nonce), site.fold(request)(v => request.withHeaders("Sec-Fetch-Site" -> v)))
  }

  private def back(flow: Session, query: Map[String, String] => String = good, provider: String = "google")(
      implicit app: Application, oauth: ExampleOAuth): Future[Result] =
    call(controller.callback(provider), get(s"/oauth/$provider/callback?${query(flow.data)}", session = flow))

  /** The link's page, the start and the callback. */
  private def accept(token: String, provider: String = "google", from: Session = Session())(
      implicit app: Application, oauth: ExampleOAuth): Future[Result] =
    back(sessionOf(start(pageOf(token, from = from), provider = provider)), provider = provider)

  private def live(token: String): Boolean =
    AccountTokenJdbc.findByHash(AccountTokenService.hash(token)).exists(_.live)

  private def stored(user: User): User = User.findById(user.getId).get

  private val PageKeys = Seq(OAuthController.OfferedLink, OAuthController.AcceptNonceKey)

  private def flowKeysOf(result: Future[Result]): Seq[String] =
    OAuthController.FlowKeys.filter(sessionOf(result).get(_).isDefined)

  /** Back on the sign-in page with the message, no flow left. */
  private def refused(result: Future[Result], messageKey: String): MatchResult[Any] =
    (status(result) === SEE_OTHER) and
      (redirectLocation(result) === Some(routes.LoginController.login(None).url)) and
      (flash(result).get(OAuthController.FlashError) === Some(messageKey)) and
      // the sign-in page shows no other
      (OAuthController.MessageKeys must contain(messageKey)) and
      (flowKeysOf(result) must beEmpty) and
      (sessionOf(result).get(OAuthController.AcceptedLink) must beNone)

  "the start [J-04]" should {
    "leave for the provider with the page's link, its value nowhere" in oauthApp { implicit app => implicit oauth =>
      val (_, token) = invited()

      val result = start(pageOf(token), site = Some("same-origin"))

      status(result) === SEE_OTHER
      val location = redirectLocation(result).get
      location must startWith("https://google.example/authorize?")
      location must not(contain(token))
      location must not(contain(AccountTokenService.hash(token)))
      val after = sessionOf(result)
      after.get(OAuthController.Mode) === Some(OAuthController.AcceptMode)
      after.get(OAuthController.AcceptedLink) === Some(AccountTokenService.hash(token))
      after.data.values.filter(_.contains(token)) must beEmpty
      header(CACHE_CONTROL, result) === Some("no-store")
      live(token) must beTrue
    }

    "refuse a request that is not the page's: no nonce, a wrong one, another site's" in oauthApp {
      implicit app => implicit oauth =>
        val (_, token) = invited()
        val page = pageOf(token)

        refused(start(page, nonce = None), "oauth.accept.page.old")
        refused(start(page, nonce = Some("guessed")), "oauth.accept.page.old")
        refused(start(page, site = Some("cross-site")), "oauth.accept.page.old")
        // a sibling host's, on the same registrable domain
        refused(start(page, site = Some("same-site")), "oauth.accept.page.old")
        // a visitor who opened no link's page: another site's link to the start
        refused(start(Session(), site = Some("cross-site")), "oauth.accept.page.old")
        refused(start(Session()), "oauth.accept.page.old")
        // the own profile's nonce is not the page's
        val profile = Session(page.data + (OAuthController.LinkNonceKey -> "profile-nonce"))
        refused(start(profile, nonce = Some("profile-nonce")), "oauth.accept.page.old")
    }

    "follow the last link's page opened, and refuse the page opened before it" in oauthApp {
      implicit app => implicit oauth =>
        val (_, first) = invited()
        val (_, second) = invited()
        val both = pageOf(second, "n2", from = pageOf(first, "n1"))

        refused(start(both, nonce = Some("n1")), "oauth.accept.page.old")
        sessionOf(start(both, nonce = Some("n2"))).get(OAuthController.AcceptedLink) ===
          Some(AccountTokenService.hash(second))
    }

    "not offer a provider on a host not configured for it, nor an unknown one" in oauthApp {
      implicit app => implicit oauth =>
        val (_, token) = invited()

        status(start(pageOf(token), host = Other)) === NOT_FOUND
        status(start(pageOf(token), provider = "github")) === NOT_FOUND
    }

    "carry nothing of a flow left in the session" in oauthApp { implicit app => implicit oauth =>
      val (_, token) = invited()
      val left = Session(Map(OAuthController.Mode -> OAuthController.LinkMode, OAuthController.LinkUser -> "1",
        OAuthController.ReturnTo -> "/round/stat", OAuthController.StateKey -> "old"))

      val after = sessionOf(start(pageOf(token, from = left)))

      after.get(OAuthController.Mode) === Some(OAuthController.AcceptMode)
      after.get(OAuthController.LinkUser) must beNone
      after.get(OAuthController.ReturnTo) must beNone
      after.get(OAuthController.StateKey) !== Some("old")
    }
  }

  "the callback [J-04]" should {
    "sign in the link's account in the invitation's contest, with whatever address the identity has" in oauthApp {
      implicit app => implicit oauth =>
        val contest = newContest()
        val (user, token) = invited(Some(contest))
        // a later contest of the account's, where a plain sign-in would go
        TestData.addMembership(user.getId, newContest().getId, "jury")
        google.profile = googleProfile(subj("g-1"), Unique.email("personal", "gmail.com"))

        val result = accept(token)

        status(result) === SEE_OTHER
        redirectLocation(result) === Some(routes.LoginController.index.url)
        header("Referrer-Policy", result) === Some("no-referrer")
        header(CACHE_CONTROL, result) === Some("no-store")
        val after = sessionOf(result)
        actsAs(after) === Some(user.getId)
        after.get(Secured.CurrentContestId) === Some(contest.getId.toString)
        flowKeysOf(result) must beEmpty
        PageKeys.flatMap(after.get) must beEmpty
        UserIdentityJdbc.find("google", subj("g-1")).map(_.userId) === Some(user.getId)
        live(token) must beFalse
    }

    "refuse a link used, revoked or expired meanwhile" in oauthApp { implicit app => implicit oauth =>
      google.profile = googleProfile(subj("g-1"), Unique.email("personal", "gmail.com"))
      val meanwhile = Map[String, String => Any](
        "used" -> (t =>
          AccountTokenService.acceptPasswordLink(t, hash("their-password"),
            passwords = PasswordUse.On).isRight must beTrue),
        "revoked" -> (t =>
          sql"UPDATE account_token SET revoked_at = NOW(3) WHERE token_hash = ${AccountTokenService.hash(t)}"
            .update.apply()),
        "expired" -> (t =>
          sql"""UPDATE account_token SET expires_at = NOW(3) - INTERVAL 1 SECOND
                WHERE token_hash = ${AccountTokenService.hash(t)}""".update.apply())
      )
      forall(meanwhile.toSeq) { case (what, change) =>
        val (_, token) = invited()
        val flow = sessionOf(start(pageOf(token)))
        change(token)

        val result = back(flow)

        refused(result, "oauth.accept.link.invalid").updateMessage(m => s"$what: $m") and
          (actsAs(sessionOf(result)) must beNone) and
          (UserIdentityJdbc.findAny("google", subj("g-1")) must beNone)
      }
    }

    "refuse another account's identity, an unlinked one too: the link stays" in oauthApp {
      implicit app => implicit oauth =>
        val (owner, _) = invited()
        val (user, token) = invited()
        UserIdentityJdbc.create(UserIdentity("google", subj("g-1"), owner.getId))
        google.profile = googleProfile(subj("g-1"), Unique.email("personal", "gmail.com"))

        def refusedForOwner() = {
          val (result, lines) = accountLog(LogCapture.ids(accounts = Seq(user.getId)))(await(accept(token)))
          refused(Future.successful(result), "oauth.linked.other")
          actsAs(sessionOf(Future.successful(result))) must beNone
          UserIdentityJdbc.findAny("google", subj("g-1")).map(_._1.userId) === Some(owner.getId)
          lines must contain(
            s"""oauth_refused provider="google" mode=accept reason="linked_to_other" accountId=${user.getId}""")
          live(token) must beTrue
        }
        refusedForOwner()
        UserIdentityJdbc.delete(owner.getId, "google", subj("g-1")) must beTrue
        refusedForOwner()
    }

    "leave the link as it was when the person cancels or the provider fails: its page starts again" in oauthApp {
      implicit app => implicit oauth =>
        val (user, token) = invited()
        google.profile = googleProfile(subj("g-1"), Unique.email("personal", "gmail.com"))
        def state(flow: Map[String, String]) = s"state=${flow(OAuthController.StateKey)}"

        val cancelled = back(sessionOf(start(pageOf(token))), f => s"error=access_denied&${state(f)}")
        refused(cancelled, "oauth.cancelled")
        val failed = back(sessionOf(start(sessionOf(cancelled))), f => s"code=bad-code&${state(f)}")
        refused(failed, "oauth.failed")
        val forged = back(sessionOf(start(sessionOf(failed))), _ => "code=good-code&state=forged")
        refused(forged, "oauth.failed")
        live(token) must beTrue

        actsAs(sessionOf(back(sessionOf(start(sessionOf(forged)))))) === Some(user.getId)
    }

    "sign in the link's account, not the one signed in here, which gets no identity" in oauthApp {
      implicit app => implicit oauth =>
        val other = account(Unique.email("other"), None, "jury", verified = true)
        val (user, token) = invited()
        google.profile = googleProfile(subj("g-1"), other.email)

        val result = accept(token, from = signedInAs(other))

        actsAs(sessionOf(result)) === Some(user.getId)
        UserIdentityJdbc.find("google", subj("g-1")).map(_.userId) === Some(user.getId)
        UserIdentityJdbc.findByUser(other.getId) must beEmpty
    }

    "leave somebody else signed in here as they were when it is refused" in oauthApp { implicit app => implicit oauth =>
      val other = account(Unique.email("other"), None, "jury", verified = true)
      val (owner, _) = invited()
      val (_, token) = invited()
      UserIdentityJdbc.create(UserIdentity("google", subj("g-1"), owner.getId))
      google.profile = googleProfile(subj("g-1"), Unique.email("personal", "gmail.com"))

      val result = accept(token, from = signedInAs(other))

      refused(result, "oauth.linked.other")
      actsAs(sessionOf(result)) === Some(other.getId)
    }

    "accept the link it left with, not one whose page was opened meanwhile" in oauthApp {
      implicit app => implicit oauth =>
        val (user, token) = invited()
        val (_, later) = invited()
        google.profile = googleProfile(subj("g-1"), Unique.email("personal", "gmail.com"))

        val result = back(pageOf(later, "n2", from = sessionOf(start(pageOf(token)))))

        actsAs(sessionOf(result)) === Some(user.getId)
        live(later) must beTrue
    }

    "accept no link once a plain sign-in was started in the same browser" in oauthApp {
      implicit app => implicit oauth =>
        val (_, token) = invited()
        google.profile = googleProfile(subj("g-1"), Unique.email("personal", "gmail.com"))
        val accepting = sessionOf(start(pageOf(token)))
        val signingIn = sessionOf(call(controller.login("google"), get("/oauth/google/login", session = accepting)))

        // the link's callback, then the sign-in's
        refused(back(signingIn, _ => good(accepting.data)), "oauth.failed")
        refused(back(signingIn), "oauth.no.account")
        live(token) must beTrue
        UserIdentityJdbc.findAny("google", subj("g-1")) must beNone
    }

    "verify the account's wiki account only by a Wikimedia sign-in of that name" in oauthApp {
      implicit app => implicit oauth =>
        val (jane, janes) = invited(wikiAccount = Some(wiki("Jane Doe")))
        wikimedia.profile = ExternalProfile("wikimedia", subj("w-1"), username = Some(wiki("Jane_Doe")))
        actsAs(sessionOf(accept(janes, "wikimedia"))) === Some(jane.getId)
        stored(jane).wikiAccountVerified must beTrue

        val (joan, joans) = invited(wikiAccount = Some(wiki("Joan Doe")))
        wikimedia.profile = ExternalProfile("wikimedia", subj("w-2"), username = Some(wiki("Someone Else")))
        actsAs(sessionOf(accept(joans, "wikimedia"))) === Some(joan.getId)
        stored(joan).wikiAccount === Some(wiki("Joan Doe"))
        stored(joan).wikiAccountVerified must beFalse
    }

    "sign in also when the wiki account's check fails after the acceptance, logged by class and id" in oauthApp {
      implicit app => implicit oauth =>
        val (user, token) = invited(wikiAccount = Some(wiki("Jane Doe")))
        // a null username: stored as none, it breaks the check of the wiki account, the only reader of it by then
        wikimedia.profile = ExternalProfile("wikimedia", subj("w-1"), username = Some(null))

        val (result, lines) = accountLog(LogCapture.ids(accounts = Seq(user.getId)))(await(accept(token, "wikimedia")))

        actsAs(sessionOf(Future.successful(result))) === Some(user.getId)
        live(token) must beFalse
        stored(user).wikiAccountVerified must beFalse
        lines must contain(
          s"wiki_account_verify_failed accountId=${user.getId} error=${classOf[NullPointerException].getName}")
    }

    "refuse a shared link of an account without an email once Wikimedia sign-in is offered" in oauthApp {
      implicit app => implicit oauth =>
        // Google alone, on the same host
        val googleOnly = new OAuthSettings(Configuration.from(Map("oauth.google.clientId" -> "google-client",
          "oauth.google.clientSecret" -> "google-secret", "oauth.google.hosts" -> Seq(Host))))
        val contest = newContest()
        val user = TestData.createAccount(User("Ivy", "", None, Set("jury"), None, contest.id,
          wikiAccount = Some(wiki("Ivy"))))
        val (_, token) = TestData.createLink(user.getId, AccountTokenJdbc.Invitation, "", contest.id, Some("jury"),
          verifiedRoot().id, shared = true)
        google.profile = googleProfile(subj("g-1"), Unique.email("personal", "gmail.com"))
        def acceptOn(c: OAuthController): Future[Result] = {
          val flow = sessionOf(call(c.accept("google", Some("n1")),
            get(routes.OAuthController.accept("google", Some("n1")).url, session = pageOf(token))))
          call(c.callback("google"), get(s"/oauth/google/callback?${good(flow.data)}", session = flow))
        }

        val (result, lines) = accountLog(LogCapture.ids(accounts = Seq(user.getId)))(await(acceptOn(controller)))
        refused(Future.successful(result), "oauth.accept.link.invalid")
        lines.filter(_.contains(s"reason=${AccountTokenService.SignsInWithWikimedia.reason} ")) must haveSize(1)
        live(token) must beTrue

        // the same link, where the account can't sign in with Wikimedia
        actsAs(sessionOf(acceptOn(controllerWith(new OAuthProviders(Seq(google, wikimedia)), googleOnly)))) ===
          Some(user.getId)
        live(token) must beFalse
    }

    "make no root of a shared link's holder who gave the account a wiki account of their own" in oauthApp {
      implicit app => implicit oauth =>
        val contest = newContest()
        val root = verifiedRoot()
        val juror = TestData.createAccount(User("Ivy", Unique.email("ivy"), None, Set("jury"), None, contest.id))
        val (_, token) = TestData.createLink(juror.getId, AccountTokenJdbc.Invitation, juror.email, contest.id,
          Some("jury"), root.id, shared = true)
        google.profile = googleProfile(subj("g-1"), Unique.email("personal", "gmail.com"))
        wikimedia.profile = ExternalProfile("wikimedia", subj("w-1"), username = Some(wiki("Holder")))

        // the link accepted with Google, then the holder's own Wikimedia account linked on the profile
        val holder = sessionOf(accept(token))
        actsAs(holder) === Some(juror.getId)
        val flow = sessionOf(call(controller.link("wikimedia", Some("p1")),
          get("/oauth/wikimedia/link", session = Session(holder.data + (OAuthController.LinkNonceKey -> "p1")))))
        val linked = back(flow, provider = "wikimedia")
        redirectLocation(linked) === Some(routes.OAuthController.wikiAccountPage(subj("w-1")).url)
        // and its name made the account's ("Use it")
        val set = call(controller.setWikiAccount(),
          FakeRequest(POST, "/oauth/wiki-account")
            .withSession(sessionOf(linked).data.toSeq: _*).withFormUrlEncodedBody("subject" -> subj("w-1")))
        flash(set).get(OAuthController.FlashSuccess) === Some("oauth.linked.wiki.set")
        val held = stored(juror)
        (held.wikiAccount, held.wikiAccountVerified, held.emailVerified) === ((Some(wiki("Holder")), true, false))

        // the address on the account is still nobody's proven one: the form's check, and the one under the lock
        val rootSession = signedInAs(root).data + (Secured.CurrentContestId -> contest.getId.toString)
        val saved = call(userController(new RecordingMail).saveUser(),
          FakeRequest(POST, "/users/save")
            .withSession(rootSession.toSeq: _*)
            .withFormUrlEncodedBody("contest" -> contest.getId.toString, "id" -> juror.getId.toString,
              "fullname" -> held.fullname, "email" -> held.email, "wikiAccount" -> wiki("Holder"), "roles" -> "jury",
              "root" -> "true", "rootWas" -> "false").withCSRFToken)
        status(saved) === BAD_REQUEST
        contentAsString(saved) must contain("Root only for an account whose owner has verified its email")
        User.setRootLocked(root, juror.getId, root = true) === Left("root.needs.verified.email")
        stored(juror).isRoot must beFalse
    }

    "sign root in by its mailed password link, logged at WARN" in oauthApp { implicit app => implicit oauth =>
      val root = verifiedRoot()
      val (_, token) = TestData.createLink(root.getId, AccountTokenJdbc.PasswordReset, root.email,
        createdBy = Some(root.getId))
      google.profile = googleProfile(subj("g-root"), Unique.email("personal", "gmail.com"))

      val (result, events) =
        LogCapture.ids(accounts = Seq(root.getId)).events("security.account")(await(accept(token)))

      actsAs(sessionOf(Future.successful(result))) === Some(root.getId)
      events.map(LogCapture.leveled) must contain(
        s"WARN oauth_link_accepted provider=google accountId=${root.getId} root=true")
    }

    "log the acceptance by ids: neither the link, its hash nor an address" in oauthApp {
      implicit app => implicit oauth =>
        val (user, token) = invited()
        val personal = Unique.email("personal", "gmail.com")
        google.profile = googleProfile(subj("google-subject"), personal)

        val (_, lines, named) = accountLogNaming(LogCapture.ids(accounts = Seq(user.getId)))(await(accept(token)))

        lines must contain(s"oauth_link_accepted provider=google accountId=${user.getId}")
        named.naming(token, AccountTokenService.hash(token), user.email, personal, subj("google-subject")) must beEmpty
    }
  }
}
