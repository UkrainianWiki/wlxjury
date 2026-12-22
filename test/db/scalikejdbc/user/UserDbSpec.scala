package db.scalikejdbc
package user

import controllers.Theme
import testkit.CleanTablesEachExample
import testkit.RollbackDbSpec
import testkit.SerialGroup
import testkit.TestData
import testkit.Unique

class UserDbSpec extends RollbackDbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "empties the tables before each example (CleanTablesEachExample)"

  override protected def cleanTablesReason: String =
    "userDao.findAll() is under test: the fresh table empty"

  "fresh database" should {
    "be empty" in new AutoRollbackDb {
      userDao.findAll() must beEmpty
    }

    "create and reload user without contest" in new AutoRollbackDb {
      val email = Unique.email("email")
      val user = User(
        fullname = "fullname",
        email = email,
        roles = Set.empty,
        password = Some("password hash"),
        lang = Some("en"),
        createdAt = Some(now)
      )
      val created = TestData.createAccountIn(user)
      val id = created.id.get

      val found = userDao.findById(id)
      found.map(_.fullname) === Some("fullname")
      found.map(_.email) === Some(email)
      found.map(_.isRoot) === Some(false)
      // roles from DB only contains USER_ID_xxx (contest role added by userFromRequest)
      found.map(_.roles) === Some(Set("USER_ID_" + id))
      found.map(_.contestId) === Some(None)
    }

    "keep the user's colour mode (V71), none until chosen" in new AutoRollbackDb {
      val created = TestData.createAccountIn(User("themed", Unique.email("themed"), theme = Some("dark")))
      userDao.findById(created.getId).flatMap(_.theme) === Some("dark")

      val plain = TestData.createAccountIn(User("plain", Unique.email("plain")))
      userDao.findById(plain.getId).flatMap(_.theme) === None
      userDao.updateTheme(plain.getId, Theme.Auto)
      userDao.findById(plain.getId).flatMap(_.theme) === Some("auto")
      userDao.updateTheme(plain.getId, Theme.Light)
      userDao.findById(plain.getId).flatMap(_.theme) === Some("light")
    }

    "create a contest member, found with the role in that contest only" in new AutoRollbackDb {
      val Seq(contest, other) = newContests(2).map(_.getId)
      val created =
        TestData.createAccountIn(User("juror", Unique.email("juror"), None, Set("jury"), Some("hash"), Some(contest)))
      UserContestJdbc.createMembership(created.getId, other, "organizer")

      UserContestJdbc.findByUser(created.getId) ===
        Seq(UserContest(created.getId, other, "organizer"), UserContest(created.getId, contest, "jury"))
      userDao.findByContest(contest).map(u => (u.id, u.contestId, u.contestRoles)) ===
        Seq((created.id, Some(contest), Set("jury")))
      userDao.loadJurors(other) must beEmpty
      userDao.findInContest(created.getId, other).map(_.contestRoles) === Some(Set("organizer"))
      // no such contest: below the database's first id, 1,000,000
      userDao.findInContest(created.getId, 999999) === None
    }

    "make a user created with the root role root, without a membership" in new AutoRollbackDb {
      val contest = newContest()
      val root =
        TestData.createAccountIn(User("root", Unique.email("root"), None, Set(User.ROOT_ROLE), Some("hash"), contest.id))
      userDao.findById(root.getId).map(_.isRoot) === Some(true)
      UserContestJdbc.findByUser(root.getId) must beEmpty
    }

    "mark root user" in new AutoRollbackDb {
      val root = TestData.createAccountIn(
        User("root", Unique.email("root"), isRoot = true, password = Some("hash"))
      )
      val found = userDao.findById(root.getId)
      found.map(_.isRoot) === Some(true)
      found.map(_.roles) === Some(Set(User.ROOT_ROLE, "USER_ID_" + root.getId))
    }
  }
}
