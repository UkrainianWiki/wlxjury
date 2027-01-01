package db.scalikejdbc.round

import db.scalikejdbc.{AccountJoinJdbc, Round}
import play.api.libs.json.Json
import scalikejdbc._
import services.distribution.{RoundDistributionHandler, RoundRebalanceHandler}
import services.jobs.{JobJdbc, NewJob}
import testkit.{ScopedDbSpec, TestData}

/** What holds a round back from an account join's step ([[AccountJoinJdbc.roundBusy]]): each cause alone. */
class RoundBusySpec extends ScopedDbSpec {

  private def newRound(): Round = {
    val contest = TestData.insertContest("Wiki Loves Earth", 2026, "Nepal")
    TestData.insertRound(Round(None, 1, Some("First"), contest.getId))
  }

  /** A queued job that adds a juror, holding the round's key. */
  private def holdingJob(round: Round): Long =
    JobJdbc.insert(
      NewJob(RoundRebalanceHandler.Kind, contestId = Some(round.contestId),
        subjectType = Some(RoundDistributionHandler.SubjectType), subjectId = round.id,
        dedupeKey = Some(RoundDistributionHandler.dedupeKey(round.getId)), params = Json.obj("add" -> 0)),
      owner = None)

  "a round" should {
    "be busy while a job holds its key, no longer when the job has ended, and never for another round's" in {
      val (held, other) = (newRound(), newRound())
      val job = holdingJob(held)
      val queued = AccountJoinJdbc.roundBusy(held.getId)
      val others = AccountJoinJdbc.roundBusy(other.getId)
      sql"UPDATE job SET status = 'failed' WHERE id = $job".update()
      (queued must beTrue) and (others must beFalse) and (AccountJoinJdbc.roundBusy(held.getId) must beFalse)
    }

    "be busy while it is frozen, without a job" in {
      val round = newRound()
      sql"UPDATE round SET freeze_count = 1 WHERE id = ${round.getId}".update()
      AccountJoinJdbc.roundBusy(round.getId) must beTrue
    }
  }
}
