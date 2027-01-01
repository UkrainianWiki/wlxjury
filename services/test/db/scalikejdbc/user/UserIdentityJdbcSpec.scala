package db.scalikejdbc
package user

import scalikejdbc._
import testkit.ScopedRollbackDbSpec
import testkit.TestData
import testkit.Unique

import java.sql.SQLIntegrityConstraintViolationException

class UserIdentityJdbcSpec extends ScopedRollbackDbSpec {

  /** An account of its own, at `<name>-<n>@example.com` ([[Unique.email]]). */
  private def insertUser(name: String)(implicit session: DBSession): Long =
    TestData.createAccountIn(User("name", Unique.email(name), password = Some("hash"))).getId

  "UserIdentityJdbc" should {
    "create and find an identity" in AutoRollbackDb { implicit session =>
      val g1 = s"g-1${Unique.tag()}"
      val userId = insertUser("alice")
      UserIdentityJdbc.create(UserIdentity("google", g1, userId, Some("alice@gmail.com")))

      UserIdentityJdbc.find("google", g1) === Some(UserIdentity("google", g1, userId, Some("alice@gmail.com")))
      UserIdentityJdbc.find("wikimedia", g1) must beNone
      UserIdentityJdbc.findByUser(userId).map(_.subject) === Seq(g1)
    }

    "refuse an identity linked already, even to the same user" in AutoRollbackDb { implicit session =>
      val wiki = s"42${Unique.tag()}"
      val alice = insertUser("alice")
      val bob = insertUser("bob")
      UserIdentityJdbc.create(UserIdentity("wikimedia", wiki, alice))

      UserIdentityJdbc.create(UserIdentity("wikimedia", wiki, bob)) must throwA[SQLIntegrityConstraintViolationException]
      UserIdentityJdbc.find("wikimedia", wiki).map(_.userId) === Some(alice)
    }

    "keep several identities of a user, of any provider" in AutoRollbackDb { implicit session =>
      val g1 = s"g-1${Unique.tag()}"
      val g2 = s"g-2${Unique.tag()}"
      val wiki = s"42${Unique.tag()}"
      val userId = insertUser("alice")
      UserIdentityJdbc.create(UserIdentity("google", g1, userId))
      UserIdentityJdbc.create(UserIdentity("google", g2, userId))
      UserIdentityJdbc.create(UserIdentity("wikimedia", wiki, userId, username = Some("Alice")))

      UserIdentityJdbc.findByUser(userId).map(i => i.provider -> i.subject) ===
        Seq("google" -> g1, "google" -> g2, "wikimedia" -> wiki)
    }

    "update the email and username on touch" in AutoRollbackDb { implicit session =>
      val wiki = s"42${Unique.tag()}"
      val userId = insertUser("alice")
      UserIdentityJdbc.create(UserIdentity("wikimedia", wiki, userId, username = Some("Old name")))

      UserIdentityJdbc.touch(UserIdentity("wikimedia", wiki, userId, Some("a@b.org"), Some("New name")))

      UserIdentityJdbc.find("wikimedia", wiki).map(i => (i.email, i.username)) === Some(
        (Some("a@b.org"), Some("New name")))
    }

    "delete only the user's own identity" in AutoRollbackDb { implicit session =>
      val g1 = s"g-1${Unique.tag()}"
      val alice = insertUser("alice")
      val bob = insertUser("bob")
      UserIdentityJdbc.create(UserIdentity("google", g1, alice))

      UserIdentityJdbc.delete(bob, "google", g1) must beFalse
      UserIdentityJdbc.find("google", g1) must beSome

      UserIdentityJdbc.delete(alice, "google", g1) must beTrue
      UserIdentityJdbc.find("google", g1) must beNone
    }

    "link an unlinked identity again for its own account only (relinkOwn)" in AutoRollbackDb { implicit session =>
      val g1 = s"g-1${Unique.tag()}"
      val alice = insertUser("alice")
      val bob = insertUser("bob")
      UserIdentityJdbc.create(UserIdentity("google", g1, alice, Some("alice@gmail.com")))
      // linked: nothing to link again
      UserIdentityJdbc.relinkOwn(UserIdentity("google", g1, alice)) must beFalse
      UserIdentityJdbc.deleteByUser(alice) === 1

      // another account's tombstone: neither moved nor linked
      UserIdentityJdbc.relinkOwn(UserIdentity("google", g1, bob, Some("bob@gmail.com"))) must beFalse
      UserIdentityJdbc.findAny("google", g1) ===
        Some(UserIdentity("google", g1, alice, Some("alice@gmail.com")) -> true)

      UserIdentityJdbc.relinkOwn(UserIdentity("google", g1, alice, Some("new@gmail.com"))) must beTrue
      UserIdentityJdbc.findAny("google", g1) === Some(UserIdentity("google", g1, alice, Some("new@gmail.com")) -> false)
    }

    "go with its user" in AutoRollbackDb { implicit session =>
      val g1 = s"g-1${Unique.tag()}"
      val userId = insertUser("alice")
      UserIdentityJdbc.create(UserIdentity("google", g1, userId))

      sql"DELETE FROM users WHERE id = $userId".update.apply()

      UserIdentityJdbc.find("google", g1) must beNone
    }
  }
}
