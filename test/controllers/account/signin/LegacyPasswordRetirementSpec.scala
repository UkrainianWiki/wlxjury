package controllers
package account.signin

import ch.qos.logback.classic.Level
import db.scalikejdbc.AccountTokenJdbc
import db.scalikejdbc.LegacyPasswordRetirementJdbc
import db.scalikejdbc.StoredPassword
import db.scalikejdbc.User
import modules.LegacyPasswordRetirement
import org.apache.pekko.stream.Materializer
import org.mockito.{ArgumentMatchersSugar, IdiomaticMockito}
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc._
import testkit.CleanTablesEachExample
import testkit.{AppDbSpec, LogCapture, SerialGroup, TestData, Unique}

import java.sql.SQLTransientException

/** The legacy SHA-1 hashes' grace period (P8, V81) and their retirement after it: the examples that move the
  * period's one row, rename its table or replace every legacy hash of the database, and the retirement task's
  * lines. The examples of a legacy hash that only sign in are [[PasswordStorageSpec]]'s.
  */
class LegacyPasswordRetirementSpec extends AppDbSpec with IdiomaticMockito with ArgumentMatchersSugar
    with PasswordStorageRequests with SerialGroup
    with CleanTablesEachExample {
  override protected def serialReason: String =
    "renames the grace period's table and moves its one row, which every legacy hash's sign-in reads, and captures every thread's lines"

  override protected def cleanTablesReason: String =
    "the legacy passwords' retirement replaces every legacy hash of the database and counts them"

  /** Sets the end of the legacy grace period (V81) `days` from now; back to V81's 3 months after `f`. */
  private def withGraceEnd[T](days: Int)(f: => T): T = {
    def set(interval: String) =
      SQL(s"UPDATE legacy_password_retirement SET retire_at = NOW(3) + INTERVAL $interval WHERE id = 1").update.apply()
    set(s"$days DAY")
    try f
    finally set("3 MONTH")
  }

  "a legacy SHA-1 hash, during its grace period (P8)" should {
    "never be retired without the grace period's row (V81 undone)" in {
      testDbApp { implicit app =>
        val user = root(hash = legacy("strong"))
        val saved = {
          val at = sql"SELECT retire_at FROM legacy_password_retirement WHERE id = 1".map(_.string(1)).single.apply()
          sql"DELETE FROM legacy_password_retirement".update.apply()
          at
        }
        try {
          retireNow() === 0
          stored(user.getId) === Some(legacy("strong"))
          signedIn(signIn(user.email, "strong")) must beTrue
        } finally sql"INSERT INTO legacy_password_retirement (id, retire_at) VALUES (1, ${saved.get})".update.apply()
      }
    }

    "never be retired without the grace period's table (V81's undo, DROP TABLE)" in {
      testDbApp { implicit app =>
        val user = root(hash = legacy("strong"))
        withGraceEnd(-1) {
          sql"RENAME TABLE legacy_password_retirement TO legacy_password_retirement_saved".update.apply()
          try {
            LegacyPasswordRetirementJdbc.over() must beFalse
            retireNow() === 0
            stored(user.getId) === Some(legacy("strong"))
            signedIn(signIn(user.email, "strong")) must beTrue
          } finally sql"RENAME TABLE legacy_password_retirement_saved TO legacy_password_retirement".update.apply()
        }
      }
    }
  }

  "the retirement task" should {
    "say once that the grace period's table or row is gone, and retire nothing" in {
      var calls = 0
      val task = new LegacyPasswordRetirement(() => { calls += 1; 5 }, () => None)
      val (results, log) =
        LogCapture.everyThread.lines("security.password", Level.INFO)(Seq(task.runOnce(), task.runOnce()))
      results === Seq(0, 0)
      calls === 0
      log === Seq("legacy_password_grace_missing")
    }

    "report the hashes replaced before a chunk failed" in {
      val task = new LegacyPasswordRetirement(
        () =>
          throw new LegacyPasswordRetirementJdbc.RetireFailed(500, new SQLTransientException("x")),
        () => Some(-1L))
      val (replaced, log) = LogCapture.everyThread.lines("security.password", Level.INFO)(task.runOnce())
      replaced === 500
      log === Seq("legacy_passwords_retire_failed replaced=500 error=SQLTransientException")
    }
  }

  "a legacy SHA-1 hash, after its grace period (P8)" should {
    "not sign in even before it is replaced, the page pointing to a password link" in {
      testDbApp { implicit app =>
        val user = root(hash = legacy("strong"))
        withGraceEnd(-1) {
          val result = signIn(user.email, "strong")
          status(result) === BAD_REQUEST
          signedIn(result) must beFalse
          contentAsString(result) must contain("ask your contest admin for a link to set a new one")
          stored(user.getId) === Some(legacy("strong")) // not rehashed
        }
      }
    }

    "be replaced by an unusable value, the account recorded, other passwords untouched, quietly" in {
      testDbApp { implicit app =>
        val user = root(hash = legacy("strong"))
        val upper = root(Unique.email("upper"), legacy("other").toUpperCase)
        val current = root(Unique.email("bcrypt"))
        val currentHash = stored(current.getId)
        val invited =
          TestData.createAccount(User("", Unique.email("invited"), password = None, roles = Set(User.ROOT_ROLE)))
        withGraceEnd(-1) {
          val (replaced, log) = LogCapture.everyThread.lines("security.password", Level.INFO)(retireNow())
          replaced === 2
          log === Seq("legacy_passwords_retired count=2")
          stored(user.getId) === Some(StoredPassword.RetiredLegacy)
          stored(upper.getId) === Some(StoredPassword.RetiredLegacy)
          LegacyPasswordRetirementJdbc.retiredAccounts() === Seq(user.getId, upper.getId).sorted
          stored(current.getId) === currentHash
          stored(invited.getId) === None

          // nothing signs in with the replaced value, not even the value itself
          signedIn(signIn(user.email, "strong")) must beFalse
          signedIn(signIn(user.email, StoredPassword.RetiredLegacy)) must beFalse
          signedIn(signIn(current.email, "strong")) must beTrue

          // again: nothing left to replace
          retireNow() === 0
          LegacyPasswordRetirementJdbc.retiredAccounts() must haveSize(2)
        }
      }
    }

    "not count as the current password for one's own password change, even before it is replaced" in {
      testDbApp { implicit app =>
        val user = root(hash = legacy("strong"))
        withGraceEnd(-1) {
          status(saveProfile(user, "new password", current = "strong")) === BAD_REQUEST
          stored(user.getId) === Some(legacy("strong"))
        }
      }
    }

    "be set again through a password link, as root's button sends" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val user = root(hash = legacy("strong"))
        withGraceEnd(-1) {
          retireNow() === 1
          val (_, token) =
            TestData.createLink(user.getId, AccountTokenJdbc.PasswordReset, user.email)
          val accepted = call(loginController.acceptInvitation(),
            FakeRequest(POST, "/invitation").withFormUrlEncodedBody(
              "token" -> token, "password" -> "new password", "repeat.password" -> "new password").withCSRFToken)
          status(accepted) === SEE_OTHER
          stored(user.getId) must beSome(beMatching(Bcrypt4))
          signedIn(signIn(user.email, "new password")) must beTrue
        }
      }
    }
  }
}
