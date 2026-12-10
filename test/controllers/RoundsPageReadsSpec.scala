package controllers

import db.scalikejdbc._
import flow.Phase
import play.api.libs.json.Json
import play.api.test.PlaySpecification
import scalikejdbc._
import services.distribution.{RoundDistributionHandler, RoundJobHold, RoundMembershipHandler, RoundRebalanceHandler,
  RoundStartBlock}
import services.jobs.{Job, JobJdbc}

/** What the Rounds page reads once for all its rounds (docs/db/practices.md §3.6) gives each round what the read of
  * that round alone gives: the latest jobs of each kind, the rounds' matching files, which rounds have jurors, and the
  * start or stop saved while a job holds a round. Over a contest with a round of each phase ([[RoundPhaseFixtures]])
  * and more jobs of several kinds on some of them, created in the same second.
  */
class RoundsPageReadsSpec extends PlaySpecification with PlayTestDb with RoundPhaseFixtures {

  sequential

  private val kinds = RoundDistributionHandler.Kind +: RoundRebalanceHandler.PausingKinds
  private val subject = RoundDistributionHandler.SubjectType

  /** The contest's rounds, one of each phase, with more jobs: ended jobs of each kind on the ready round, a failed
    * distribution and a queued conflicts job on the open one, a job of a kind the page doesn't read and a source
    * preview (another subject type) on the stopped one; every job created at the same time, so that only the id
    * orders them.
    */
  private def rounds(): (PhaseContest, Seq[Round]) = {
    val c = phaseContest()
    val byPhase = Phase.all.map(p => p -> roundIn(c, p)).toMap
    val ready = byPhase(Phase.Ready)
    job(c, ready, RoundRebalanceHandler.Kind, Some("done"), "add" -> c.jurors.head.getId)
    job(c, ready, RoundMembershipHandler.Kind, Some("failed"), "roundId" -> ready.getId)
    job(c, ready, services.distribution.RoundConflictsHandler.Kind, Some("done"))
    job(c, ready, RoundDistributionHandler.Kind, Some("done"), "mode" -> RoundDistributionHandler.Mode.Fill)
    job(c, ready, RoundRebalanceHandler.Kind, Some("cancelled"), "add" -> c.jurors.last.getId)
    val open = byPhase(Phase.Open)
    job(c, open, RoundDistributionHandler.Kind, Some("failed"), "mode" -> RoundDistributionHandler.Mode.Fill)
    job(c, open, services.distribution.RoundConflictsHandler.Kind, None)
    val stopped = byPhase(Phase.Stopped)
    job(c, stopped, "round_image_check", Some("done"))
    previewJob(c, stopped)
    DB.autoCommit { implicit s => sql"UPDATE job SET created_at = '2026-01-01 00:00:00'".update() }
    (c, Round.findByContest(c.id))
  }

  "the rounds' latest jobs" should {

    "be read in one statement, each round's latest of each kind by id, as one read per kind gives them" in {
      testDbApp { _ =>
        val (_, rs) = rounds()
        val ids     = rs.flatMap(_.id)
        val perKind = kinds.map(k => k -> JobJdbc.latestBySubjects(k, subject, ids)).toMap
        val oneRead = RoundStartBlock.latestByKind(ids)
        val ofTwo   = JobJdbc.latestBySubjectsOfKinds(Seq(RoundRebalanceHandler.Kind, RoundMembershipHandler.Kind), subject, ids)
        (rs.size === 15) and (perKind.values.map(_.size).sum must be_>(rs.size)) and
          (oneRead === perKind) and
          (RoundStartBlock.latestOf(oneRead) === RoundStartBlock.latestOf(perKind)) and
          (ofTwo === perKind.filter { case (k, _) => k == RoundRebalanceHandler.Kind || k == RoundMembershipHandler.Kind }) and
          (RoundStartBlock.latestByKind(Nil) === kinds.map(_ -> Map.empty[Long, Job]).toMap)
      }
    }
  }

  "the rounds' matching files" should {

    "be read in one statement, by round and status, as the read of each round gives them" in {
      testDbApp { _ =>
        val (_, rs) = rounds()
        val ids = rs.flatMap(_.id)
        // a file of the open round disqualified, one deleted: three statuses
        DB.autoCommit { implicit s =>
          val open = rs.find(_.active).get.getId
          sql"UPDATE round_image SET status = ${RoundImageJdbc.Status.Dq} WHERE round_id = $open ORDER BY page_id LIMIT 1".update()
          sql"UPDATE round_image SET status = ${RoundImageJdbc.Status.Deleted} WHERE round_id = $open ORDER BY page_id DESC LIMIT 1".update()
        }
        val each = ids.map(id => id -> RoundImageJdbc.statusCounts(id)).filter(_._2.nonEmpty).toMap
        (each.values.exists(_.size == 3) must beTrue) and (RoundImageJdbc.statusCountsOf(ids) === each) and
          (RoundImageJdbc.statusCountsOf(Nil) === Map.empty)
      }
    }
  }

  "which rounds have jurors" should {

    "be read in one statement, as User.findRoundJurors says it of each round, and offer \"Find the matching files again\" as each round's own read does" in {
      testDbApp { _ =>
        val (c, rs) = rounds()
        // a cancelled creation with an active juror, an unfinished one with a stopped juror only
        val cancelled = roundIn(c, Phase.CreationCancelled)
        cancelled.addUsers(Seq(RoundUser(cancelled.getId, c.jurors.head.getId, "jury", active = true)))
        val incomplete = roundIn(c, Phase.CreationIncomplete)
        incomplete.addUsers(Seq(RoundUser(incomplete.getId, c.jurors.head.getId, "jury", active = false)))
        val all  = Round.findByContest(c.id)
        val ids  = all.flatMap(_.id)
        val each = ids.filter(id => User.findRoundJurors(id).nonEmpty).toSet
        val dist = JobJdbc.latestBySubjects(RoundDistributionHandler.Kind, subject, ids)
        val offered = all.filter(RoundStartBlock.mayFindFilesAgain(_)).flatMap(_.id).toSet
        (each.size must be_>(0)) and (ids.toSet -- each must not(beEmpty)) and
          (User.roundsWithJurors(ids) === each) and (User.roundsWithJurors(Nil) === Set.empty) and
          (offered must contain(incomplete.getId)) and (offered must not(contain(cancelled.getId))) and
          (RoundStartBlock.mayFindFilesAgainOf(all, dist) === offered)
      }
    }
  }

  "the rounds held by a job of their own" should {

    "be read with each one's saved start or stop in one statement, as each round's own read gives it" in {
      testDbApp { _ =>
        val (c, _) = rounds()
        // three more rounds held stopped: a stop saved during the job, a start saved during it, a stop saved before it
        val held = Seq.fill(3)(roundIn(c, Phase.HeldStopped))
        def entry(r: Round, path: String) = DB.localTx { implicit s =>
          ContestChangeJdbc.create(c.contest.id, None, c.admin.getId, ContestChangeJdbc.RoundChanged,
            detail = Json.obj("round" -> r.getId, "number" -> r.number, "path" -> path))
        }
        DB.autoCommit { implicit s =>
          sql"UPDATE job SET created_at = '2026-01-01 00:00:00' WHERE subject_id = ${held(2).getId}".update()
        }
        entry(held(0), RoundChanges.Path.StopDuringJob)
        entry(held(1), RoundChanges.Path.StopDuringJob)
        entry(held(1), RoundChanges.Path.StartDuringJob)
        entry(held(2), RoundChanges.Path.StopDuringJob)
        DB.autoCommit { implicit s =>
          sql"UPDATE contest_change SET created_at = '2025-12-31 00:00:00' WHERE JSON_EXTRACT(detail, '$$.round') = ${held(2).getId}".update()
        }
        val all     = Round.findByContest(c.id)
        val latest  = RoundStartBlock.latestJobs(all.flatMap(_.id))
        val holds   = RoundJobHold.of(all, latest)
        // each held round's job: the active one on its key, as the read of before found it (JobJdbc.activeByDedupeKey)
        val onKey   = holds.keys.map(id => id -> JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(id)).map(_.id)).toMap
        (holds.map { case (id, h) => id -> Option(h.job.id) } === onKey) and (holds.size === 5) and
          (held.map(r => holds(r.getId).savedStop) === Seq(true, false, false)) and
          (held.map(r => holds(r.getId).afterKey) === Seq(RoundJobHold.AfterStoppedKey, RoundJobHold.AfterStaysStoppedKey,
            RoundJobHold.AfterStaysStoppedKey))
      }
    }

    "take the job holding a round from its key, in one read, where the round's latest job is not that one" in {
      testDbApp { _ =>
        val c = phaseContest()
        // held open by a juror's add (an active job on its key), then a newer job of a pausing kind with no key, ended:
        // the round's latest job, not the one holding it
        val r      = roundIn(c, Phase.HeldOpen)
        val holder = JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(r.getId)).get
        val newer  = DB.autoCommit { implicit s =>
          val id = JobJdbc.insert(services.jobs.NewJob(RoundRebalanceHandler.Kind, c.contest.id, Some(subject), r.id,
            dedupeKey = None, params = Json.obj("add" -> c.jurors.last.getId), createdBy = c.admin.id), owner = None)
          sql"UPDATE job SET status = 'done' WHERE id = $id".update()
          id
        }
        val rounds = Round.findByContest(c.id)
        val latest = RoundStartBlock.latestJobs(rounds.flatMap(_.id))
        val holds  = RoundJobHold.of(rounds, latest)
        (latest.get(r.getId).map(_.id) must beSome(newer)) and (newer must be_>(holder.id)) and
          (holds.keySet === Set(r.getId)) and (holds(r.getId).job.id === holder.id) and (holds(r.getId).open must beTrue) and
          (holds(r.getId).whatKey === RoundJobHold.AddKey) and (holds(r.getId).savedStop must beFalse)
      }
    }
  }
}
