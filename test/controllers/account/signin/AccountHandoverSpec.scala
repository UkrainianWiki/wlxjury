package controllers
package account.signin

import db.scalikejdbc._
import modules.BlockingExecutionContext
import play.api.Application
import play.api.mvc._
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc._
import services.UserService
import services.oauth.{ExternalProfile, OAuthProviders}
import testkit.Fixtures.verifiedRoot
import testkit.{AppDbSpec, RecordingMail, SerialGroup, TestData, Unique}

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/** An account handed over while a request of its former holder is under way, its session or password checked already:
  * the request writes nothing to the account and gets no session of it (secure-coding §15). The handover commits
  * between the request's check and its write: the request waits for the account's row, held by the handover's
  * transaction, or a step of its own (a transaction it starts, a mail it sends) runs the handover first.
  */
class AccountHandoverSpec extends AppDbSpec with Results with FakeOAuth with SerialGroup {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root and runs its work on threads of its own"

  /** The new holder's password, as stored. */
  private val NewHash = "new-holders-hash"

  /** The account's writes of a handover: a new password, its sessions ended and, with `unlink`, its identities
    * unlinked (a session ended by root, say, leaves them).
    */
  private def handOver(u: User, unlink: Boolean = true)(implicit s: DBSession): Unit = {
    sql"UPDATE users SET password = $NewHash, auth_version = ${User.BumpAuthVersion} WHERE id = ${u.getId}".update()
    if (unlink) UserIdentityJdbc.deleteByUser(u.getId): Unit
  }

  /** `request` while a transaction hands `u` over, committed once the request waits for the account's row: whether it
    * waited ("LOCK WAIT"), and its result.
    */
  private def during(u: User, unlink: Boolean = true)(request: => Future[Result]): (String, Future[Result]) = {
    val pool = Executors.newFixedThreadPool(1)
    val (held, go) = (new CountDownLatch(1), new CountDownLatch(1))
    val handover = Future(DB.localTx { implicit s =>
      User.lockRow(u.getId)
      handOver(u, unlink)
      held.countDown()
      go.await(30, TimeUnit.SECONDS): Unit
    })(ExecutionContext.fromExecutor(pool))
    try {
      held.await(30, TimeUnit.SECONDS) must beTrue
      val waiter = Future(request)(ExecutionContext.global).flatten
      val waited = LockWaits.lockWait(waiter)
      go.countDown()
      Await.result(handover, 30.seconds)
      Await.ready(waiter, 30.seconds)
      (waited, waiter)
    } finally {
      go.countDown()
      pool.shutdownNow(): Unit
    }
  }

  /** A runner whose transactions `handover` commits before, the first `localTx` or the first quiet one. */
  private final class HandedOverFirst(handover: () => Unit, quietly: Boolean) extends PoolTxRunner {
    override def localTx[A](f: DBSession => A): A = {
      if (!quietly) handover()
      super.localTx(f)
    }
    override val quiet: QuietTxRunner = new QuietTxRunner {
      override def localTx[A](f: QuietSession => A): A = {
        if (quietly) handover()
        PoolTxRunner.quiet.localTx(f)
      }
      override def autoCommit[A](f: QuietSession => A): A = PoolTxRunner.quiet.autoCommit(f)
    }
  }

  private def holder(name: String, wikiAccount: Option[String] = None): User =
    account(Unique.email(name), newContest().id, "jury", password = Some("old-password"), verified = true,
      wikiAccount = wikiAccount)

  private def stored(u: User): User = User.findById(u.getId).get

  private def profiles(users: UserService, tx: TxRunner = PoolTxRunner)(implicit app: Application) =
    new UserController(app.injector.instanceOf[ControllerComponents], users,
      app.injector.instanceOf[BlockingExecutionContext], ThemeCookies.default, settings, tx = tx)

  /** The own profile's form of `u` with `changes`, sent by the session `u` was read with. */
  private def saveOwn(controller: UserController, u: User, changes: (String, String)*)(implicit
      app: Application): Future[Result] =
    call(controller.saveUser(),
      FakeRequest(POST, "/users/save").withSession(signedInAs(u).data.toSeq: _*)
        .withFormUrlEncodedBody((Map("id" -> u.getId.toString, "fullname" -> u.fullname, "email" -> u.email,
          "wikiAccount" -> u.wikiAccount.getOrElse("")) ++ changes).toSeq: _*)
        .withCSRFToken)

  private def post(path: String, u: User, form: (String, String)*) =
    FakeRequest(POST, path).withSession(signedInAs(u).data.toSeq: _*).withFormUrlEncodedBody(form: _*).withCSRFToken

  /** The browser that sent `u`'s request is signed out after `result`, and was sent no version of the account's. */
  private def signedOut(u: User, result: Future[Result]) =
    (sessionOf(result).get(Secured.AuthVersion).filter(_ == stored(u).authVersion.toString) must beNone) and
      (actsAs(Session(signedInAs(u).data ++ sessionOf(result).data)) must beNone)

  "one's own profile saved while the account is handed over [J-32]" should {

    "keep the new holder's password and the other fields" in testDbApp { implicit app =>
      val alice = holder("alice")
      val (waited, result) = during(alice)(saveOwn(profiles(userService(new RecordingMail)), alice,
        "fullname" -> "Former", "password" -> "former-password", "currentPassword" -> "old-password"))

      (status(result) === SEE_OTHER) and (stored(alice).password === Some(NewHash)) and
        (stored(alice).fullname === alice.fullname) and signedOut(alice, result) and (waited === "LOCK WAIT")
    }

    "keep the new holder's password, the handover coming between the save's two transactions" in testDbApp {
      implicit app =>
        val alice = holder("alice")
        val tx = new HandedOverFirst(() => DB.localTx(implicit s => handOver(alice)), quietly = true)
        val result = saveOwn(profiles(userService(new RecordingMail), tx), alice,
          "password" -> "former-password", "currentPassword" -> "old-password")

        (status(result) === SEE_OTHER) and (stored(alice).password === Some(NewHash)) and signedOut(alice, result)
    }

    "make no link to a new address" in testDbApp { implicit app =>
      val alice = holder("alice")
      val mail = new RecordingMail
      val (_, result) = during(alice)(saveOwn(profiles(userService(mail)), alice,
        "email" -> Unique.email("former"), "currentPassword" -> "old-password"))

      (status(result) === SEE_OTHER) and (AccountTokenJdbc.findByUser(alice.getId) must beEmpty) and
        (mail.sent must beEmpty) and signedOut(alice, result)
    }

    "make no link to a new address, the handover coming after the save's first transaction" in testDbApp {
      implicit app =>
        val alice = holder("alice")
        val mail = new RecordingMail
        DB.localTx(implicit s => handOver(alice))
        val requested = userService(mail).requestEmailChange(alice, Unique.email("former"))(messagesOf)

        (requested must beFalse) and (AccountTokenJdbc.findByUser(alice.getId) must beEmpty) and (mail.sent must beEmpty)
    }

    "be saved with a new password and address where nothing else happened" in testDbApp { implicit app =>
      val alice = holder("alice")
      val mail = new RecordingMail
      val address = Unique.email("alice.new")
      val result = saveOwn(profiles(userService(mail)), alice, "fullname" -> "Alice", "email" -> address,
        "password" -> "next-password", "currentPassword" -> "old-password")

      (status(result) === SEE_OTHER) and (stored(alice).fullname === "Alice") and
        (User.login(alice.email, "next-password").flatMap(_.id) === alice.id) and (mail.recipients === Seq(address)) and
        (actsAs(Session(signedInAs(alice).data ++ sessionOf(result).data)) === alice.id)
    }
  }

  "one's own Google and Wikimedia accounts while the account is handed over [J-32]" should {

    "not be linked" in testDbApp { implicit app =>
      val alice = holder("alice", wikiAccount = Some(wiki("Alice W")))
      wikimedia.profile = ExternalProfile(OAuthProviders.Wikimedia, subj("w-1"), username = Some(wiki("Alice W")))
      val nonce = OAuthController.LinkNonceKey -> "profile-nonce"
      val flow = sessionOf(call(controller.link("wikimedia", Some("profile-nonce")),
        get("/oauth/wikimedia/link", session = signedInAs(alice) + nonce)))

      val (waited, result) = during(alice)(call(controller.callback("wikimedia"),
        get(s"/oauth/wikimedia/callback?${good(flow.data)}", session = flow)))

      (flash(result).get(OAuthController.FlashError) === Some("oauth.failed")) and
        (UserIdentityJdbc.findAny("wikimedia", subj("w-1")) must beNone) and
        (stored(alice).wikiAccountVerified must beFalse) and signedOut(alice, result) and (waited === "LOCK WAIT")
    }

    "not be unlinked, nor give the browser the account's new version" in testDbApp { implicit app =>
      val alice = holder("alice")
      UserIdentityJdbc.create(UserIdentity("google", subj("g-1"), alice.getId))

      val (waited, result) = during(alice, unlink = false)(
        call(controller.unlink("google"), post("/oauth/google/unlink", alice, "subject" -> subj("g-1")))
      )

      (flash(result).get(OAuthController.FlashError) === Some("oauth.failed")) and
        (UserIdentityJdbc.find("google", subj("g-1")) must beSome) and signedOut(alice, result) and
        (waited === "LOCK WAIT")
    }

    "not set the wiki account, nor give the browser the account's new version" in testDbApp { implicit app =>
      val alice = holder("alice")
      UserIdentityJdbc.create(
        UserIdentity("wikimedia", subj("w-1"), alice.getId, username = Some(wiki("Alice W"))))

      val (waited, result) = during(alice)(
        call(controller.setWikiAccount(), post("/oauth/wiki-account", alice, "subject" -> subj("w-1")))
      )

      (flash(result).get(OAuthController.FlashError) === Some("oauth.failed")) and
        (stored(alice).wikiAccount must beNone) and signedOut(alice, result) and (waited === "LOCK WAIT")
    }
  }

  "a link accepted with Wikimedia, the account handed over again right after [J-04]" should {
    "not have its wiki account verified by the former acceptance" in testDbApp { implicit app =>
      val juror = TestData.createAccount(User("Ivy", Unique.email("ivy"), wikiAccount = Some(wiki("Ivy W"))))
      val (_, token) = TestData.createLink(juror.getId, AccountTokenJdbc.PasswordReset, juror.email)
      wikimedia.profile = ExternalProfile(OAuthProviders.Wikimedia, subj("w-1"), username = Some(wiki("Ivy W")))
      val tx = new HandedOverFirst(() => DB.localTx(implicit s => handOver(juror)), quietly = false)
      val accepting = new OAuthController(settings, new OAuthProviders(Seq(google, wikimedia)),
        app.injector.instanceOf[BlockingExecutionContext], app.injector.instanceOf[ControllerComponents],
        ThemeCookies.default, tx = tx)
      val page = Session(OAuthController.offer(token, "n1").toMap)
      val flow = sessionOf(call(accepting.accept("wikimedia", Some("n1")), get("/oauth/wikimedia/accept", session = page)))

      val result = call(accepting.callback("wikimedia"),
        get(s"/oauth/wikimedia/callback?${good(flow.data)}", session = flow))

      (status(result) === SEE_OTHER) and (stored(juror).wikiAccountVerified must beFalse) and
        (actsAs(sessionOf(result)) must beNone)
    }
  }

  "root's password link for their own account, their sessions ended while it is mailed" should {
    "give the browser no new version" in testDbApp { implicit app =>
      val root = verifiedRoot()
      UserIdentityJdbc.create(UserIdentity("google", subj("g-1"), root.getId))
      val mail = new RecordingMail {
        override def sendMail(from: User, to: User, subject: String, message: String): Unit = {
          super.sendMail(from, to, subject, message)
          DB.localTx(implicit s => handOver(root, unlink = false))
        }
      }

      val result = call(profiles(userService(mail)).resetPassword(root.getId),
        post(s"/users/${root.getId}/password", root))

      (status(result) === SEE_OTHER) and (mail.sent must haveSize(1)) and signedOut(root, result) and
        (UserIdentityJdbc.find("google", subj("g-1")) must beSome)
    }
  }

  "the chooser's mailed link" should {
    "not be made for an account handed over since it was read" in testDbApp { implicit app =>
      val alice = holder("alice")
      val mail = new RecordingMail
      DB.localTx(implicit s => handOver(alice))
      def send(u: User) = userService(mail).sendChooseLink(u, "Alice", t => s"/oauth/choose/$t")(messagesOf)

      (send(alice) must beFalse) and (AccountTokenJdbc.findByUser(alice.getId) must beEmpty) and
        (mail.sent must beEmpty) and (send(stored(alice)) must beTrue)
    }
  }
}
