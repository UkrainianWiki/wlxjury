package db.scalikejdbc
package user

import db.RoleAllowlistMigration
import org.specs2.mutable.Specification
import scalikejdbc._
import testkit.ExamplesAtOnce
import testkit.ScopedRollbackDbSpec
import testkit.TestData
import testkit.Unique

import scala.util.Try

class UserContestSpec extends ScopedRollbackDbSpec {

  private def insertUser(fullname: String, email: String)(implicit session: DBSession): Long =
    TestData.createAccountIn(User(fullname, email, password = Some("hash"))).getId

  "UserContestJdbc" should {
    "create and find membership" in AutoRollbackDb { implicit session =>
      val contest = newContest()
      val userId = insertUser("Alice", Unique.email("alice"))
      UserContestJdbc.createMembership(userId, contest.getId, "jury")

      val memberships = UserContestJdbc.findByUser(userId)
      memberships.map(_.role) === Seq("jury")
      memberships.map(_.contestId) === Seq(contest.getId)
    }

    "find by contest" in AutoRollbackDb { implicit session =>
      val contest = newContest()
      val userId1 = insertUser("Bob", Unique.email("bob"))
      val userId2 = insertUser("Carol", Unique.email("carol"))
      UserContestJdbc.createMembership(userId1, contest.getId, "jury")
      UserContestJdbc.createMembership(userId2, contest.getId, "organizer")

      val memberships = UserContestJdbc.findByContest(contest.getId)
      memberships.map(_.userId).sorted === Seq(userId1, userId2).sorted
    }

    "not change the role of an existing member" in AutoRollbackDb { implicit session =>
      val contestId = newContest().getId
      val userId = insertUser("Frank", Unique.email("frank"))
      UserContestJdbc.createMembership(userId, contestId, "admin") === true
      UserContestJdbc.createMembership(userId, contestId, "jury") === false

      UserContestJdbc.find(userId, contestId).map(_.role) === Some("admin")
    }

    "find the latest contest first" in AutoRollbackDb { implicit session =>
      val Seq(earlier, later) = newContests(2).map(_.getId)
      val userId = insertUser("Gina", Unique.email("gina"))
      UserContestJdbc.createMembership(userId, earlier, "jury")
      UserContestJdbc.createMembership(userId, later, "organizer")

      (later must beGreaterThan(earlier)) and
        (UserContestJdbc.findByUser(userId).map(m => (m.contestId, m.roles)) ===
          Seq((later, Set("organizer")), (earlier, Set("jury"))))
    }

    "refuse to store anything but one contest role" in AutoRollbackDb { implicit session =>
      val contestId = newContest().getId
      val userId = insertUser("Hal", Unique.email("hal"))
      UserContestSpec.badRoles.foreach { role =>
        UserContestJdbc.createMembership(userId, contestId, role) must throwA[IllegalArgumentException]
      }
      UserContestJdbc.findByUser(userId) === Nil

      UserContestJdbc.createMembership(userId, contestId, "jury")
      UserContestSpec.badRoles.foreach { role =>
        UserContestJdbc.updateRole(userId, contestId, role) must throwA[IllegalArgumentException]
      }
      UserContestJdbc.find(userId, contestId).map(_.role) === Some("jury")
    }

    "not create a user with a membership role that is not a contest role" in AutoRollbackDb { implicit session =>
      val contestId = newContest().getId
      val email = Unique.email("ivy")
      UserContestSpec.badRoles.filterNot(r => r == User.ROOT_ROLE || r.startsWith(User.USER_ID_PREFIX)).foreach {
        role =>
          TestData.createAccountIn(User("Ivy", email, None, Set(role), Some("hash"), Some(contestId))) must
            throwA[IllegalArgumentException]
      }
      userDao.findByEmail(email) === Nil
      UserContestJdbc.findByContest(contestId) === Nil
    }

    "update role" in AutoRollbackDb { implicit session =>
      val contest = newContest()
      val userId = insertUser("Dave", Unique.email("dave"))
      UserContestJdbc.createMembership(userId, contest.getId, "jury")
      UserContestJdbc.updateRole(userId, contest.getId, "organizer")

      UserContestJdbc.findByUser(userId).map(_.role) === Seq("organizer")
    }

    "delete membership" in AutoRollbackDb { implicit session =>
      val contest = newContest()
      val userId = insertUser("Eve", Unique.email("eve"))
      UserContestJdbc.createMembership(userId, contest.getId, "jury")
      UserContestJdbc.delete(userId, contest.getId)

      UserContestJdbc.findByUser(userId) === Nil
    }
  }

  /** V76's CHECK on user_contest.role, the database's own guard behind the DAO's: a row written
    * past the DAO (a DB browser, a bug) holds exactly one contest role, byte for byte.
    */
  "the role constraint" should {
    "exist" in {
      RoleAllowlistMigration.constraintExists() must beTrue
    }

    "hold every one of User.ContestRoles" in AutoRollbackDb { implicit session =>
      val contestId = newContest().getId
      val users =
        User.ContestRoles.toSeq.zipWithIndex.map { case (_, i) => insertUser(s"user$i", Unique.email(s"user$i")) }
      User.ContestRoles.toSeq.zip(users).foreach { case (role, user) =>
        sql"INSERT INTO user_contest (user_id, contest_id, role) VALUES ($user, $contestId, $role)".update.apply()
      }
      sql"SELECT role FROM user_contest WHERE contest_id = $contestId".map(_.string(1)).list().toSet ===
        User.ContestRoles
    }

    "refuse every other value on insert and on update" in AutoRollbackDb { implicit session =>
      val contestId = newContest().getId
      val user = insertUser("Ivo", Unique.email("ivo"))
      val refused = UserContestSpec.badRoles.filter { role =>
        Try(sql"INSERT INTO user_contest (user_id, contest_id, role) VALUES ($user, $contestId, $role)".update.apply())
          .isFailure
      }
      sql"INSERT INTO user_contest (user_id, contest_id, role) VALUES ($user, $contestId, 'jury')".update.apply()
      val refusedUpdates = UserContestSpec.badRoles.filter { role =>
        Try(sql"UPDATE user_contest SET role = $role WHERE user_id = $user".update.apply()).isFailure
      }
      (refused === UserContestSpec.badRoles) and (refusedUpdates === UserContestSpec.badRoles) and
        (sql"SELECT role FROM user_contest WHERE user_id = $user".map(_.string(1)).list() === List("jury"))
    }
  }
}

/** The membership reader: one allowlisted role, compared exactly; anything else grants nothing. */
class UserContestRolesSpec extends Specification with ExamplesAtOnce {

  override protected def parallelReason: String = "a pure spec of the membership's values: no database, no shared state"

  "UserContest.roles" should {
    "be the role for each contest role" in {
      User.ContestRoles.toSeq.map(r => UserContest(1, 2, r).roles) === User.ContestRoles.toSeq.map(Set(_))
    }

    "be empty, and the membership inactive, for anything else" in {
      UserContestSpec.badRoles.map(r => r -> UserContest(1, 2, r).roles).filter(_._2.nonEmpty) === Nil
      UserContestSpec.badRoles.filter(r => UserContest(1, 2, r).active) === Nil
    }
  }

  "User.inContest" should {
    "never take root or a USER_ID_ marker from a membership" in {
      val user = User("Kim", "kim@example.com", Some(5), roles = Set("USER_ID_5"))
      UserContestSpec.badRoles.map { r =>
        r -> user.inContest(UserContest(5, 2, r)).roles
      }.filterNot(_._2 == Set("USER_ID_5")) === Nil
      user.inContest(UserContest(5, 2, "jury")).roles === Set("USER_ID_5", "jury")
    }
  }
}

object UserContestSpec {

  /** Values that are not exactly one contest role: N1's root via a list, a marker, variants. */
  private[user] val badRoles: Seq[String] = Seq(
    "root", "jury,root", "jury, root", "admin,root", " root", "root ", "Root", "ROOT", "USER_ID_1",
    "jury1", "jury-", "Jury", "JURY", "jury ", " jury", "admin ", "prejury", "superuser", ""
  )
}
