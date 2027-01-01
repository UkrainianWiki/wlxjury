package controllers
package site

import controllers.site.JurorContestsFixture.{member, openRound}
import db.scalikejdbc.{Round, RoundUser, TestDb, User, UserContestJdbc}
import scalikejdbc.{DB, SQL}
import services.GalleryService
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique

/** A juror who keeps a past year's membership ([[JurorContests]]) on the database, without the Play app: the contests
  * with a round open to a juror, and an organizer's closed rounds. The examples that send a request stay in
  * [[JurorContestsSpec]].
  */
class JurorContestsDbSpec extends ScopedDbSpec {

  "the contests with an open round" should {
    "be those with an active, not distributing round where the juror is active" in {
      val Seq(open, stopped, jurorStopped, distributing, noRound) = newContests(5)
      val juror = member(Unique.email("juror"), open.getId -> "jury")
      openRound(open.getId, juror)
      openRound(stopped.getId, juror, active = false)
      openRound(jurorStopped.getId, juror, jurorActive = false)
      openRound(distributing.getId, juror, distributing = true)
      (Round.contestsWithOpenRound(juror.getId,
        Seq(open, stopped, jurorStopped, distributing, noRound).map(_.getId)) === Set(open.getId)) and
        (Round.contestsWithOpenRound(juror.getId, Nil) === Set.empty[Long])
    }
  }

  "a juror whose rounds are closed now" should {

    "not be listed for an organizer, who sees every round" in {
      val contest = newContest()
      val organizer = member(Unique.email("org"), contest.getId -> "organizer")
      openRound(contest.getId, organizer, active = false)
      GalleryService.closedRounds(
        Secured.inCurrentContest(User.findById(organizer.getId).get, Some(contest.getId.toString))) must beEmpty
    }
  }
}

/** The accounts and rounds of [[JurorContestsSpec]] and [[JurorContestsDbSpec]]. */
private[site] object JurorContestsFixture extends TestDb {

  def member(email: String, memberships: (Long, String)*): User = {
    val (firstContest, firstRole) = memberships.head
    val created = TestData.createAccount(User(email, email, None, Set(firstRole), Some("hash"), Some(firstContest)))
    memberships.tail.foreach { case (contest, role) => TestData.addMembership(created.getId, contest, role) }
    created
  }

  /** A round of the contest open to the juror (or with the juror stopped, `jurorActive` false). */
  def openRound(contestId: Long, juror: User, active: Boolean = true, jurorActive: Boolean = true,
      distributing: Boolean = false): Round = {
    val round = TestData.insertRound(Round(None, 1, contestId = contestId, active = active))
    TestData.addRoundUsers(round, Seq(RoundUser(round.getId, juror.getId, "jury", active = jurorActive)))
    if (distributing)
      DB.autoCommit(implicit s =>
        SQL("UPDATE round SET distributing = TRUE WHERE id = ?")
          .bind(round.getId).update.apply())
    round
  }
}
