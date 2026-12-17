package controllers
package account.own

import db.scalikejdbc.User
import scalikejdbc._
import testkit.{AccountTestSupport, DbSpec}

/** Sign-in on the database alone, without the Play app: deleted accounts and ambiguous wiki names sign in no one,
  * and the email is trimmed (P14, P18, N4). One's own password, email and wiki account, through the profile's form,
  * stay in [[OwnAccountSpec]].
  */
class OwnAccountDbSpec extends DbSpec with AccountTestSupport {

  "sessions and sign-in" should {
    "ignore deleted accounts, trim the email, and refuse an ambiguous wiki account (P14, P18, N4)" in {
      val gone =
        account("gone@example.com", None, "no", password = Some("pw-gone"), verified = true, wikiAccount = Some("Gone"))
      DB.autoCommit(implicit s => sql"UPDATE users SET deleted_at = NOW() WHERE id = ${gone.getId}".update.apply())
      User.login("gone@example.com", "pw-gone") must beNone
      User.login("Gone", "pw-gone") must beNone

      val kept =
        account("kept@example.com", None, "no", password = Some("pw-kept"), verified = true, wikiAccount = Some("Twin"))
      User.login("  Kept@Example.com ", "pw-kept").flatMap(_.id) === kept.id
      User.login("Twin", "pw-kept").flatMap(_.id) === kept.id
      account("twin@example.com", None, "no", wikiAccount = Some("Twin"))
      User.login("Twin", "pw-kept") must beNone
      User.byUserName("twin") must beNone
    }
  }
}
