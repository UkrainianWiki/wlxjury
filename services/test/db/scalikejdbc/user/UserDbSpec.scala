package db.scalikejdbc
package user

import controllers.{Theme, TileLoading}
import testkit.RollbackDbSpec
import testkit.TestData
import testkit.Unique

class UserDbSpec extends RollbackDbSpec {
  "accounts" should {
    "create and reload user without contest" in AutoRollbackDb { implicit session =>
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

    "keep the user's colour mode (V71), none until chosen" in AutoRollbackDb { implicit session =>
      val created = TestData.createAccountIn(User("themed", Unique.email("themed"), theme = Some("dark")))
      userDao.findById(created.getId).flatMap(_.theme) === Some("dark")

      val plain = TestData.createAccountIn(User("plain", Unique.email("plain")))
      userDao.findById(plain.getId).flatMap(_.theme) === None
      userDao.updateTheme(plain.getId, Theme.Auto)
      userDao.findById(plain.getId).flatMap(_.theme) === Some("auto")
      userDao.updateTheme(plain.getId, Theme.Light)
      userDao.findById(plain.getId).flatMap(_.theme) === Some("light")
    }

    "keep the user's tile loading (V129), created with it or chosen later, none until chosen" in AutoRollbackDb {
      implicit session =>
        val created =
          TestData.createAccountIn(User("continuous", Unique.email("continuous"), tileLoading = Some("continuous")))
        userDao.findById(created.getId).flatMap(_.tileLoading) === Some("continuous")

        val plain = TestData.createAccountIn(User("pages", Unique.email("pages")))
        userDao.findById(plain.getId).flatMap(_.tileLoading) === None
        userDao.updateTileLoading(plain.getId, TileLoading.Continuous)
        userDao.findById(plain.getId).flatMap(_.tileLoading) === Some("continuous")
        userDao.updateTileLoading(plain.getId, TileLoading.Pages)
        userDao.findById(plain.getId).flatMap(_.tileLoading) === Some("pages")
    }

    "create a contest member, found with the role in that contest only" in AutoRollbackDb { implicit session =>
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

    "make a user created with the root role root, without a membership" in AutoRollbackDb { implicit session =>
      val contest = newContest()
      val root =
        TestData.createAccountIn(User("root", Unique.email("root"), None, Set(User.ROOT_ROLE), Some("hash"), contest.id))
      userDao.findById(root.getId).map(_.isRoot) === Some(true)
      UserContestJdbc.findByUser(root.getId) must beEmpty
    }

    "mark root user" in AutoRollbackDb { implicit session =>
      val root = TestData.createAccountIn(
        User("root", Unique.email("root"), isRoot = true, password = Some("hash"))
      )
      val found = userDao.findById(root.getId)
      found.map(_.isRoot) === Some(true)
      found.map(_.roles) === Some(Set(User.ROOT_ROLE, "USER_ID_" + root.getId))
    }
  }
}
