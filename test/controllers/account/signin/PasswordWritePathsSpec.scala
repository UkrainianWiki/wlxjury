package controllers
package account.signin

import db.scalikejdbc.PasswordUse
import db.scalikejdbc.User
import org.mockito.{ArgumentMatchersSugar, IdiomaticMockito}
import play.api.i18n.{Lang, MessagesImpl}
import play.api.test._
import scalikejdbc._
import testkit.CleanTablesEachExample
import testkit.{AppDbSpec, LogCapture, PasswordSignIns, SerialGroup, TestData, Unique}

/** Every way of setting a password stores a bcrypt hash, read in every account's row, and none of them puts it in
  * ScalikeJDBC's statement or failure log, read in every thread's statement lines.
  */
class PasswordWritePathsSpec extends AppDbSpec with IdiomaticMockito with ArgumentMatchersSugar
    with PasswordStorageRequests with SerialGroup
    with CleanTablesEachExample {
  override protected def serialReason: String =
    "reads every account's stored hash and captures every thread's statements, ScalikeJDBC's logs on"

  override protected def cleanTablesReason: String =
    "the examples check every stored hash of the database"

  "every way of setting a password" should {
    "store a bcrypt hash at the configured cost, never SHA-1" in {
      testDbApp { implicit app =>
        val messages = MessagesImpl(Lang("en"), Helpers.stubMessagesApi())
        val contest = newContest()
        val first = root()

        val `given` = Unique.email("given")
        // an organizer's new user: no password until the invitation is accepted, whatever the form said
        val givenUser = userService.createUser(first,
          User("Given", `given`, roles = Set("jury"), password = Some("given-password")), Some(contest))(
          messages)
        stored(givenUser.getId) must beNone
        PasswordSignIns.login(`given`, "given-password", PasswordUse.On) must beNone
        status(acceptLink(givenUser, "accepted-password")) === SEE_OTHER
        stored(givenUser.getId) must beSome(beMatching(Bcrypt4))
        PasswordSignIns.login(`given`, "accepted-password", PasswordUse.On).flatMap(_.id) === givenUser.id

        // the own profile
        status(saveProfile(first, "changed-password")) === SEE_OTHER
        stored(first.getId) must beSome(beMatching(Bcrypt4))
        PasswordSignIns.login(first.email, "changed-password", PasswordUse.On).flatMap(_.id) === first.id
        PasswordSignIns.login(first.email, "strong", PasswordUse.On) must beNone

        // root's password link
        val before = stored(givenUser.getId)
        status(acceptLink(givenUser, "reset-password")) === SEE_OTHER
        stored(givenUser.getId) must beSome(beMatching(Bcrypt4))
        stored(givenUser.getId) !== before
        PasswordSignIns.login(`given`, "accepted-password", PasswordUse.On) must beNone

        // a legacy hash, rehashed by signing in
        val old = root(Unique.email("legacy"), legacy("legacy-password"))
        signedIn(signIn(old.email, "legacy-password")) must beTrue

        val passwords = sql"SELECT email, password FROM users".map(rs => rs.string(1) -> rs.stringOpt(2)).list.apply()
        passwords.size === 3 // first, given, legacy
        passwords.collect { case (email, Some(p)) if p.matches(Legacy) => email } must beEmpty
        passwords.collect { case (email, p) if !p.exists(_.matches(Bcrypt4)) => email } must beEmpty
      }
    }
  }

  "storing a password's hash" should {
    "never put it in the SQL log, ScalikeJDBC's statement and failure logs on: the profile, a link, a rehash" in {
      testDbApp { implicit app =>
        val first = root()
        val invitee = TestData.createAccount(User("Invitee", Unique.email("invitee")))
        val old = root(Unique.email("legacy"), legacy("legacy-password"))
        val (outcomes, lines) = LogCapture.everyThread.sql {
          (status(saveProfile(first, "changed-password")), status(acceptLink(invitee, "accepted-password")),
            signedIn(signIn(old.email, "legacy-password")))
        }
        outcomes === ((SEE_OTHER, SEE_OTHER, true))
        val hashes = Seq(first, invitee, old).flatMap(u => stored(u.getId))
        (hashes must haveSize(3)) and (hashes.forall(_.matches(Bcrypt4)) must beTrue) and
          // the logs were on: the requests' other statements are there
          (lines.exists(_.contains("users")) must beTrue) and
          (lines.filter(l => hashes.exists(l.contains)) must beEmpty)
      }
    }
  }
}
