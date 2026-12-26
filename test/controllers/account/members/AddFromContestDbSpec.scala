package controllers
package account.members

import db.scalikejdbc.AccountChangeJdbc
import scalikejdbc._
import services.AccountNotices
import testkit.Fixtures.adminContest
import testkit.{AccountTestSupport, ScopedDbSpec, Unique}

/** "Add people from another of your contests" on the database alone, without the Play app: a comment typed in the
  * edit form never reads as the source's, nor makes a notice for the owner ([[AccountNotices]]). The page, the add
  * and who may use them stay in [[AddFromContestSpec]].
  */
class AddFromContestDbSpec extends ScopedDbSpec with AccountTestSupport {

  "adding people from another of the admin's contests [A-30]" should {

    "never make a notice from a comment typed in the edit form that reads as the source's" in {
      for (typed <- Seq("from contest #20", " From  Contest #7 ", "FROM CONTEST #123"))
        UserController.editExtrasForm.bind(Map("comment" -> typed)).hasErrors must beTrue
      UserController.editExtrasForm.bind(Map("comment" -> "from contest 20, by hand")).hasErrors must beFalse
      val ac = adminContest(named = true)
      val (admin, contestId) = (ac.admin, ac.contest.getId)
      val owner = person("Owner", Unique.email("owner", "example.org"), Some(contestId))
      sql"""INSERT INTO account_change (user_id, actor_id, contest_id, field, new_value, comment)
            VALUES (${owner.getId}, ${admin.getId}, $contestId, ${AccountChangeJdbc.Role}, 'jury', 'From contest #20')""".update.apply()
      sql"""INSERT INTO account_change (user_id, actor_id, contest_id, field, new_value, comment)
            VALUES (${owner.getId}, ${admin.getId}, $contestId, ${AccountChangeJdbc.Role}, 'jury', 'from contest #20 extra')""".update.apply()
      val trailing = "from contest #20\n"
      sql"""INSERT INTO account_change (user_id, actor_id, contest_id, field, new_value, comment)
            VALUES (${owner.getId}, ${admin.getId}, $contestId, ${AccountChangeJdbc.Role}, 'jury', $trailing)""".update.apply()
      AccountNotices.pending(owner.getId, 0L) must beEmpty
    }
  }
}
