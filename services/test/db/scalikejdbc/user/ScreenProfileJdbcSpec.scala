package db.scalikejdbc
package user

import scalikejdbc._
import testkit.{ScopedDbSpec, TestData, TestPasswords, Unique}
import ua.org.wikimedia.wlx.jury.ScreenProfile

import java.sql.SQLException
import scala.util.Try

/** The accounts' coarse screen profiles (V128, [[ScreenProfileJdbc]]): one row per account, its two values only, the
  * table refusing any other value (its checks, which the app relies on: db practices §8.8), and gone with its account.
  * Each example its own account (testing practices §2.1a).
  */
class ScreenProfileJdbcSpec extends ScopedDbSpec {

  private def newUser(name: String): User = {
    val email = Unique.email(name)
    TestData.createAccount(User(email, email, password = Some(TestPasswords.secretHash)))
  }

  "a screen profile" should {

    "be none before one is stored, then the stored one, replaced in its one row" in {
      val user = newUser("juror")
      val before = ScreenProfileJdbc.find(user.getId)
      ScreenProfileJdbc.save(user.getId, ScreenProfile(2, "laptop"))
      val first = ScreenProfileJdbc.find(user.getId)
      ScreenProfileJdbc.save(user.getId, ScreenProfile(3, "phone"))
      (before must beNone) and (first === Some(ScreenProfile(2, "laptop"))) and
        (ScreenProfileJdbc.find(user.getId) === Some(ScreenProfile(3, "phone"))) and
        (sql"SELECT COUNT(*) FROM screen_profile WHERE user_id = ${user.getId}".map(_.int(1)).single() === Some(1))
    }

    "take every class and bucket, and nothing else" in {
      val user = newUser("juror")
      def store(density: SQLSyntax, width: SQLSyntax) = Try(
        sql"""INSERT INTO screen_profile (user_id, density, width) VALUES (${user.getId}, $density, $width)
              ON DUPLICATE KEY UPDATE density = VALUES(density), width = VALUES(width)""".update())
      val taken = for {
        d <- ScreenProfile.Densities
        w <- ScreenProfile.Widths
      } yield store(sqls"$d", sqls"$w").isSuccess
      val last = ScreenProfileJdbc.find(user.getId)
      (taken must contain(beTrue).forall) and (taken must haveSize(9)) and
        (store(sqls"0", sqls"'laptop'") must beFailedTry.withThrowable[SQLException]) and
        (store(sqls"4", sqls"'laptop'") must beFailedTry.withThrowable[SQLException]) and
        (store(sqls"2", sqls"'Laptop'") must beFailedTry.withThrowable[SQLException]) and
        (store(sqls"2", sqls"'tablet'") must beFailedTry.withThrowable[SQLException]) and
        (store(sqls"2", sqls"''") must beFailedTry.withThrowable[SQLException]) and
        (store(sqls"NULL", sqls"'laptop'") must beFailedTry.withThrowable[SQLException]) and
        (store(sqls"2", sqls"NULL") must beFailedTry.withThrowable[SQLException]) and
        (ScreenProfileJdbc.find(user.getId) === last) and (last === Some(ScreenProfile(3, "large")))
    }

    "be refused for an account that doesn't exist" in {
      val user = newUser("juror")
      sql"DELETE FROM users WHERE id = ${user.getId}".update()
      Try(ScreenProfileJdbc.save(user.getId, ScreenProfile(1, "large"))) must beFailedTry.withThrowable[SQLException]
    }

    "go with its account" in {
      val user = newUser("juror")
      ScreenProfileJdbc.save(user.getId, ScreenProfile(1, "large"))
      sql"DELETE FROM users WHERE id = ${user.getId}".update()
      ScreenProfileJdbc.find(user.getId) must beNone
    }
  }
}
