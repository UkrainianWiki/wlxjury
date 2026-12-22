package controllers
package account.signin

import db.scalikejdbc.AccountTokenJdbc
import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.{LockWaits, User, UserContestJdbc, UserIdentity, UserIdentityJdbc}
import modules.BlockingExecutionContext
import modules.SignInExecutionContext
import org.apache.pekko.stream.Materializer
import org.intracer.wmua.ContestJury
import org.specs2.specification.BeforeEach
import play.api.i18n.Messages
import play.api.mvc._
import play.api.test.CSRFTokenHelper._
import play.api.test._
import play.api.{Application, Configuration}
import scalikejdbc._
import services.AccountTokenService
import services.oauth._
import services.{LinkHost, UserService}
import testkit.Fixtures.verifiedRoot
import testkit.LogCapture
import testkit.Unique
import testkit.{AccountTestSupport, AppDbSpec, RecordingMail}
import testkit.{SerialGroup, TestData}

import java.net.URI
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.Try

/** The original's OAuthControllerSpec (oauth-login, 97cf9d07 + 405f6a7e), ported to S2/S3, with
  * the negative cases of the port: no account for an uninvited person, a forged state, an open
  * redirect, a deleted or deactivated account, an auth version bump. The providers are fakes:
  * no call leaves the JVM (the real ones are tested against a local fake, ProvidersSpec).
  */
class OAuthControllerSpec extends AppDbSpec with Results with AccountTestSupport with BeforeEach with SerialGroup {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root and runs its work on threads of its own"

  // the sign-ins' subjects ((provider, subject) is user_identity's key) and the wiki accounts of the example's own
  // (testing practices §1.9a): other examples' identities and accounts stay (§2.1a)
  @volatile private var tag = ""
  override protected def before: Any = tag = Unique.tag()
  private def subj(subject: String): String = subject + tag
  private def wiki(name: String): String = name + tag

  private implicit def materializer(implicit app: Application): Materializer = app.materializer

  private val Host = "jury.example.org"
  private val Other = "jury.other.example"

  /** Signs in whoever `profile` says, for the code "good-code". */
  private class FakeProvider(val id: String) extends OAuthProvider {
    @volatile var profile: ExternalProfile = ExternalProfile(id, "nobody")
    @volatile var exchanges = 0

    def authorizationUri(client: OAuthClient, redirectUri: URI, flow: OAuthFlow): URI =
      URI.create(s"https://$id.example/authorize?client_id=${client.clientId}&state=${flow.state.getValue}&redirect_uri=$redirectUri")

    def exchange(client: OAuthClient, redirectUri: URI, code: String, flow: OAuthFlow): ExternalProfile = {
      exchanges += 1
      if (code == "good-code") profile
      else if (code == "boom-code") throw new IllegalStateException("database down")
      else throw new OAuthException("token error: invalid_grant")
    }
  }

  private val google = new FakeProvider(OAuthProviders.Google)
  private val wikimedia = new FakeProvider(OAuthProviders.Wikimedia)

  private val settings = new OAuthSettings(
    Configuration.from(
      Map(
        "oauth.google.clientId" -> "google-client",
        "oauth.google.clientSecret" -> "google-secret",
        "oauth.google.hosts" -> Seq(Host),
        "oauth.wikimedia.clients" -> Seq(Map("host" -> Host, "clientId" -> "wm-client", "clientSecret" -> "wm-secret"))
      )
    )
  )

  private def controller(
      implicit app: Application): OAuthController = controllerWith(new OAuthProviders(Seq(google, wikimedia)))

  private def controllerWith(providers: OAuthProviders)(implicit app: Application): OAuthController =
    new OAuthController(
      settings,
      providers,
      app.injector.instanceOf[BlockingExecutionContext],
      app.injector.instanceOf[ControllerComponents],
      ThemeCookies.default, tx = PoolTxRunner
    )

  private def loginPageController(implicit app: Application) =
    new LoginController(userService(new RecordingMail), app.injector.instanceOf[ControllerComponents],
      app.injector.instanceOf[SignInExecutionContext], ThemeCookies.default, settings, tx = PoolTxRunner)

  private def profileController(implicit app: Application) =
    new UserController(app.injector.instanceOf[ControllerComponents], userService(new RecordingMail),
      app.injector.instanceOf[BlockingExecutionContext], ThemeCookies.default, settings, tx = PoolTxRunner)

  private def get(path: String, host: String = Host, session: Session = Session()) =
    FakeRequest(GET, path).withHeaders(HOST -> host).withSession(session.data.toSeq: _*)

  /** Leaves for the provider and comes back with `query`; the callback's result. */
  private def signIn(provider: String, query: Map[String, String] => String, session: Session = Session(),
      returnTo: Option[String] = None)(implicit app: Application): Future[Result] = {
    val started = controller.login(provider, returnTo)(get(s"/oauth/$provider/login", session = session))
    status(started) === SEE_OTHER
    val flowSession = Session(session.data ++ sessionOf(started).data)
    val callback = s"/oauth/$provider/callback?${query(flowSession.data)}"
    controller.callback(provider)(get(callback, session = flowSession))
  }

  private def sessionOf(result: Future[Result]): Session = session(result)

  private def good(flow: Map[String, String]): String = s"code=good-code&state=${flow(OAuthController.StateKey)}"

  /** Another transaction that holds an account's `users` row for update (a chooser's link, say:
    * `IdentityLinker.linkChosen`), from [[hold]] until [[release]].
    */
  private final class AccountRowHolder(accountId: Long) {
    private val pool = Executors.newFixedThreadPool(1)
    private val held = new CountDownLatch(1)
    private val go = new CountDownLatch(1)
    @volatile private var holder: Option[Future[Unit]] = None

    def hold(): Unit = {
      holder = Some(Future(DB.localTx { implicit s =>
        sql"SELECT id FROM users WHERE id = $accountId FOR UPDATE".map(_.long(1)).single()
        held.countDown()
        go.await(30, TimeUnit.SECONDS): Unit
      })(ExecutionContext.fromExecutor(pool)))
      held.await(30, TimeUnit.SECONDS): Unit
    }

    def release(): Unit =
      try {
        go.countDown()
        holder.foreach(Await.result(_, 30.seconds))
      } finally pool.shutdownNow(): Unit
  }

  /** `unlink`, which meets `holder`'s lock: whether it waited for the account's row ("LOCK WAIT") and whether the
    * account's identities were free of its locks meanwhile (it takes the row first, then `user_identity`, db §7.1: the
    * reverse deadlocked with a chooser's link); its result once the row is let go.
    */
  private def againstHeldRow(accountId: Long, holder: AccountRowHolder)(
      unlink: => Future[Result]): (String, Boolean, Future[Result]) = {
    val waiter = Future(unlink)(ExecutionContext.global).flatten
    try {
      val waited = LockWaits.rowLockWaits("users", accountId, Seq("X"), waiter)
      val identitiesFree = Try(DB.localTx { implicit s =>
        sql"SELECT subject FROM user_identity WHERE user_id = $accountId FOR UPDATE NOWAIT".map(_.string(1)).list()
      }).isSuccess
      (waited, identitiesFree, waiter)
    } finally {
      holder.release()
      Await.ready(waiter, 30.seconds): Unit
    }
  }

  /** A signed-in session of `user`, as a password sign-in makes it. */
  private def signedInAs(user: User): Session = Session(Secured.signedInSession(user, user.emailLo, keep = false).toMap)

  /** Leaves for the provider to link, from `user`'s own profile (its link nonce, M3). */
  private def linkStart(provider: String, user: User, from: Session = Session())(
      implicit app: Application): Future[Result] =
    call(controller.link(provider, Some("profile-nonce")),
      get(s"/oauth/$provider/link",
        session = Session((if (from.isEmpty) signedInAs(user) else from).data +
          (OAuthController.LinkNonceKey -> "profile-nonce"))))

  /** Links `profile` to `user`'s account from their profile; the callback's result. */
  private def linkWith(provider: String, user: User, from: Session = Session())(
      implicit app: Application): Future[Result] = {
    val ps = sessionOf(linkStart(provider, user, from))
    controller.callback(provider)(get(s"/oauth/$provider/callback?${good(ps.data)}", session = ps))
  }

  /** The account the session acts as, if any (Secured.sessionUserOf: id, version, S3's limits). */
  private def actsAs(
      s: Session): Option[Long] = Secured.sessionUserOf(FakeRequest().withSession(s.data.toSeq: _*)).flatMap(_.id)

  /** An account whose holder proved its email, a member of the contest with `role`. */
  private def verified(email: String, role: String = "organizer", wikiAccount: Option[String] = None)(
      implicit contest: ContestJury): User = {
    val u = unaffiliated(email, wikiAccount)
    TestData.addMembership(u.getId, contest.getId, role)
    u
  }

  /** An account whose holder proved its email, a member of no contest. */
  private def unaffiliated(email: String, wikiAccount: Option[String] = None): User =
    account(email, None, "jury", verified = true, wikiAccount = wikiAccount)

  private def verifyWiki(u: User): User = {
    sql"UPDATE users SET wiki_account_verified_at = NOW(3) WHERE id = ${u.getId}".update.apply()
    User.findById(u.getId).get
  }

  /** A Google profile with a verified email Google is authoritative for (M4): a Gmail address, or
    * here a Workspace account's (an `hd` claim).
    */
  private def googleProfile(sub: String, email: String) =
    ExternalProfile("google", sub, Some(email), emailVerified = true,
      hostedDomain = Option.when(!email.endsWith("@gmail.com"))(email.substring(email.indexOf('@') + 1)))

  "login [J-04]" should {
    "send the user to the provider, keeping the sign-in in the session" in testDbApp { implicit app =>
      val result = controller.login("google")(get("/oauth/google/login"))

      status(result) === SEE_OTHER
      val location = redirectLocation(result).get
      location must startWith("https://google.example/authorize?client_id=google-client")
      location must contain(s"redirect_uri=https://$Host/oauth/google/callback")
      val ps = sessionOf(result)
      location must contain(s"state=${ps.get(OAuthController.StateKey).get}")
      Seq(OAuthController.Provider, OAuthController.StateKey, OAuthController.Verifier, OAuthController.NonceKey,
        OAuthController.StartedAt).map(ps.get(_).isDefined).toSet === Set(true)
      ps.get(OAuthController.Mode) === Some(OAuthController.LoginMode)
      header(CACHE_CONTROL, result) === Some("no-store")
    }

    "not offer a provider on a host not configured for it, nor an unknown provider" in testDbApp { implicit app =>
      status(controller.login("google")(get("/oauth/google/login", host = Other))) === NOT_FOUND
      status(controller.login("github")(get("/oauth/github/login"))) === NOT_FOUND
    }

    "keep only a local path to come back to (Secured.safeLocalPath)" in testDbApp { implicit app =>
      def kept(returnTo: String) =
        sessionOf(controller.login("google", Some(returnTo))(get("/oauth/google/login"))).get(OAuthController.ReturnTo)

      kept("/round/stat?x=1") === Some("/round/stat?x=1")
      forall(Seq("//evil.example/", "https://evil.example/", "/\\evil.example", "javascript:alert(1)")) { r =>
        kept(r) aka r must beNone
      }
    }
  }

  "callback [J-04]" should {
    "sign in the account with the verified email, as a password sign-in does (S3)" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val alice = verified(Unique.email("alice"))
      google.profile = googleProfile(subj("g-1"), alice.email)

      val result = signIn("google", good)

      // to the start page by a redirect, as a password sign-in (never a page in answer to the
      // sign-in), which goes on to the user's page
      status(result) === SEE_OTHER
      redirectLocation(result) === Some(routes.LoginController.index.url)
      val ps = sessionOf(result)
      redirectLocation(route(app, FakeRequest(GET, "/").withSession(ps.data.toSeq: _*)).get) ===
        Some(routes.RoundController.currentRoundStat().url)
      ps.get(Secured.UserName) === Some(alice.email)
      ps.get(Secured.AccountId) === Some(alice.getId.toString)
      ps.get(Secured.AuthVersion) === Some(alice.authVersion.toString)
      ps.get(SessionLifetime.IssuedAt) must beSome
      ps.get(SessionLifetime.Keep) === Some("1")
      ps.get(Secured.CurrentContestId) === Some(contest.getId.toString)
      OAuthController.FlowKeys.flatMap(ps.get) must beEmpty
      header("Referrer-Policy", result) === Some("no-referrer")
      UserIdentityJdbc.find("google", subj("g-1")).map(_.userId) === Some(alice.getId)
      actsAs(ps) === Some(alice.getId)
    }

    "come back to a local returnTo, never to another site" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val alice = verified(Unique.email("alice"))
      google.profile = googleProfile(subj("g-1"), alice.email)

      redirectLocation(signIn("google", good, returnTo = Some("/round/stat"))) === Some("/round/stat")
      forall(Seq("//evil.example/", "https://evil.example/x")) { r =>
        (redirectLocation(signIn("google", good, returnTo = Some(r))) aka r) must_==
          Some(routes.LoginController.index.url)
      }
      // a forged flow key in the session is checked again
      val started = controller.login("google")(get("/oauth/google/login"))
      val forged = sessionOf(started) + (OAuthController.ReturnTo -> "//evil.example/")
      redirectLocation(
        controller.callback("google")(get(s"/oauth/google/callback?${good(forged.data)}", session = forged))) ===
        Some(routes.LoginController.index.url)
    }

    "sign in a wiki-only placeholder by its wiki account, verifying it" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val jane = TestData.createAccount(User("Jane", "", password = None, wikiAccount = Some(wiki("Jane_Doe"))))
      TestData.addMembership(jane.getId, contest.getId, "jury")
      wikimedia.profile = ExternalProfile("wikimedia", subj("777"), username = Some(wiki("Jane Doe")))

      sessionOf(signIn("wikimedia", good)).get(Secured.AccountId) === Some(jane.getId.toString)
      User.findById(jane.getId).get.wikiAccountVerified must beTrue
    }

    "sign an invitee in by the provider-verified address, accepting the live invitation (B3)" in testDbApp {
      implicit app =>
        implicit val contest: ContestJury = newContest()
        val root = verifiedRoot()
        val bob = TestData.createAccount(User("Bob", Unique.email("bob"), password = None))
        TestData.createLink(bob.getId, AccountTokenJdbc.Invitation, bob.email,
          contest.id, Some("organizer"), root.id)
        google.profile = googleProfile(subj("g-5"), bob.email)

        val result = signIn("google", good)

        redirectLocation(result) === Some(routes.LoginController.index.url)
        val reloaded = User.findById(bob.getId).get
        reloaded.emailVerified must beTrue
        sessionOf(result).get(Secured.AuthVersion) === Some(reloaded.authVersion.toString)
        actsAs(sessionOf(result)) === Some(bob.getId)
    }

    "link a root account with a Gmail address on its first sign-in, logging it at WARN (B2)" in testDbApp {
      implicit app =>
        val root = account(Unique.email("root.person", "gmail.com"), None, "jury", verified = true, root = true)
        google.profile = googleProfile(subj("g-root"), root.email)

        val (result, lines) = accountLog(LogCapture.everyThread)(await(signIn("google", good)))

        actsAs(sessionOf(Future.successful(result))) === Some(root.getId)
        UserIdentityJdbc.find("google", subj("g-root")).map(_.userId) === Some(root.getId)
        lines must contain(s"oauth_signin provider=google accountId=${root.getId} root=true")
    }

    "not sign in an uninvited email, and create no account" in testDbApp { implicit app =>
      unaffiliated(Unique.email("alice"))
      val stranger = Unique.email("stranger")
      google.profile = googleProfile(subj("g-2"), stranger)

      val result = signIn("google", good)

      redirectLocation(result) === Some(routes.LoginController.login(None).url)
      flash(result).get(OAuthController.FlashError) === Some("oauth.no.account")
      sessionOf(result).get(Secured.AccountId) must beNone
      sessionOf(result).get(Secured.UserName) must beNone
      OAuthController.FlowKeys.flatMap(sessionOf(result).get) must beEmpty
      // no account at the profile's address: other examples' accounts stay (testing practices §2.1a)
      User.findByEmail(stranger) must beEmpty
      UserIdentityJdbc.find("google", subj("g-2")) must beNone
    }

    "not sign in an uninvited wiki user, and create no account" in testDbApp { implicit app =>
      val strangerEmail = Unique.email("w", "example.org")
      wikimedia.profile =
        ExternalProfile("wikimedia", subj("999"), Some(strangerEmail), emailVerified = true, Some(wiki("Stranger")))

      val result = signIn("wikimedia", good)

      flash(result).get(OAuthController.FlashError) === Some("oauth.no.account")
      sessionOf(result).get(Secured.AccountId) must beNone
      // no account at the profile's address or wiki account: other examples' accounts stay (testing practices §2.1a)
      User.findByEmail(strangerEmail) must beEmpty
      User.findByAccount(wiki("Stranger")) must beEmpty
      UserIdentityJdbc.find("wikimedia", subj("999")) must beNone
    }

    "not sign in to an account with a password and an unverified email (S2)" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val alice = account(Unique.email("alice"), contest.id, "jury", verified = false)
      google.profile = googleProfile(subj("g-1"), alice.email)

      val result = signIn("google", good)

      flash(result).get(OAuthController.FlashError) === Some("oauth.unverified")
      sessionOf(result).get(Secured.AccountId) must beNone
      UserIdentityJdbc.find("google", subj("g-1")) must beNone
    }

    "not sign in by an unverified wiki account" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val jane = verified(Unique.email("jane"), wikiAccount = Some(wiki("Jane Doe")))
      wikimedia.profile = ExternalProfile("wikimedia", subj("777"), username = Some(wiki("Jane Doe")))

      flash(signIn("wikimedia", good)).get(OAuthController.FlashError) === Some("oauth.unverified")
      UserIdentityJdbc.find("wikimedia", subj("777")) must beNone
    }

    "not sign in with another sign-in's state" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val alice = verified(Unique.email("alice"))
      google.profile = googleProfile(subj("g-1"), alice.email)
      val exchanges = google.exchanges

      val result = signIn("google", _ => "code=good-code&state=forged")

      flash(result).get(OAuthController.FlashError) === Some("oauth.failed")
      sessionOf(result).get(Secured.AccountId) must beNone
      UserIdentityJdbc.find("google", subj("g-1")) must beNone
      // the code was never traded
      google.exchanges === exchanges
    }

    "not sign in without a sign-in in progress (a callback replayed in another browser)" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val alice = verified(Unique.email("alice"))
      google.profile = googleProfile(subj("g-1"), alice.email)

      val result = controller.callback("google")(get("/oauth/google/callback?code=good-code&state=x"))

      flash(result).get(OAuthController.FlashError) === Some("oauth.failed")
      sessionOf(result).get(Secured.AccountId) must beNone
    }

    "not sign in a sign-in that took too long" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val alice = verified(Unique.email("alice"))
      google.profile = googleProfile(subj("g-1"), alice.email)
      val started = controller.login("google")(get("/oauth/google/login"))
      val old = sessionOf(started) + (OAuthController.StartedAt -> (System.currentTimeMillis - 3600000).toString)

      val result = controller.callback("google")(get(s"/oauth/google/callback?${good(old.data)}", session = old))

      flash(result).get(OAuthController.FlashError) === Some("oauth.failed")
      sessionOf(result).get(Secured.AccountId) must beNone
    }

    "not sign in with another provider's sign-in" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val alice = verified(Unique.email("alice"))
      val started = controller.login("wikimedia")(get("/oauth/wikimedia/login"))
      val ps = sessionOf(started)

      val result = controller.callback("google")(get(s"/oauth/google/callback?${good(ps.data)}", session = ps))

      flash(result).get(OAuthController.FlashError) === Some("oauth.failed")
      sessionOf(result).get(Secured.AccountId) must beNone
    }

    "tell a cancelled sign-in" in testDbApp { implicit app =>
      val result = signIn("google", flow => s"error=access_denied&state=${flow(OAuthController.StateKey)}")

      flash(result).get(OAuthController.FlashError) === Some("oauth.cancelled")
    }

    "tell a failed token exchange" in testDbApp { implicit app =>
      val result = signIn("google", flow => s"code=bad-code&state=${flow(OAuthController.StateKey)}")

      flash(result).get(OAuthController.FlashError) === Some("oauth.failed")
    }

    "tell any other failure, not show an error page with the code" in testDbApp { implicit app =>
      val result = signIn("google", flow => s"code=boom-code&state=${flow(OAuthController.StateKey)}")

      status(result) === SEE_OTHER
      redirectLocation(result) === Some(routes.LoginController.login(None).url)
      flash(result).get(OAuthController.FlashError) === Some("oauth.failed")
      OAuthController.FlowKeys.flatMap(sessionOf(result).get) must beEmpty
    }

    "refuse a callback when every turn to exchange is taken" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val alice = verified(Unique.email("alice"))
      google.profile = googleProfile(subj("g-1"), alice.email)
      val busy = controllerWith(new OAuthProviders(Seq(google, wikimedia), 0))
      val started = busy.login("google")(get("/oauth/google/login"))
      val ps = sessionOf(started)

      val result = busy.callback("google")(get(s"/oauth/google/callback?${good(ps.data)}", session = ps))

      flash(result).get(OAuthController.FlashError) === Some("oauth.busy")
      sessionOf(result).get(Secured.AccountId) must beNone
    }

    "not sign in to a deleted account" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val gone = verified(Unique.email("gone"))
      UserIdentityJdbc.create(UserIdentity("google", subj("g-1"), gone.getId))
      sql"UPDATE users SET deleted_at = NOW() WHERE id = ${gone.getId}".update.apply()
      google.profile = googleProfile(subj("g-1"), gone.email)

      val result = signIn("google", good)

      flash(result).get(OAuthController.FlashError) === Some("oauth.no.account")
      sessionOf(result).get(Secured.AccountId) must beNone
    }

    "give a deactivated member no more than a password sign-in does: the denial page" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      // deactivated in the contest: the edit form's "no" role (an inactive membership)
      val juror = verified(Unique.email("juror"), role = User.NO_ROLE)
      google.profile = googleProfile(subj("g-1"), juror.email)

      val result = signIn("google", good)

      // the start page the sign-in redirects to
      status(route(app, FakeRequest(GET, "/").withSession(sessionOf(result).data.toSeq: _*)).get) === FORBIDDEN
      val user = Secured.sessionUserOf(FakeRequest().withSession(sessionOf(result).data.toSeq: _*))
      user.exists(_.hasAnyRole(Secured.ViewerRoles)) must beFalse
    }

    "make a session that an auth version bump ends (sign out everywhere, a password change)" in testDbApp {
      implicit app =>
        implicit val contest: ContestJury = newContest()
        val alice = verified(Unique.email("alice"))
        google.profile = googleProfile(subj("g-1"), alice.email)
        val ps = sessionOf(signIn("google", good))
        actsAs(ps) === Some(alice.getId)

        DB.localTx(implicit s => User.endSessionsIn(alice.getId))

        actsAs(ps) must beNone
        // signing in again with Google gives a session of the new version
        actsAs(sessionOf(signIn("google", good))) === Some(alice.getId)
    }

    "refuse an account whose only login name another account has too" in testDbApp { implicit app =>
      // a session is read by its name (User.byUserName): a shared wiki account names no one
      TestData.createAccount(
        User("other", Unique.email("other"), password = Some("hash"), wikiAccount = Some(wiki("Twin"))))
      val twin = TestData.createAccount(User("twin", "", password = None, wikiAccount = Some(wiki("Twin"))))
      UserIdentityJdbc.create(UserIdentity("wikimedia", subj("777"), twin.getId))
      wikimedia.profile = ExternalProfile("wikimedia", subj("777"), username = Some(wiki("Twin")))

      val result = signIn("wikimedia", good)

      flash(result).get(OAuthController.FlashError) === Some("oauth.ambiguous")
      sessionOf(result).get(Secured.AccountId) must beNone
    }
  }

  "link [J-32]" should {
    "link the account signed in with to the signed-in user's own" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val alice = verified(Unique.email("alice"))
      google.profile = googleProfile(subj("g-9"), Unique.email("alice.personal", "gmail.com"))

      val started = linkStart("google", alice)
      status(started) === SEE_OTHER
      val ps = sessionOf(started)
      ps.get(OAuthController.LinkUser) === Some(alice.getId.toString)

      val result = controller.callback("google")(get(s"/oauth/google/callback?${good(ps.data)}", session = ps))

      status(result) === SEE_OTHER
      redirectLocation(result) === Some(routes.UserController.editUser(alice.getId).url)
      flash(result).get(OAuthController.FlashSuccess) === Some("oauth.linked")
      actsAs(sessionOf(result)) === Some(alice.getId)
      OAuthController.FlowKeys.flatMap(sessionOf(result).get) must beEmpty
      UserIdentityJdbc.find("google", subj("g-9")).map(_.userId) === Some(alice.getId)

      // and then signs in to it, its email being another
      actsAs(sessionOf(signIn("google", good))) === Some(alice.getId)
    }

    "not link for a session whose user changed meanwhile" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val alice = verified(Unique.email("alice"))
      val bob = verified(Unique.email("bob"))
      google.profile = googleProfile(subj("g-9"), Unique.email("x", "gmail.com"))
      val started = linkStart("google", alice)
      val ps = Session(sessionOf(started).data ++ signedInAs(bob).data)

      val result = controller.callback("google")(get(s"/oauth/google/callback?${good(ps.data)}", session = ps))

      flash(result).get(OAuthController.FlashError) === Some("oauth.failed")
      UserIdentityJdbc.find("google", subj("g-9")) must beNone
    }

    "not link once the session was ended meanwhile (an auth version bump)" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val alice = verified(Unique.email("alice"))
      google.profile = googleProfile(subj("g-9"), Unique.email("x", "gmail.com"))
      val started = linkStart("google", alice)
      val ps = sessionOf(started)
      DB.localTx(implicit s => User.endSessionsIn(alice.getId))

      val result = controller.callback("google")(get(s"/oauth/google/callback?${good(ps.data)}", session = ps))

      flash(result).get(OAuthController.FlashError) === Some("oauth.failed")
      UserIdentityJdbc.find("google", subj("g-9")) must beNone
    }

    "not link an identity linked to another user" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val alice = verified(Unique.email("alice"))
      val bob = verified(Unique.email("bob"))
      UserIdentityJdbc.create(UserIdentity("google", subj("g-9"), bob.getId))
      google.profile = googleProfile(subj("g-9"), Unique.email("x", "gmail.com"))
      val started = linkStart("google", alice)
      val ps = sessionOf(started)

      val result = controller.callback("google")(get(s"/oauth/google/callback?${good(ps.data)}", session = ps))

      flash(result).get(OAuthController.FlashError) === Some("oauth.linked.other")
      redirectLocation(result) === Some(routes.UserController.editUser(alice.getId).url)
      UserIdentityJdbc.find("google", subj("g-9")).map(_.userId) === Some(bob.getId)
    }

    "ask before setting an empty own wiki account from a Wikimedia link, then set it, verified (B4)" in testDbApp {
      implicit app =>
        implicit val contest: ContestJury = newContest()
        val alice = verified(Unique.email("alice"))
        val other = signedInAs(alice)
        wikimedia.profile = ExternalProfile("wikimedia", subj("42"), username = Some(wiki("Alice_W")))

        val result = linkWith("wikimedia", alice)

        // linked, but the name is not set by the link: a page asks
        redirectLocation(result) === Some(routes.OAuthController.wikiAccountPage(subj("42")).url)
        User.findById(alice.getId).flatMap(_.wikiAccount) must beNone
        val here = sessionOf(result)
        val page =
          call(controller.wikiAccountPage(subj("42")),
            get(s"/oauth/wiki-account?subject=${subj("42")}", session = here).withCSRFToken)
        status(page) === OK
        contentAsString(page) must contain(wiki("Alice W"))

        // the POST names the identity only; a name in the form is ignored
        val set = call(controller.setWikiAccount(),
          FakeRequest(POST, "/oauth/wiki-account")
            .withSession(here.data.toSeq: _*).withFormUrlEncodedBody("subject" -> subj("42"),
              "wikiAccount" -> "Someone Else"))
        flash(set).get(OAuthController.FlashSuccess) === Some("oauth.linked.wiki.set")
        val reloaded = User.findById(alice.getId).get
        reloaded.wikiAccount === Some(wiki("Alice W"))
        reloaded.wikiAccountVerified must beTrue
        // this browser stays signed in with the new version; the other session ends
        actsAs(Session(here.data ++ sessionOf(set).data)) === Some(alice.getId)
        actsAs(other) must beNone
    }

    "not offer another name than an organizer-set wiki account; verify the same one (B4)" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val alice = verified(Unique.email("alice"), wikiAccount = Some(wiki("Alice Admin Set")))
      wikimedia.profile = ExternalProfile("wikimedia", subj("42"), username = Some(wiki("Alice W")))

      flash(linkWith("wikimedia", alice)).get(OAuthController.FlashSuccess) === Some("oauth.linked.wiki.other")
      User.findById(alice.getId).flatMap(_.wikiAccount) === Some(wiki("Alice Admin Set"))
      // nor through the page or its POST
      val here = signedInAs(alice)
      flash(
        call(controller.wikiAccountPage(subj("42")), get(s"/oauth/wiki-account?subject=${subj("42")}", session = here)))
        .get(OAuthController.FlashError) === Some("oauth.wiki.ask.organizer")
      flash(call(controller.setWikiAccount(),
        FakeRequest(POST, "/oauth/wiki-account").withSession(here.data.toSeq: _*)
          .withFormUrlEncodedBody("subject" -> subj("42"))))
        .get(OAuthController.FlashError) === Some("oauth.wiki.ask.organizer")
      User.findById(alice.getId).flatMap(_.wikiAccount) === Some(wiki("Alice Admin Set"))

      val bob = verified(Unique.email("bob"), wikiAccount = Some(wiki("Bob W")))
      wikimedia.profile = ExternalProfile("wikimedia", subj("43"), username = Some(wiki("Bob_W")))
      flash(linkWith("wikimedia", bob)).get(OAuthController.FlashSuccess) === Some("oauth.linked")
      User.findById(bob.getId).get.wikiAccountVerified must beTrue
    }

    "not set a wiki account another account has, nor another user's identity's name" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val alice = verified(Unique.email("alice"))
      val bob = verified(Unique.email("bob"), wikiAccount = Some(wiki("Alice W")))
      wikimedia.profile = ExternalProfile("wikimedia", subj("42"), username = Some(wiki("Alice W")))
      val here = sessionOf(linkWith("wikimedia", alice))
      UserIdentityJdbc.create(UserIdentity("wikimedia", subj("77"), bob.getId, username = Some(wiki("Bob Other"))))

      val set = call(controller.setWikiAccount(),
        FakeRequest(POST, "/oauth/wiki-account")
          .withSession(here.data.toSeq: _*).withFormUrlEncodedBody("subject" -> subj("42")))
      flash(set).get(OAuthController.FlashError) === Some("oauth.linked.wiki.taken")
      val others = call(controller.setWikiAccount(),
        FakeRequest(POST, "/oauth/wiki-account")
          .withSession(here.data.toSeq: _*).withFormUrlEncodedBody("subject" -> subj("77")))
      flash(others).get(OAuthController.FlashError) === Some("oauth.failed")
      User.findById(alice.getId).flatMap(_.wikiAccount) must beNone
    }

    "start only from the own profile: its nonce, and not another site's request (M3)" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val alice = verified(Unique.email("alice"))
      val ps = Session(signedInAs(alice).data + (OAuthController.LinkNonceKey -> "profile-nonce"))

      def started(n: Option[String], site: Option[String]) = {
        val request = get("/oauth/google/link", session = ps)
        call(controller.link("google", n), site.fold(request)(v => request.withHeaders("Sec-Fetch-Site" -> v)))
      }
      redirectLocation(started(None, None)) === Some(routes.UserController.editUser(alice.getId).url)
      redirectLocation(started(Some("guessed"), None)) === Some(routes.UserController.editUser(alice.getId).url)
      redirectLocation(started(Some("profile-nonce"), Some("cross-site"))) === Some(
        routes.UserController.editUser(alice.getId).url)
      redirectLocation(started(Some("profile-nonce"), Some("same-origin"))).get must startWith("https://google.example/")
    }

    "refuse a link while the account has a password and an unverified email (B1)" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val claimed = account(Unique.email("claimed"), contest.id, "jury", verified = false)
      google.profile = googleProfile(subj("g-9"), Unique.email("attacker", "gmail.com"))

      flash(linkStart("google", claimed)).get(OAuthController.FlashError) === Some("oauth.link.unverified")
      UserIdentityJdbc.find("google", subj("g-9")) must beNone
    }

    "let root link from its profile, then sign in through that identity (B2)" in testDbApp { implicit app =>
      val root = verifiedRoot()
      google.profile = googleProfile(subj("g-root"), Unique.email("root.personal", "gmail.com"))

      flash(linkWith("google", root)).get(OAuthController.FlashSuccess) === Some("oauth.linked")
      UserIdentityJdbc.find("google", subj("g-root")).map(_.userId) === Some(root.getId)
      actsAs(sessionOf(signIn("google", good))) === Some(root.getId)
    }

    "need a signed-in user" in testDbApp { implicit app =>
      val result = call(controller.link("google"), get("/oauth/google/link"))
      status(result) === SEE_OTHER
      redirectLocation(result).get must startWith(routes.LoginController.login(None).url)
    }
  }

  "unlink [J-32]" should {
    "unlink only the user's own identity" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val alice = verified(Unique.email("alice"))
      val bob = verified(Unique.email("bob"))
      UserIdentityJdbc.create(UserIdentity("google", subj("a-1"), alice.getId))
      UserIdentityJdbc.create(UserIdentity("google", subj("b-1"), bob.getId))

      def unlink(subject: String) =
        call(
          controller.unlink("google"),
          FakeRequest(POST, "/oauth/google/unlink")
            .withSession(signedInAs(alice).data.toSeq: _*)
            .withFormUrlEncodedBody("subject" -> subject)
        )

      flash(unlink(subj("b-1"))).get(OAuthController.FlashError) === Some("oauth.failed")
      UserIdentityJdbc.find("google", subj("b-1")) must beSome

      val other = signedInAs(User.findById(alice.getId).get)
      val done = unlink(subj("a-1"))
      flash(done).get(OAuthController.FlashSuccess) === Some("oauth.unlinked")
      UserIdentityJdbc.find("google", subj("a-1")) must beNone
      // every other session ends (B5); this browser keeps the new version
      actsAs(other) must beNone
      actsAs(Session(signedInAs(alice).data ++ sessionOf(done).data)) === Some(alice.getId)
    }

    "take the account's row before its identity: it waits for a chooser's link holding no identity's lock" in
      testDbApp { implicit app =>
        implicit val contest: ContestJury = newContest()
        val alice = verified(Unique.email("alice"))
        UserIdentityJdbc.create(UserIdentity("google", subj("a-1"), alice.getId))

        val holder = new AccountRowHolder(alice.getId)
        holder.hold()
        val (waited, identitiesFree, done) = againstHeldRow(alice.getId, holder)(
          call(controller.unlink("google"),
            FakeRequest(POST, "/oauth/google/unlink").withSession(signedInAs(alice).data.toSeq: _*)
              .withFormUrlEncodedBody("subject" -> subj("a-1")))
        )

        (waited === "LOCK WAIT") and (identitiesFree must beTrue) and
          (flash(done).get(OAuthController.FlashSuccess) === Some("oauth.unlinked")) and
          (UserIdentityJdbc.find("google", subj("a-1")) must beNone)
      }
  }

  "an unlinked identity [J-04]" should {
    "not be linked again by a first sign-in's email, only from the profile (F2)" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val alice = verified(Unique.email("alice"))
      google.profile = googleProfile(subj("g-1"), alice.email)
      actsAs(sessionOf(signIn("google", good))) === Some(alice.getId)

      val unlinked = call(controller.unlink("google"),
        FakeRequest(POST, "/oauth/google/unlink")
          .withSession(signedInAs(alice).data.toSeq: _*).withFormUrlEncodedBody("subject" -> subj("g-1")))
      flash(unlinked).get(OAuthController.FlashSuccess) === Some("oauth.unlinked")

      // whoever holds that Google account (a compromised one, say) can't sign back in by the email
      val again = signIn("google", good)
      flash(again).get(OAuthController.FlashError) === Some("oauth.unlinked.before")
      sessionOf(again).get(Secured.AccountId) must beNone
      UserIdentityJdbc.find("google", subj("g-1")) must beNone

      // its holder links it again from the profile; then it signs in
      val reloaded = User.findById(alice.getId).get
      flash(linkWith("google", reloaded)).get(OAuthController.FlashSuccess) === Some("oauth.linked")
      actsAs(sessionOf(signIn("google", good))) === Some(alice.getId)
    }
  }

  "the login page [J-04]" should {
    "offer the providers configured for the host, keeping returnTo" in testDbApp { implicit app =>
      unaffiliated(Unique.email("alice"))

      val here = contentAsString(loginPageController.login(Some("/round/stat"))(get("/auth").withCSRFToken))
      here must contain("""id="oauth-wikimedia"""")
      here must contain("""id="oauth-google"""")
      here must contain("/oauth/google/login?returnTo=%2Fround%2Fstat")

      val elsewhere = contentAsString(loginPageController.login(None)(get("/auth", host = Other).withCSRFToken))
      elsewhere must not(contain("oauth-google"))
      elsewhere must not(contain("oauth-wikimedia"))
    }

    "show why a sign-in failed, by message key only" in testDbApp { implicit app =>
      unaffiliated(Unique.email("alice"))

      val page = loginPageController.login(None)(
        get("/auth").withFlash(OAuthController.FlashError -> "oauth.no.account").withCSRFToken)
      contentAsString(page) must contain("No jury account matches this account")

      val forged = loginPageController.login(None)(
        get("/auth").withFlash(OAuthController.FlashError -> "<b>text</b>").withCSRFToken)
      contentAsString(forged) must not(contain("oauth-error"))
    }
  }

  "the own profile [J-32]" should {
    "show the linked accounts and the providers to link" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val alice = verified(Unique.email("alice"))
      val gmail = Unique.email("alice", "gmail.com")
      UserIdentityJdbc.create(UserIdentity("google", subj("g-1"), alice.getId, email = Some(gmail)))

      val page = contentAsString(call(profileController.editUser(alice.getId),
        get(s"/users/edit/${alice.getId}", session = signedInAs(alice)).withCSRFToken))

      page must contain("linked-accounts")
      page must contain(gmail)
      page must contain("/oauth/wikimedia/link")
      page must contain("/oauth/google/unlink")
    }

    "keep the linked accounts on a refused save (the original's review fix), the own wiki account read-only" in
      testDbApp { implicit app =>
        implicit val contest: ContestJury = newContest()
        val alice = verified(Unique.email("alice"))
        UserIdentityJdbc.create(
          UserIdentity("google", subj("g-1"), alice.getId, email = Some(Unique.email("alice", "gmail.com"))))

        val result = call(profileController.saveUser(),
          FakeRequest(POST, "/users/save").withHeaders(HOST -> Host).withSession(signedInAs(alice).data.toSeq: _*)
            .withFormUrlEncodedBody("id" -> alice.getId.toString, "fullname" -> alice.fullname, "email" -> alice.email,
              "wikiAccount" -> "Someone Else").withCSRFToken)

        status(result) === BAD_REQUEST
        contentAsString(result) must contain("linked-accounts")
        User.findById(alice.getId).flatMap(_.wikiAccount) must beNone
      }

    "unlink every identity of an invitee whose email an admin changes" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val admin = verified(Unique.email("admin"), role = "admin")
      val invitee = TestData.createAccount(User("Ivy", Unique.email("typo"), password = None))
      val fixed = Unique.email("ivy")
      TestData.addMembership(invitee.getId, contest.getId, "jury")
      UserIdentityJdbc.create(UserIdentity("google", subj("g-typo"), invitee.getId))

      val result = call(profileController.saveUser(),
        FakeRequest(POST, "/users/save").withSession(
          signedInAs(admin).data.toSeq :+ (Secured.CurrentContestId -> contest.getId.toString): _*)
          .withFormUrlEncodedBody("id" -> invitee.getId.toString, "fullname" -> invitee.fullname,
            "email" -> fixed, "wikiAccount" -> "", "roles" -> "jury", "contest" -> contest.getId.toString)
          .withCSRFToken)

      status(result) === SEE_OTHER
      User.findById(invitee.getId).map(_.email) === Some(fixed)
      UserIdentityJdbc.findByUser(invitee.getId) must beEmpty
    }

    "unlink every identity when an invitation or a password link is accepted (B1)" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val root = verifiedRoot()
      val claimed = account(Unique.email("victim"), contest.id, "jury", verified = false)
      // a pre-S2 pre-claimer's Google account
      UserIdentityJdbc.create(UserIdentity("google", subj("g-attacker"), claimed.getId))
      val (_, token) = TestData.createLink(claimed.getId, AccountTokenJdbc.Invitation,
        claimed.email, contest.id, Some("jury"), root.id)

      AccountTokenService.acceptPasswordLink(token, hash("victims-password")).isRight must beTrue

      UserIdentityJdbc.findByUser(claimed.getId) must beEmpty
      google.profile = googleProfile(subj("g-attacker"), Unique.email("attacker", "gmail.com"))
      sessionOf(signIn("google", good)).get(Secured.AccountId) must beNone
    }

    "unlink every identity when root sends a password link (B1)" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val root = verifiedRoot()
      val alice = verified(Unique.email("alice"))
      UserIdentityJdbc.create(UserIdentity("google", subj("g-1"), alice.getId))

      val result = call(profileController.resetPassword(alice.getId),
        FakeRequest(POST, s"/users/${alice.getId}/password").withSession(signedInAs(root).data.toSeq: _*).withCSRFToken)

      status(result) === SEE_OTHER
      UserIdentityJdbc.findByUser(alice.getId) must beEmpty
    }

    "end the account's sessions with the identities root's password link unlinks" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val root = verifiedRoot()
      val alice = verified(Unique.email("alice"))
      UserIdentityJdbc.create(UserIdentity("google", subj("g-1"), alice.getId))
      val before = User.findById(alice.getId).get.authVersion

      val result = call(profileController.resetPassword(alice.getId),
        FakeRequest(POST, s"/users/${alice.getId}/password").withSession(signedInAs(root).data.toSeq: _*).withCSRFToken)

      status(result) === SEE_OTHER
      UserIdentityJdbc.findByUser(alice.getId) must beEmpty
      User.findById(alice.getId).get.authVersion !== before
    }

    "take the account's row before its identities: the unlink waits for a chooser's link holding no identity's lock" in
      testDbApp { implicit app =>
        implicit val contest: ContestJury = newContest()
        val root = verifiedRoot()
        val alice = verified(Unique.email("alice"))
        UserIdentityJdbc.create(UserIdentity("google", subj("g-1"), alice.getId))

        // held once the link is mailed and recorded (its token's and its log row's writes, which read the account's row
        // in share mode, come before): the unlink comes after
        val holder = new AccountRowHolder(alice.getId)
        val users = new UserService(new RecordingMail, app.configuration, tx = PoolTxRunner) {
          override protected def mailInBackground(send: => Unit): Unit = send
          override def sendPasswordLink(root: User, account: User)(implicit messages: Messages,
              linkHost: LinkHost): Boolean = {
            val sent = super.sendPasswordLink(root, account)
            holder.hold()
            sent
          }
        }
        val resetting = new UserController(app.injector.instanceOf[ControllerComponents], users,
          app.injector.instanceOf[BlockingExecutionContext], ThemeCookies.default, settings, tx = PoolTxRunner)
        val (waited, identitiesFree, done) = againstHeldRow(alice.getId, holder)(
          call(resetting.resetPassword(alice.getId),
            FakeRequest(POST, s"/users/${alice.getId}/password").withSession(signedInAs(root).data.toSeq: _*)
              .withCSRFToken)
        )

        (waited === "LOCK WAIT") and (identitiesFree must beTrue) and (status(done) === SEE_OTHER) and
          (UserIdentityJdbc.findByUser(alice.getId) must beEmpty)
      }

    "keep the only sign-in of an account without an email, which no link can reach" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val root = verifiedRoot()
      val alice = verified(Unique.email("alice"))
      UserIdentityJdbc.create(UserIdentity("wikimedia", subj("777"), alice.getId, username = Some(wiki("Alice"))))
      sql"UPDATE users SET email = '', password = NULL WHERE id = ${alice.getId}".update.apply()
      val before = User.findById(alice.getId).get.authVersion

      val result = call(profileController.resetPassword(alice.getId),
        FakeRequest(POST, s"/users/${alice.getId}/password").withSession(signedInAs(root).data.toSeq: _*).withCSRFToken)

      status(result) === SEE_OTHER
      UserIdentityJdbc.find("wikimedia", subj("777")).map(_.userId) must beSome(alice.getId)
      User.findById(alice.getId).get.authVersion === before
    }

    "unlink a Wikimedia account when an admin changes the wiki account" in testDbApp { implicit app =>
      implicit val contest: ContestJury = newContest()
      val admin = verified(Unique.email("admin"), role = "admin")
      val jane = verifyWiki(verified(Unique.email("jane"), role = "jury", wikiAccount = Some(wiki("Jane Doe"))))
      UserIdentityJdbc.create(UserIdentity("wikimedia", subj("777"), jane.getId, username = Some(wiki("Jane Doe"))))
      UserIdentityJdbc.create(UserIdentity("google", subj("g-1"), jane.getId))

      val result = call(profileController.saveUser(),
        FakeRequest(POST, "/users/save").withSession(
          signedInAs(admin).data.toSeq :+ (Secured.CurrentContestId -> contest.getId.toString): _*)
          .withFormUrlEncodedBody("id" -> jane.getId.toString, "fullname" -> jane.fullname, "email" -> jane.email,
            "wikiAccount" -> wiki("Jane Roe"), "roles" -> "jury", "contest" -> contest.getId.toString).withCSRFToken)

      status(result) === SEE_OTHER
      User.findById(jane.getId).flatMap(_.wikiAccount) === Some(wiki("Jane Roe"))
      UserIdentityJdbc.find("wikimedia", subj("777")) must beNone
      UserIdentityJdbc.find("google", subj("g-1")) must beSome
    }
  }
}
