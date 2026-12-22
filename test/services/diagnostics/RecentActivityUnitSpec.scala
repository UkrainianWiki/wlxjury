package services.diagnostics

import org.specs2.mutable.Specification
import play.api.libs.json.Json
import scalikejdbc.AutoSession
import services.diagnostics.ContestHealth.Outcome
import services.diagnostics.RecentActivity.{ContestActivity, JobFact, RoundChange}
import services.jobs.Job

import java.time.Instant

/** [[RecentActivity]]'s rules without a database: which jobs a later one of their kind and subject supersedes
  * ([[RecentActivity.facts]]), a contest's outcome from its jobs ([[RecentActivity.outcome]]), the contests' order
  * ([[RecentActivity.ordered]]), and the window's bounds. Jobs, times and expected outcomes are stated here. That
  * the report and the endpoint use them (one check per call site) is `DiagnosticsApiSpec`'s "list the window's
  * contests": a superseded import, a contest with a job running past the setting's 30 minutes, and the order of
  * three contests whose jobs came the other way round.
  */
class RecentActivityUnitSpec extends Specification {
  sequential

  private val Now = Instant.parse("2026-12-18T12:00:00Z")
  private def minutesAgo(m: Long): Instant = Now.minusSeconds(m * 60)

  private def job(id: Long, status: String = "done", kind: String = "image_import", contestId: Option[Long] = Some(1L),
      subjectType: Option[String] = Some("contest"), subjectId: Option[Long] = Some(1L),
      createdAt: Instant = minutesAgo(120), finishedAt: Option[Instant] = None): Job =
    Job(id, kind, contestId, subjectType, subjectId, None, status, Json.obj(), Json.obj(), None, None, None, None, 0,
      None, None, createdAt, None, None, finishedAt, None)

  private def outcome(facts: JobFact*): Outcome = RecentActivity.outcome(facts, slowMinutes = 30, now = Now)
  private def fact(j: Job, superseded: Boolean = false) = JobFact(j, superseded)

  private def activity(contestId: Long, outcome: Outcome, jobs: Seq[Job] = Nil,
      rounds: Seq[Instant] = Nil): ContestActivity =
    ContestActivity(None, contestId, jobs.map(fact(_)),
      rounds.zipWithIndex.map { case (at, i) => RoundChange(100L + i, contestId, i + 1L, "active", at) }, outcome)

  "the window" should {

    "be an hour to 30 days, 24 hours by default, at most 500 jobs and round changes read" in {
      (RecentActivity.MinHours === 1) and (RecentActivity.MaxHours === 720) and
        (RecentActivity.DefaultHours === 24) and (RecentActivity.Limit === 500)
    }

    "refuse a report out of it before reading anything" in {
      (RecentActivity.report(0, 30)(AutoSession) must throwA[IllegalArgumentException]) and
        (RecentActivity.report(721, 30)(AutoSession) must throwA[IllegalArgumentException])
    }
  }

  "a job" should {

    "be superseded by a later job (a higher id) of its kind and subject, the order kept" in {
      RecentActivity.facts(Seq(job(3), job(1), job(2))).map(f => f.job.id -> f.superseded) ===
        Seq(3L -> false, 1L -> true, 2L -> true)
    }

    "not be superseded by a job of another kind, contest, subject type or subject" in {
      val others = Seq(job(2, kind = "round_distribution"), job(3, contestId = Some(2L)),
        job(4, subjectType = Some("round")), job(5, subjectId = Some(9L)), job(6, contestId = None))
      RecentActivity.facts(job(1) +: others).map(_.superseded) === Seq.fill(6)(false)
    }

    "be superseded by a later one of no contest and no subject, as of any other subject" in {
      RecentActivity.facts(Seq(job(1, contestId = None, subjectType = None, subjectId = None),
        job(2, contestId = None, subjectType = None, subjectId = None)))
        .map(_.superseded) === Seq(true, false)
    }

    "give none for none" in {
      RecentActivity.facts(Nil) must beEmpty
    }
  }

  "a contest's outcome" should {

    "pass with no jobs, done ones, or ones queued or running less than 30 minutes" in {
      (outcome() === Outcome.Pass) and (outcome(fact(job(1)), fact(job(2, createdAt = minutesAgo(600)))) ===
        Outcome.Pass) and (outcome(fact(job(1, "queued", createdAt = minutesAgo(29)))) === Outcome.Pass) and
        (outcome(fact(job(1, "running", createdAt = Now.minusSeconds(30 * 60 - 1)))) === Outcome.Pass)
    }

    "warn of a job queued or running 30 minutes or more" in {
      (outcome(fact(job(1, "queued", createdAt = minutesAgo(30)))) === Outcome.Warn) and
        (outcome(fact(job(1, "running", createdAt = minutesAgo(600)))) === Outcome.Warn)
    }

    "fail on a failed job no later one of its subject followed" in {
      outcome(fact(job(1, "failed"))) === Outcome.Fail
    }

    "note a failed job a later one followed, and a cancelled one" in {
      (outcome(fact(job(1, "failed"), superseded = true)) === Outcome.Info) and
        (outcome(fact(job(1, "cancelled"))) === Outcome.Info) and
        (outcome(fact(job(1, "cancelled"), superseded = true)) === Outcome.Info)
    }

    "be the worst of its jobs" in {
      val failed = fact(job(1, "failed"))
      val slow = fact(job(2, "running", createdAt = minutesAgo(60)))
      val noted = fact(job(3, "failed"), superseded = true)
      (outcome(noted, slow, failed, fact(job(4))) === Outcome.Fail) and (outcome(noted, slow) === Outcome.Warn) and
        (outcome(fact(job(4)), noted) === Outcome.Info)
    }
  }

  "the contests" should {

    "come the worst first" in {
      RecentActivity.ordered(Seq(activity(1, Outcome.Pass), activity(2, Outcome.Info), activity(3, Outcome.Fail),
        activity(4, Outcome.Warn)))
        .map(_.contestId) === Seq(3L, 4L, 2L, 1L)
    }

    "then the latest activity first: a job's end, else its start, or a round's change; none last" in {
      val ended = activity(1, Outcome.Pass,
        jobs = Seq(job(1, createdAt = minutesAgo(300),
          finishedAt = Some(minutesAgo(10)))))
      val started = activity(2, Outcome.Pass, jobs = Seq(job(2, "running", createdAt = minutesAgo(20))))
      val changed = activity(3, Outcome.Pass, rounds = Seq(minutesAgo(90), minutesAgo(5)))
      val older = activity(4, Outcome.Pass,
        jobs = Seq(job(3, createdAt = minutesAgo(30),
          finishedAt = Some(minutesAgo(25)))),
        rounds = Seq(minutesAgo(400)))
      val none = activity(5, Outcome.Pass)
      RecentActivity.ordered(Seq(none, older, started, ended, changed)).map(_.contestId) === Seq(3L, 1L, 2L, 4L, 5L)
    }

    "then by the contest's id" in {
      val at = Seq(job(1, finishedAt = Some(minutesAgo(10))))
      RecentActivity.ordered(Seq(activity(7, Outcome.Warn, at), activity(3, Outcome.Warn, at),
        activity(5, Outcome.Warn, at)))
        .map(_.contestId) === Seq(3L, 5L, 7L)
    }

    "be none for none" in {
      RecentActivity.ordered(Nil) must beEmpty
    }
  }
}
