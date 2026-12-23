package db.scalikejdbc
package user

import org.specs2.matcher.ThrownExpectations
import scalikejdbc._
import services.ApiTokenService
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.TestPasswords
import testkit.Unique

import java.sql.SQLException
import java.time.temporal.ChronoUnit
import scala.util.Try

/** Personal API tokens (V75, [[ApiTokenJdbc]], [[ApiTokenService]]): only the hash is stored,
  * and a token lets its user in only while it is well-formed, known, neither revoked nor
  * expired, and its user is not deleted. The service writes with autoSession, so the
  * examples commit, each reading its own rows (testing practices §2.1a). Its examples check a line at a time, each
  * one between the writes it follows, so a failed one throws (`ThrownExpectations`): every line is checked.
  */
class ApiTokenJdbcSpec extends ScopedDbSpec with ThrownExpectations {

  /** An account of its own, named by its email `<name>-<n>@example.com` ([[Unique.email]]). */
  private def newUser(name: String): User = {
    val email = Unique.email(name)
    TestData.createAccount(User(email, email, password = Some(TestPasswords.secretHash)))
  }

  private def setColumn(id: Long, column: String, value: SQLSyntax): Unit =
    SQL(s"UPDATE api_token SET $column = ${value.value} WHERE id = ?").bind(id).update.apply()

  private def tokenId(token: String): Long = ApiTokenJdbc.findByHash(ApiTokenService.hash(token)).get.id

  "a token" should {
    "be refused a second row with its hash" in {
      val user = newUser("alice")
      val token = TestData.createApiToken(user.getId, "cli", Some(90))
      sql"INSERT INTO api_token (user_id, name, token_hash, prefix) VALUES (${user.getId}, 'copy', ${ApiTokenService.hash(token)}, 'x')"
        .update.apply() must throwA[SQLException]
      ApiTokenJdbc.findByUser(user.getId).map(_.name) === Seq("cli")
    }

    "go with its user" in {
      val user = newUser("alice")
      TestData.createApiToken(user.getId, "cli", Some(90))
      sql"DELETE FROM users WHERE id = ${user.getId}".update.apply()
      ApiTokenJdbc.findByUser(user.getId) must beEmpty
    }

    "be stored as its SHA-256 only, with its prefix" in {
      val user = newUser("alice")
      val token = TestData.createApiToken(user.getId, "laptop", Some(90))
      token must beMatching("wlxj_[A-Za-z0-9_-]{43}")

      val row = sql"SELECT * FROM api_token WHERE user_id = ${user.getId}".map(
        _.toMap().values.map(String.valueOf).toSeq).list.apply()
      row must haveSize(1)
      row.head.exists(_.contains(token)) must beFalse
      row.head.exists(_.contains(token.drop(ApiTokenService.Prefix.length + 6))) must beFalse
      row.head must contain(ApiTokenService.hash(token))

      val found = ApiTokenJdbc.findByUser(user.getId)
      found.map(_.name) === Seq("laptop")
      found.map(_.prefix) === Seq(token.take(11))
      ApiTokenService.hash(token) must beMatching("[0-9a-f]{64}")
    }

    "expire after the days chosen, or never" in {
      val user = newUser("alice")
      val in30 = ApiTokenJdbc.find(tokenId(TestData.createApiToken(user.getId, "a", Some(30)))).get
      val never = ApiTokenJdbc.find(tokenId(TestData.createApiToken(user.getId, "b", None))).get
      in30.expiresAt.map(ChronoUnit.DAYS.between(in30.createdAt, _)) === Some(30L)
      never.expiresAt must beNone
      Seq(in30, never).forall(_.usable) must beTrue
    }

    "let its user in, in their latest contest, and record the use" in {
      val Seq(earlier, latest) = newContests(2).map(_.getId)
      val user = newUser("alice")
      TestData.addMembership(user.getId, earlier, "jury")
      TestData.addMembership(user.getId, latest, "admin")
      val token = TestData.createApiToken(user.getId, "cli", Some(90))
      ApiTokenJdbc.find(tokenId(token)).get.lastUsedAt must beNone

      val (found, signedIn) = ApiTokenService.authenticate(token).get
      found.id === tokenId(token)
      signedIn.id === user.id
      signedIn.contestId === Some(latest)
      signedIn.hasRole(User.ADMIN_ROLE) must beTrue
      ApiTokenJdbc.find(found.id).get.lastUsedAt must beSome
    }

    "record a use at most once a minute" in {
      val user = newUser("alice")
      val token = TestData.createApiToken(user.getId, "cli", Some(90))
      val id = tokenId(token)
      setColumn(id, "last_used_at", sqls"NOW(3) - INTERVAL 30 SECOND")
      val recent = ApiTokenJdbc.find(id).get.lastUsedAt
      ApiTokenService.authenticate(token) must beSome
      ApiTokenJdbc.find(id).get.lastUsedAt === recent

      setColumn(id, "last_used_at", sqls"NOW(3) - INTERVAL 2 MINUTE")
      val older = ApiTokenJdbc.find(id).get.lastUsedAt.get
      ApiTokenService.authenticate(token) must beSome
      ApiTokenJdbc.find(id).get.lastUsedAt.exists(_.isAfter(older)) must beTrue
    }

    "not let anyone in when revoked, expired, malformed, unknown or of a deleted user" in {
      val user = newUser("alice")
      val revoked = TestData.createApiToken(user.getId, "revoked", Some(90))
      ApiTokenJdbc.revoke(tokenId(revoked), user.getId) must beTrue
      val expired = TestData.createApiToken(user.getId, "expired", Some(30))
      setColumn(tokenId(expired), "expires_at", sqls"NOW(3) - INTERVAL 1 SECOND")
      val unknown = ApiTokenService.generate()
      val malformed =
        Seq("", "wlxj_", "wlxj_short", ApiTokenService.generate() + "x", "abc" + ApiTokenService.generate().drop(3))

      ApiTokenService.authenticate(revoked) must beNone
      ApiTokenService.authenticate(expired) must beNone
      ApiTokenJdbc.find(tokenId(expired)).get.expired must beTrue
      ApiTokenService.authenticate(unknown) must beNone
      malformed.flatMap(ApiTokenService.authenticate) must beEmpty

      val deletedUser = newUser("bob")
      val ofDeleted = TestData.createApiToken(deletedUser.getId, "cli", None)
      sql"UPDATE users SET deleted_at = NOW() WHERE id = ${deletedUser.getId}".update.apply()
      ApiTokenService.authenticate(ofDeleted) must beNone

      // none of the refused ones counted as a use
      ApiTokenJdbc.findByUser(user.getId).flatMap(_.lastUsedAt) must beEmpty
    }

    "be revoked only by its own user" in {
      val alice = newUser("alice")
      val bob = newUser("bob")
      val token = TestData.createApiToken(alice.getId, "cli", Some(90))
      val id = tokenId(token)
      ApiTokenJdbc.revoke(id, bob.getId) must beFalse
      ApiTokenJdbc.find(id).get.revoked must beFalse
      ApiTokenJdbc.revoke(id, alice.getId) must beTrue
      ApiTokenJdbc.revoke(id, alice.getId) must beFalse
      ApiTokenJdbc.find(id).get.revoked must beTrue
    }

    "take only the scopes the app knows, byte for byte (V110's api_token_scope_chk)" in {
      val user = newUser("alice")
      val id = tokenId(TestData.createApiToken(user.getId, "cli", Some(90)))
      def accepted(scopes: Seq[String]): Seq[String] =
        scopes.filter(scope => Try(sql"UPDATE api_token SET scope = $scope WHERE id = $id".update.apply()).isSuccess)
      accepted(Seq("local_read", "full")) === Seq("local_read", "full")
      accepted(Seq("Full", "local_read ", "read", "")) must beEmpty
    }
  }
}
