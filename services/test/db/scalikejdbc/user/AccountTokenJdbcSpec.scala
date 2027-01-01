package db.scalikejdbc
package user

import scalikejdbc._
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique

import scala.util.Try

/** The account_token table's own guards (V77, V87), behind [[AccountTokenJdbc]]: it refuses a
  * purpose it doesn't know and a role that is not a contest role, byte for byte, and an account's
  * links go with the account. Raw inserts, as a DB browser or a bug past the DAO would write them.
  */
class AccountTokenJdbcSpec extends ScopedDbSpec {

  private def insertToken(userId: Long, purpose: String, role: Option[String], hash: String): Unit =
    sql"""INSERT INTO account_token (user_id, purpose, token_hash, email, role, expires_at)
            VALUES ($userId, $purpose, $hash, ${Unique.email("x")}, $role, NOW(3) + INTERVAL 1 DAY)""".update.apply()

  /** A token hash of the example's own: `token_hash` is unique (V77), and other examples' rows stay. */
  private def hash(): String = f"${Unique.next()}%064d"

  /** The links of the example's account: the rows of other examples stay (testing practices §2.1a). */
  private def count(userId: Long): Option[Int] =
    sql"SELECT COUNT(*) FROM account_token WHERE user_id = $userId".map(_.int(1)).single()

  "the account_token table" should {

    "refuse unknown purposes and roles that are not contest roles" in {
      val user = TestData.createAccount(User("User", Unique.email("user")))
      val refused = Seq(("root_reset", None), ("invitation", Some("root")), ("invitation", Some("Jury")),
        ("Invitation", None), ("invitation", Some("jury,root")))
        .filter { case (purpose, role) => Try(insertToken(user.getId, purpose, role, hash())).isFailure }
      insertToken(user.getId, "email_change", None, hash())
      insertToken(user.getId, "invitation", Some("organizer"), hash())
      (refused.size === 5) and (count(user.getId) === Some(2))
    }

    "delete a deleted account's links with it" in {
      val user = TestData.createAccount(User("User", Unique.email("user")))
      insertToken(user.getId, "invitation", None, hash())
      sql"DELETE FROM users WHERE id = ${user.getId}".update.apply()
      count(user.getId) === Some(0)
    }
  }
}
