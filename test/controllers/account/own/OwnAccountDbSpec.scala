package controllers
package account.own

import db.scalikejdbc.PasswordUse
import db.scalikejdbc.User
import scalikejdbc._
import services.PasswordSignIn
import testkit.{AccountTestSupport, ScopedDbSpec, Unique}

/** Sign-in on the database alone, without the Play app: deleted accounts and ambiguous wiki names sign in no one,
  * and the email is trimmed (P14, P18, N4). One's own password, email and wiki account, through the profile's form,
  * stay in [[OwnAccountSpec]].
  */
class OwnAccountDbSpec extends ScopedDbSpec with AccountTestSupport {

  "sessions and sign-in" should {
    "ignore deleted accounts, trim the email, and refuse an ambiguous wiki account (P14, P18, N4)" in {
      val (goneEmail, goneWiki) = (Unique.email("gone"), s"Gone${Unique.tag()}")
      val gone =
        account(goneEmail, None, "no", password = Some("pw-gone"), verified = true, wikiAccount = Some(goneWiki))
      sql"UPDATE users SET deleted_at = NOW() WHERE id = ${gone.getId}".update.apply()
      PasswordSignIn.login(goneEmail, "pw-gone", PasswordUse.On) must beNone
      PasswordSignIn.login(goneWiki, "pw-gone", PasswordUse.On) must beNone

      val (keptEmail, twin) = (Unique.email("kept"), s"Twin${Unique.tag()}")
      val kept =
        account(keptEmail, None, "no", password = Some("pw-kept"), verified = true, wikiAccount = Some(twin))
      PasswordSignIn.login(s"  ${keptEmail.capitalize.replace("@example.com", "@Example.com")} ", "pw-kept",
        PasswordUse.On).flatMap(_.id) ===
        kept.id
      PasswordSignIn.login(twin, "pw-kept", PasswordUse.On).flatMap(_.id) === kept.id
      account(Unique.email("twin"), None, "no", wikiAccount = Some(twin))
      PasswordSignIn.login(twin, "pw-kept", PasswordUse.On) must beNone
      User.byUserName(twin.toLowerCase) must beNone
    }
  }
}
