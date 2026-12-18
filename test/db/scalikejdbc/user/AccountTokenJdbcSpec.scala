package db.scalikejdbc
package user

import scalikejdbc._
import testkit.DbSpec
import testkit.TestData

import scala.util.Try

/** The account_token table's own guards (V77, V87), behind [[AccountTokenJdbc]]: it refuses a
  * purpose it doesn't know and a role that is not a contest role, byte for byte, and an account's
  * links go with the account. Raw inserts, as a DB browser or a bug past the DAO would write them.
  */
class AccountTokenJdbcSpec extends DbSpec {

  private def insertToken(userId: Long, purpose: String, role: Option[String], hash: String): Unit =
    DB.autoCommit { implicit s =>
      sql"""INSERT INTO account_token (user_id, purpose, token_hash, email, role, expires_at)
            VALUES ($userId, $purpose, $hash, 'x@example.com', $role, NOW(3) + INTERVAL 1 DAY)""".update.apply()
    }

  private def count(): Option[Int] =
    DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM account_token".map(_.int(1)).single())

  "the account_token table" should {

    "refuse unknown purposes and roles that are not contest roles" in {
      val user = TestData.createAccount(User("User", "user@example.com"))
      val refused = Seq(("root_reset", None), ("invitation", Some("root")), ("invitation", Some("Jury")),
        ("Invitation", None), ("invitation", Some("jury,root")))
        .zipWithIndex
        .filter { case ((purpose, role), i) => Try(insertToken(user.getId, purpose, role, f"$i%064d")).isFailure }
      insertToken(user.getId, "email_change", None, "a" * 64)
      insertToken(user.getId, "invitation", Some("organizer"), "b" * 64)
      (refused.size === 5) and (count() === Some(2))
    }

    "delete a deleted account's links with it" in {
      val user = TestData.createAccount(User("User", "user@example.com"))
      insertToken(user.getId, "invitation", None, "c" * 64)
      DB.autoCommit(implicit s => sql"DELETE FROM users WHERE id = ${user.getId}".update.apply())
      count() === Some(0)
    }
  }
}
