package controllers
package account.signin

import db.scalikejdbc.User
import db.scalikejdbc.{AccountTokenJdbc, ContestJuryJdbc, PasswordUse, PoolTxRunner, UserIdentity, UserIdentityJdbc}
import modules.SignInExecutionContext
import org.apache.pekko.stream.Materializer
import org.mockito.{ArgumentMatchersSugar, IdiomaticMockito}
import play.api.Configuration
import play.api.mvc.{ControllerComponents, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test._
import services.AccountTokenService
import services.PasswordHasher
import services.PasswordSignIn
import services.Passwords
import services.oauth.OAuthSettings
import testkit.{AppDbSpec, PasswordSignIns, SerialGroup, TestData, Unique}

import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.Future

/** A sign-in, an invitation's acceptance and the edit form while every turn of the password hasher is taken, or
  * too many sign-ins are in flight: a 503 that changes nothing, and the work that hashes nothing not held up. The
  * turns are the JVM's ([[services.PasswordHasher.default]]).
  */
class PasswordHasherBusySpec extends AppDbSpec with IdiomaticMockito with ArgumentMatchersSugar
    with PasswordStorageRequests with SerialGroup {
  override protected def serialReason: String =
    "takes every turn of the JVM's password hasher on threads of its own: another spec's sign-in beside it would be refused"

  "signing in" should {
    "ask to try again when no turn to check the password comes in time" in {
      testDbApp { implicit app =>
        val user = root()
        withEveryTurnTaken {
          // a deadline already past: as a sign-in that waited its whole maxWait
          val request = FakeRequest(POST, "/auth")
            .withFormUrlEncodedBody("login" -> user.email, "password" -> "strong").withCSRFToken
          val result = Future.successful(loginController.signInResult(System.nanoTime() - 1)(request))
          status(result) === SERVICE_UNAVAILABLE
          contentAsString(result) must contain("Too many sign-ins at once")
          signedIn(result) must beFalse
        }
        signedIn(signIn(user.email, "strong")) must beTrue
      }
    }

    "wait for a turn as well where the account may use no password: refused as a wrong one, at its cost" in {
      testDbApp { implicit app =>
        val contestId = newContest().getId
        val juror = TestData.createAccount(User("Juror", Unique.email("juror"),
          password = Some(PasswordHasher.default.hash("strong"))))
        TestData.addMembership(juror.getId, contestId, "jury")
        ContestJuryJdbc.setPasswordsOn(contestId, on = false)
        withEveryTurnTaken {
          PasswordSignIn.login(juror.email, "strong", PasswordUse.On, PasswordHasher.default,
            System.nanoTime() - 1) must throwA[
            Passwords.Busy]
        }
        PasswordSignIns.login(juror.email, "strong", PasswordUse.On) must beNone
      }
    }
  }

  /** `body` while a thread holds each of the hasher's turns. */
  private def withEveryTurnTaken[A](body: => A): A = {
    val hasher = PasswordHasher.default
    val permits = hasher.settings.maxConcurrent
    val holding = new CountDownLatch(permits)
    val release = new CountDownLatch(1)
    val holders = (1 to permits).map { _ =>
      val t = new Thread(() => hasher.withPermit(hasher.deadline())({ holding.countDown(); release.await() }))
      t.start(); t
    }
    try {
      require(holding.await(10, TimeUnit.SECONDS), "not every turn was taken")
      body
    } finally {
      release.countDown()
      holders.foreach(_.join())
    }
  }

  "with no turn to hash a password, or too many sign-ins in flight" should {
    "an invitation's acceptance get 503 and change nothing" in {
      testDbApp { implicit app =>
        val invitee = TestData.createAccount(User("Late", Unique.email("late")))
        val (_, token) = TestData.createLink(invitee.getId, AccountTokenJdbc.Invitation,
          invitee.email)
        withEveryTurnTaken {
          val request = FakeRequest(POST, "/invitation").withFormUrlEncodedBody(
            "token" -> token, "password" -> "late-password", "repeat.password" -> "late-password"
          ).withCSRFToken
          val result = Future.successful(loginController.acceptInvitationResult(System.nanoTime() - 1)(request))
          status(result) === SERVICE_UNAVAILABLE
          contentAsString(result) must contain("Too many sign-ins at once")
          signedIn(result) must beFalse
        }
        stored(invitee.getId) must beNone
        AccountTokenService.check(token, AccountTokenJdbc.SetsPassword) must beRight
      }
    }

    "a link's page say so without Google and Wikimedia, which its page offers otherwise" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val host = "jury.example.org"
        val offering = new LoginController(userService, app.injector.instanceOf[ControllerComponents],
          app.injector.instanceOf[SignInExecutionContext],
          oauthSettings = new OAuthSettings(Configuration.from(Map(
            "oauth.google.clientId" -> "google-client",
            "oauth.google.clientSecret" -> "google-secret",
            "oauth.google.hosts" -> Seq(host)))),
          passwords = PasswordUse.On, tx = PoolTxRunner, hasher = PasswordHasher.default)
        val invitee = TestData.createAccount(User("Late", Unique.email("late")))
        val (_, token) = TestData.createLink(invitee.getId, AccountTokenJdbc.Invitation, invitee.email)
        val request = FakeRequest(POST, "/invitation").withHeaders(HOST -> host).withFormUrlEncodedBody(
          "token" -> token, "password" -> "late-password", "repeat.password" -> "late-password").withCSRFToken
        contentAsString(offering.invitation(token)(
          FakeRequest(GET, s"/invitation/$token").withHeaders(HOST -> host).withCSRFToken)) must contain(
          "/oauth/google/accept")

        def offersNone(result: Future[Result]) =
          (status(result) === SERVICE_UNAVAILABLE) and
            (contentAsString(result) must contain("Too many sign-ins at once")) and
            (contentAsString(result) must contain("name=\"repeat.password\"")) and
            (contentAsString(result) must not(contain("/oauth/"))) and
            (await(result).newSession must beNone)

        // no turn to hash the password in time
        withEveryTurnTaken(
          offersNone(Future.successful(offering.acceptInvitationResult(System.nanoTime() - 1)(request))))
        // too many in flight
        val hasher = PasswordHasher.default
        val limit = hasher.settings.maxQueued
        (1 to limit).map(_ => hasher.admit()).forall(identity) must beTrue
        try offersNone(call(offering.acceptInvitation(), request))
        finally (1 to limit).foreach(_ => hasher.leave())
      }
    }

    "a link's page say so without a password field while the installation's passwords are off" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val none = new Passwords.Off(maxInFlight = 1)
        val off = new LoginController(userService, app.injector.instanceOf[ControllerComponents],
          app.injector.instanceOf[SignInExecutionContext], passwords = PasswordUse.Off, tx = PoolTxRunner,
          hasher = none)
        val request = FakeRequest(POST, "/invitation").withFormUrlEncodedBody("token" -> "any",
          "password" -> "late-password", "repeat.password" -> "late-password").withCSRFToken
        val hasher = none
        none.admit() must beTrue
        try {
          val result = call(off.acceptInvitation(), request)
          (status(result) === SERVICE_UNAVAILABLE) and
            (contentAsString(result) must contain("Too many sign-ins at once")) and
            (contentAsString(result) must not(contain("type=\"password\""))) and
            // no link was read: nothing is said of the ways it offers
            (contentAsString(result) must not(contain("offers no other way to sign in")))
        } finally none.leave()
      }
    }

    "the application's own sign-in and edit form be held to the same turns" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val user = root()
        val before = stored(user.getId)
        val hasher = PasswordHasher.default
        val limit = hasher.settings.maxQueued
        (1 to limit).map(_ => hasher.admit()).forall(identity) must beTrue
        try {
          val refused = call(app.injector.instanceOf[LoginController].auth(),
            FakeRequest(POST, "/auth").withFormUrlEncodedBody("login" -> user.email, "password" -> "strong")
              .withCSRFToken)
          status(refused) === SERVICE_UNAVAILABLE
        } finally (1 to limit).foreach(_ => hasher.leave())
        val edit = withEveryTurnTaken {
          val r = call(app.injector.instanceOf[UserController].saveUser(),
            as(user)(FakeRequest(POST, "/users/save")).withFormUrlEncodedBody(
              "id" -> user.getId.toString, "fullname" -> "Root", "email" -> user.email, "password" -> "new-password",
              "currentPassword" -> "strong").withCSRFToken)
          status(r) // completes while the turns are taken
          r
        }
        status(edit) === SERVICE_UNAVAILABLE
        stored(user.getId) === before
      }
    }

    "a sign-in past the in-flight limit get 503 at once" in {
      testDbApp { implicit app =>
        val user = root()
        val hasher = PasswordHasher.default
        val limit = hasher.settings.maxQueued
        (1 to limit).map(_ => hasher.admit()).forall(identity) must beTrue
        try {
          val started = System.nanoTime()
          val refused = signIn(user.email, "strong")
          status(refused) === SERVICE_UNAVAILABLE
          header(RETRY_AFTER, refused) === Some("5")
          contentAsString(refused) must contain("Too many sign-ins at once")
          (System.nanoTime() - started) must be_<(1000000000L) // no wait for a turn
        } finally (1 to limit).foreach(_ => hasher.leave())
        signedIn(signIn(user.email, "strong")) must beTrue
      }
    }

    "the edit form change nothing and say so" in {
      testDbApp { implicit app =>
        val user = root()
        val before = stored(user.getId)
        val result = withEveryTurnTaken {
          implicit val mat: Materializer = app.materializer
          val r = call(userController.saveUser(),
            as(user)(FakeRequest(POST, "/users/save")).withFormUrlEncodedBody(
              "id" -> user.getId.toString, "fullname" -> "Renamed", "email" -> user.email, "password" -> "new-password",
              "currentPassword" -> "strong"
            ).withCSRFToken)
          status(r) // completes while the turns are taken
          r
        }
        status(result) === SERVICE_UNAVAILABLE
        contentAsString(result) must contain("The server is busy checking passwords")
        User.findById(user.getId).map(_.fullname) === Some("Root")
        stored(user.getId) === before
      }
    }

    "one's own profile come back as the profile, with its cards, and Retry-After" in {
      testDbApp { implicit app =>
        val user = root()
        UserIdentityJdbc.create(UserIdentity("google", s"busy-subject${Unique.tag()}", user.getId))
        val before = stored(user.getId)
        val result = withEveryTurnTaken {
          val r = saveProfile(user, "new-password")
          status(r) // completes while the turns are taken
          r
        }
        status(result) === SERVICE_UNAVAILABLE
        header(RETRY_AFTER, result) === Some("5")
        val page = contentAsString(result)
        page must contain("The server is busy checking passwords")
        page must contain("""id="api-tokens"""")
        page must contain("""id="linked-accounts"""")
        session(result).get(ApiTokensCard.NonceKey) must beSome
        session(result).get(OAuthController.LinkNonceKey) must beSome
        page must contain("""name="csrfToken"""")
        stored(user.getId) === before
      }
    }

    "another account's password set by root get the edit form, without the own profile's cards" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val admin = root()
        val juror = TestData.createAccount(User("Juror", Unique.email("juror"), roles = Set("jury"),
          password = Some(PasswordHasher.default.hash("juror-password")), contestId = contest.id))
        val before = stored(juror.getId)
        val result = withEveryTurnTaken {
          implicit val mat: Materializer = app.materializer
          val r = call(userController.saveUser(),
            as(admin, contest.id)(FakeRequest(POST, "/users/save")).withFormUrlEncodedBody(
              "id" -> juror.getId.toString, "fullname" -> "Juror", "email" -> juror.email, "roles" -> "jury",
              "contest" -> contest.getId.toString, "password" -> "set-by-root"
            ).withCSRFToken)
          status(r)
          r
        }
        status(result) === SERVICE_UNAVAILABLE
        header(RETRY_AFTER, result) === Some("5")
        val page = contentAsString(result)
        page must contain("The server is busy checking passwords")
        page must not(contain("""id="api-tokens""""))
        page must not(contain("""id="linked-accounts""""))
        stored(juror.getId) === before
      }
    }

    "not hold up an import or root's reset, which hash nothing (S2: invitations and links)" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val contest = newContest()
        val admin = root()
        val juror = TestData.createAccount(User("Juror", Unique.email("juror"), roles = Set("jury"),
          password = Some(PasswordHasher.default.hash("juror-password")), contestId = contest.id))
        val before = stored(juror.getId)
        val emails = Seq.fill(3)(Unique.email("a"))
        val (imported, reset) = withEveryTurnTaken {
          val i = call(userController.importUsers(contest.id),
            as(admin, contest.id)(FakeRequest(POST, s"/admin/importusers?contestId=${contest.getId}"))
              .withFormUrlEncodedBody("userstoimport" -> emails.mkString("\n"),
                "role" -> "jury")
              .withCSRFToken)
          status(i)
          val r = call(userController.resetPassword(juror.getId),
            as(admin)(FakeRequest(POST, s"/users/resetpasswd/${juror.getId}")).withCSRFToken)
          status(r)
          (i, r)
        }
        status(imported) === SEE_OTHER
        flash(imported).get("users-added") must beSome(contain("New accounts: 3."))
        emails.flatMap(User.findByEmail).map(_.password) ===
          Seq(None, None, None)
        status(reset) === SEE_OTHER
        stored(juror.getId) === before
      }
    }
  }
}
