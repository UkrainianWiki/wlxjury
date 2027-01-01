package controllers
package account.signin

import db.scalikejdbc.LegacyPasswordRetirementJdbc
import db.scalikejdbc.PasswordUse
import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.User
import org.mockito.{ArgumentMatchersSugar, IdiomaticMockito}
import services.PasswordHasher
import testkit.{PasswordSignIns, ScopedAppDbSpec, TestData, Unique}

/** Passwords are stored as bcrypt hashes (the tests' cost, 4); a legacy SHA-1 hash signs in
  * once and is replaced. See [[services.PasswordHasher]]. The examples that move the legacy grace period or take
  * the hasher's turns, and those over every stored hash, are in [[LegacyPasswordRetirementSpec]],
  * [[PasswordHasherBusySpec]] and [[PasswordWritePathsSpec]] (the serial group, testing practices §2.7).
  */
class PasswordStorageSpec extends ScopedAppDbSpec with IdiomaticMockito with ArgumentMatchersSugar
    with PasswordStorageRequests {

  "signing in with a legacy SHA-1 hash" should {
    "fail with a wrong password and leave the hash as it is" in {
      testDbApp { implicit app =>
        val user = root(hash = legacy("strong"))
        val result = signIn(user.email, "wrong")
        status(result) === BAD_REQUEST
        signedIn(result) must beFalse
        stored(user.getId) === Some(legacy("strong"))
      }
    }

    "succeed once, rewriting the row with a bcrypt hash that the next sign-in uses" in {
      testDbApp { implicit app =>
        val user = root(hash = legacy("strong"))

        val first = signIn(user.email, "strong")
        status(first) === SEE_OTHER
        signedIn(first) must beTrue
        val rehashed = stored(user.getId)
        rehashed must beSome(beMatching(Bcrypt4))

        val second = signIn(user.email, " strong ")
        signedIn(second) must beTrue
        stored(user.getId) === rehashed // checked with bcrypt, not rewritten again

        status(signIn(user.email, "wrong")) === BAD_REQUEST
        stored(user.getId) === rehashed
      }
    }

    "not overwrite a password changed after the legacy hash was read" in {
      testDbApp { implicit app =>
        val user = root(hash = legacy("old"))
        PoolTxRunner.quiet.localTx(implicit q =>
          User.setPasswordHash(user, PasswordHasher.default.hash("new"), PasswordUse.On))
        val changed = stored(user.getId)
        status(signIn(user.email, "old")) === BAD_REQUEST
        stored(user.getId) === changed
        signedIn(signIn(user.email, "new")) must beTrue
      }
    }
  }

  "a legacy SHA-1 hash, during its grace period (P8)" should {
    "still sign in, and not be replaced by the retirement" in {
      testDbApp { implicit app =>
        val user = root(hash = legacy("strong"))
        LegacyPasswordRetirementJdbc.over() must beFalse
        retireNow() === 0
        stored(user.getId) === Some(legacy("strong"))
        signedIn(signIn(user.email, "strong")) must beTrue
      }
    }
  }

  "signing in" should {
    "fail with a wrong password for a bcrypt hash" in {
      testDbApp { implicit app =>
        val user = root()
        val result = signIn(user.email, "Strong")
        status(result) === BAD_REQUEST
        signedIn(result) must beFalse
        contentAsString(result) must contain("Invalid user or password")
      }
    }

    "never match a stored value that is neither bcrypt nor SHA-1, nor a missing one" in {
      testDbApp { implicit app =>
        val garbage = root(hash = "hash")
        val none = TestData.createAccount(User("No password", Unique.email("none"), isRoot = true))
        status(signIn(garbage.email, "hash")) === BAD_REQUEST
        stored(garbage.getId) === Some("hash")
        status(signIn(none.email, "")) === BAD_REQUEST
        status(signIn(none.email, "anything")) === BAD_REQUEST
        status(signIn(Unique.email("nobody"), "strong")) === BAD_REQUEST
      }
    }
  }

  "a new password" should {
    "be refused over 72 bytes, or blank, when an invitation is accepted" in {
      testDbApp { implicit app =>
        val invitee = TestData.createAccount(User("Invitee", Unique.email("invitee")))
        val result = acceptLink(invitee, "a" * 73)
        status(result) === BAD_REQUEST
        contentAsString(result) must contain("The password is too long: at most 72 bytes")
        stored(invitee.getId) must beNone

        status(acceptLink(invitee, "   ")) === BAD_REQUEST
        stored(invitee.getId) must beNone

        status(acceptLink(invitee, "a" * 72)) === SEE_OTHER
        PasswordSignIns.login(invitee.email, "a" * 72, PasswordUse.On) must beSome
      }
    }

    "be refused over 72 bytes, or blank, on the profile, keeping the old one" in {
      testDbApp { implicit app =>
        val user = root()
        val before = stored(user.getId)

        val long = saveProfile(user, "я" * 37) // 74 bytes
        status(long) === BAD_REQUEST
        contentAsString(long) must contain("The password is too long: at most 72 bytes")
        stored(user.getId) === before

        val blank = saveProfile(user, "   ")
        status(blank) === BAD_REQUEST
        contentAsString(blank) must contain("The password must not be blank.")
        stored(user.getId) === before

        status(saveProfile(user, "я" * 36)) === SEE_OTHER
        PasswordSignIns.login(user.email, "я" * 36, PasswordUse.On).flatMap(_.id) === user.id
      }
    }

    "still let a legacy password over 72 bytes sign in, rehashed so that only it matches" in {
      testDbApp { implicit app =>
        val long = "x" * 72 + " and more of a long legacy password"
        val user = root(hash = legacy(long))
        signedIn(signIn(user.email, long)) must beTrue
        stored(user.getId) must beSome(beMatching(Bcrypt4))
        signedIn(signIn(user.email, long)) must beTrue
        status(signIn(user.email, "x" * 72)) === BAD_REQUEST
      }
    }
  }
}
