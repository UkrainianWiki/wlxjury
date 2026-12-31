package controllers
package site.http

import controllers.site.http.DenialContestReasonFixture.fixture
import db.scalikejdbc.{Round, TestDb}
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.TestData.memberOf
import testkit.Unique
import ua.org.wikimedia.wlx.jury.ContestJury

import java.util.regex.Pattern

/** The roles a denial of a page of a contest the account has no role in lists, on the database, without the Play app:
  * the account's contests loaded in one query. The examples that render the denial page stay in
  * [[DenialContestReasonSpec]].
  */
class DenialContestReasonDbSpec extends ScopedDbSpec {

  "the denial page's roles" should {
    "load the account's contests in one query" in {
      val f = fixture()
      val third = newContest()
      val user = Secured.inCurrentContest(memberOf(Unique.email("ann"), f.own.getId -> "admin", third.getId -> "jury"),
        Some(f.own.getId.toString))
      var queries = Seq.empty[Seq[Long]]
      val roles = Secured.deniedRoles(user, Secured.Denial.round(f.round, Secured.ViewerRoles),
        ids => { queries :+= ids; Secured.contestsByIds(ids) })

      queries.map(_.toSet) === Seq(Set(f.own.getId, third.getId))
      roles must beLike { case Secured.DeniedRoles.OutsideContests(contests, false) =>
        contests.map(c => c.contest.getId -> c.roles) === Seq(f.own.getId -> Set("admin"), third.getId -> Set("jury"))
      }
    }
  }
}

/** The contests and rounds of [[DenialContestReasonSpec]] and [[DenialContestReasonDbSpec]]. */
private[http] object DenialContestReasonFixture extends TestDb {

  /** The account's contest, another contest and the other's round ([[fixture]]). */
  final case class Fixture(own: ContestJury, other: ContestJury, round: Round)

  /** Two contests, each with an open round; the round is the other's. */
  def fixture(): Fixture = {
    val Seq(own, other) = newContests(2)
    TestData.insertRound(Round(None, 1, Some("Round of ten"), own.getId, active = true))
    Fixture(own, other, TestData.insertRound(Round(None, 1, Some("Round of twenty"), other.getId, active = true)))
  }

  /** The contest as the denial page names it: its name, year and country. */
  def label(contest: ContestJury): String = s"${contest.name} ${contest.year} in ${contest.country}"

  /** Whether the page names the contest: its name not followed by another digit (`contest-2` is not in `contest-20`). */
  def names(html: String, contest: ContestJury): Boolean =
    s"${Pattern.quote(contest.name)}(?!\\d)".r.findFirstIn(html).isDefined
}
