package controllers
package site.http

import controllers.site.http.DenialContestReasonFixture.fixture
import db.scalikejdbc.{Round, TestDb}
import testkit.DbSpec
import testkit.TestData
import testkit.TestData.memberOf

/** The roles a denial of a page of a contest the account has no role in lists, on the database, without the Play app:
  * the account's contests loaded in one query. The examples that render the denial page stay in
  * [[DenialContestReasonSpec]].
  */
class DenialContestReasonDbSpec extends DbSpec {

  "the denial page's roles" should {
    "load the account's contests in one query" in {
      val round = fixture()
      createContests(30)
      val user = Secured.inCurrentContest(memberOf("ann@example.com", 10L -> "admin", 30L -> "jury"), Some("10"))
      var queries = Seq.empty[Seq[Long]]
      val roles = Secured.deniedRoles(user, Secured.Denial.round(round, Secured.ViewerRoles),
        ids => { queries :+= ids; Secured.contestsByIds(ids) })

      queries.map(_.toSet) === Seq(Set(10L, 30L))
      roles must beLike { case Secured.DeniedRoles.OutsideContests(contests, false) =>
        contests.map(c => c.contest.getId -> c.roles) === Seq(10L -> Set("admin"), 30L -> Set("jury"))
      }
    }
  }
}

/** The contests and rounds of [[DenialContestReasonSpec]] and [[DenialContestReasonDbSpec]]. */
private[http] object DenialContestReasonFixture extends TestDb {

  /** Contests 10 and 20, each with an open round; the round of 20. */
  def fixture(): Round = {
    createContests(10, 20)
    TestData.insertRound(Round(None, 1, Some("Round of ten"), 10, active = true))
    TestData.insertRound(Round(None, 1, Some("Round of twenty"), 20, active = true))
  }
}
