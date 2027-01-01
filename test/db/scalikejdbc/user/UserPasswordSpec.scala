package db.scalikejdbc
package user

import play.api.inject.guice.GuiceApplicationBuilder
import scalikejdbc._
import services.PasswordHasher
import services.Passwords
import testkit.Unique
import testkit.{DbSpec, LogCapture}
import testkit.{SerialGroup, TestData}

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.sql.SQLException
import scala.util.Try

/** How [[User]] stores password hashes: only in place of the hash it read, never logged, and
  * a failed rehash never fails a sign-in.
  */
class UserPasswordSpec extends DbSpec with SerialGroup {
  override protected def serialReason: String =
    "swaps the JVM's default pool and builds and stops a Play app of its own"

  private def legacy(password: String): String =
    MessageDigest.getInstance("SHA-1").digest(password.getBytes(UTF_8)).map(b => f"${b & 0xff}%02x").mkString

  private def stored(id: Long): Option[String] = User.findById(id).flatMap(_.password)

  /** The log events (WARN and up, as the root logger passes them) while `body` runs, each with its exception. */
  private def logged[A](body: => A): (A, Seq[String]) = {
    val (result, events) = LogCapture.everyThread.all()(body)
    (result, events.map(LogCapture.withException))
  }

  "the rehash on sign-in" should {
    "replace only the hash it read: a password changed meanwhile is kept" in {
      val user = TestData.createAccount(User("A", Unique.email("a"), password = Some(legacy("old"))))
      val read = stored(user.getId).get
      PoolTxRunner.quiet.localTx(implicit q =>
        User.setPasswordHash(user, PasswordHasher.default.hash("new"), PasswordUse.On))
      val changed = stored(user.getId)

      PoolTxRunner.quiet.autoCommit(implicit q =>
        User.replaceHash(user.getId, read, PasswordHasher.default.hash("old"))) must beFalse
      stored(user.getId) === changed

      val upgraded = PasswordHasher.default.hash("new")
      PoolTxRunner.quiet.autoCommit(implicit q => User.replaceHash(user.getId, changed.get, upgraded)) must beTrue
      stored(user.getId) === Some(upgraded)
    }

    "not fail the sign-in when the hash can't be stored, logging the account id only" in {
      val user =
        TestData.createAccount(User("A", Unique.email("a"), password = Some(legacy("old")))).copy(
          password = Some(legacy("old")))
      val newHash = PasswordHasher.default.hash("old")
      val (signedIn, lines) = logged {
        User.upgradeHash(user, legacy("old"), newHash)((_, _, _) =>
          throw new SQLException(s"lock wait $newHash"))
      }
      signedIn.id === user.id
      signedIn.password === Some(legacy("old"))
      lines.filter(_.contains("password hash not upgraded")) must haveSize(1)
      lines.filter(_.contains(s"accountId=${user.getId}")) must haveSize(1)
      lines.filter(_.contains(newHash)) must beEmpty
      stored(user.getId) === Some(legacy("old"))
    }
  }

  "a statement that writes a hash" should {
    // too long for users.password varchar(255): MariaDB's strict mode refuses it
    val marker = "MARKER-" + "x" * 300

    "log neither the statement nor its failure, with the hash in it" in {
      val user = TestData.createAccount(User("A", Unique.email("a"), password = Some("hash")))

      // the check itself: with ScalikeJDBC's logs on (S5 turns the failure log off in the app's
      // config, as the test config does), an ordinary session logs the value, when the statement
      // runs and when it fails
      val stored1 = "STORED-" + "y" * 20
      val (control, controlLines) = LogCapture.everyThread.sql {
        sql"UPDATE users SET password = $stored1 WHERE id = ${user.getId}".update.apply()
        Try(sql"UPDATE users SET password = $marker WHERE id = ${user.getId}".update.apply())
      }
      control.isFailure must beTrue
      controlLines.exists(_.contains("STORED-")) must beTrue
      controlLines.exists(_.contains("MARKER-")) must beTrue

      val stored2 = "STORED-" + "z" * 20
      val (failed, lines) = LogCapture.everyThread.sql {
        PoolTxRunner.quiet.localTx(implicit q => User.setPasswordHash(user, stored2, PasswordUse.On))
        // read again: the change before raised the version, and a stale one binds no hash
        val now = User.findById(user.getId).get
        Try(PoolTxRunner.quiet.localTx(implicit q => User.setPasswordHash(now, marker, PasswordUse.On)))
      }
      failed.isFailure must beTrue
      failed.failed.get.getMessage must not(contain("MARKER-"))
      lines.filter(l => l.contains("MARKER-") || l.contains("STORED-")) must beEmpty

      val (replaced, replaceLines) =
        LogCapture.everyThread.sql(
          Try(PoolTxRunner.quiet.autoCommit(implicit q => User.replaceHash(user.getId, stored2, marker))))
      replaced.isFailure must beTrue
      replaceLines.filter(_.contains("MARKER-")) must beEmpty

      val (created, createLines) =
        LogCapture.everyThread.sql(Try(TestData.createAccount(User("B", Unique.email("b"), password = Some(marker)))))
      created.isFailure must beTrue
      createLines.filter(_.contains("MARKER-")) must beEmpty

      stored(user.getId) === Some(stored2)
    }

    "be refused by User.create, which takes no hash: createWithHash, in a quiet session, does" in {
      val email = Unique.email("c")
      User.create(User("C", email, password = Some("hash"))) must
        throwAn[IllegalArgumentException]
      User.findByEmail(email) must beEmpty
    }
  }

  "the pre-release checks of stored values" should {
    "count, case-sensitively, the values that never match and the legacy hashes, on MariaDB" in {
      val bcrypt = PasswordHasher.default.hash("pw")
      val values = Seq(legacy("a"), legacy("b").toUpperCase, bcrypt, bcrypt.replace("$2b$", "$2B$"),
        "$2y$04$" + bcrypt.drop(7), "hash", "")
      val ids = values.zipWithIndex.map { case (p, i) =>
        TestData.createAccount(User(s"U$i", Unique.email(s"u$i"), password = Some(p))).getId
      } :+ TestData.createAccount(User("None", Unique.email("none"))).getId
      // the example's accounts: other examples' rows stay (testing practices §2.1a)
      val ofExample = s" AND id IN (${ids.mkString(", ")})"

      // the queries in the B4 results (98a8a79e:docs/plans/2026-11-01-open-followups.md)
      val neverMatch =
        SQL(
          """SELECT COUNT(*) FROM users WHERE password IS NOT NULL AND password NOT REGEXP BINARY '^([0-9a-f]{40}|\\$2[ab]\\$[0-9]{2}\\$[./A-Za-z0-9]{53})$'""" + ofExample)
          .map(_.long(1)).single.apply()
      val legacyCount =
        SQL("""SELECT COUNT(*) FROM users WHERE password REGEXP BINARY '^[0-9a-f]{40}$'""" + ofExample)
          .map(_.long(1)).single.apply()
      // uppercase hex, $2B$, $2y$, "hash" and ""
      neverMatch === Some(5L)
      legacyCount === Some(1L)
      values.count(v => PasswordHasher.default.check(Some(v), "a") != Passwords.Rejected) === 1
    }
  }

  "an invalid bcrypt setting" should {
    "fail the app's start" in {
      try {
        val failure = Try(new GuiceApplicationBuilder().configure("bcrypt.cost" -> "99").build()).failed.toOption
        failure must beSome
        Iterator.iterate(failure.orNull)(_.getCause).takeWhile(_ != null).map(_.getMessage).mkString(" ") must
          contain("bcrypt.cost must be between 4 and 16, was 99")
      } finally SharedTestDb.reregisterDefault()
    }
  }
}
