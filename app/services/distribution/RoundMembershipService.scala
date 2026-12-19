package services.distribution

import db.scalikejdbc.ContestChangeJdbc
import db.scalikejdbc.{PoolTxRunner, Round, RoundChanges, User, WriteTx}
import org.intracer.wmua.cmd.DistributeImages
import play.api.Logging
import play.api.libs.json.Json
import play.api.libs.json.{JsBoolean, JsNumber, JsObject}
import scalikejdbc.DBSession
import services.RoundLineage
import services.jobs.JobStatus
import services.jobs.{Job, JobJdbc, JobScheduler, NewJob, Progress}

import javax.inject.Inject

/** Applies a previewed source or filter change to a distributed round (R4 PR A1,
  * docs/plans/2026-11-30-round-membership-apply.md §2): queues a [[RoundMembershipHandler]] job. A1 has no route:
  * A2's POST calls [[applySourceEdit]] after its own authorization (the round's contest's admins and root, as the
  * preview's POST: `Secured.realAdminOf`).
  */
class RoundMembershipService @Inject() (jobs: JobScheduler) extends Logging {

  import RoundMembershipHandler._
  import RoundMembershipService._

  /** Queues the apply of the preview `previewJobId` to round `roundId` by `user`, in one transaction that locks the
    * round with its previous rounds (stored and proposed), the rounds it leaves out and those leaving it out, in id
    * order (as a distribution's queueing, `RoundService.enqueueOrFail`). Refused, nothing written
    * ([[RoundMembershipHandler.refusal]], then): a reason not given or longer than
    * [[RoundMembershipHandler.ReasonMaxLength]] (trimmed; stored as the change log's comment, never logged); a
    * preview with voted removals and no `voted` choice; added files and jurors that can't take them
    * ([[DistributeImages.checkJury]]); the round's latest source edit failed after saving its change
    * ([[RoundMembershipHandler.HalfAppliedKey]]: its Retry finishes it first). Without voted removals `voted` is
    * `keep` whatever is given.
    *
    * @param voted [[RoundMembershipHandler.Voted]]: what happens to the voted files that leave
    * @param alsoToContest the round's "Also add these files to the contest's files" (V123, the workflow review's Q7a)
    *              as the apply form posts it, saved with the change (on only for a File list or a Commons category
    *              source); None: kept as it is
    */
  def applySourceEdit(user: User, roundId: Long, previewJobId: Long, voted: Option[String], reason: String,
      alsoToContest: Option[Boolean] = None): Outcome = {
    val text = Option(reason).map(_.trim).getOrElse("")
    if (text.isEmpty || text.length > ReasonMaxLength) return Refused(ReasonKey)
    if (voted.exists(v => !Voted.All.contains(v))) return Refused(VotedChoiceKey)
    try {
      val (job, summary) = WriteTx.write { implicit session =>
        queue(user, roundId, previewJobId, voted, text, alsoToContest)
      }
      // ids and counts only: never the reason
      logger.info(s"round_membership_queued roundId=$roundId jobId=${job.id} previewJobId=$previewJobId " +
        s"accountId=${user.getId} $summary")
      jobs.started(job.id)
      Started(PoolTxRunner.read(implicit s => JobJdbc.findById(job.id)).getOrElse(job))
    } catch {
      case RefusedBy(outcome) => outcome
    }
  }

  /** Root's Abandon (the maintainer's decision of 2026-11-30): a source edit that failed after saving its change and
    * can't be retried ([[RoundMembershipHandler.retryPossible]] false), or whose failure would repeat
    * ([[RoundMembershipHandler.lastResort]]: in its final check, a crash, its attempts exhausted), ends as Cancelled,
    * with a note in its state (`abandonedBy`) and a change log entry (path `source_edit_abandoned`, the reason its
    * comment): the change stays partly applied, the files it removed stay `dq` (`source`) with their votes aside,
    * to be put back on request (PR B); the round's source versions past the three kept are pruned, as its Done would
    * have. The round's half-applied refusals end with it. Root only; the reason as for an apply, never logged. Lock
    * order: `job`, then the round(s), then `round_source`, then `contest_change`.
    */
  def abandon(user: User, jobId: Long, reason: String): Outcome = {
    val text = Option(reason).map(_.trim).getOrElse("")
    if (!(user.isRoot || user.hasRole(User.ROOT_ROLE))) return Refused(AbandonRootKey)
    if (text.isEmpty || text.length > ReasonMaxLength) return Refused(ReasonKey)
    try {
      val job = WriteTx.write { implicit session =>
        def refuse(key: String, args: Seq[String] = Nil): Nothing = throw RefusedBy(Refused(key, args))
        val job = JobJdbc.lock(jobId).filter(RoundJobGate.abandonOffered).getOrElse(refuse(AbandonNotKey))
        if (job.kind != Kind) abandonQuorum(user, job, text)(session, refuse)
        else {
          val st = RoundMembershipHandler.stateOf(job)
          val roundId = RoundMembershipHandler.roundIdOf(job)
          Round.lock((st.frozen :+ roundId).distinct.sorted)
          val round = Round.findById(roundId).getOrElse(refuse(AbandonNotKey))
          // a last resort whatever a Retry would find: a failure that repeats (its final check, a step that crashes,
          // a job given up after its attempts)
          if (!RoundMembershipHandler.lastResort(job) && RoundMembershipHandler.retryPossible(job, round))
            refuse(AbandonRetryKey, Seq(round.number.toString))
          // nothing frozen, normally: its failure released the rounds
          Round.release(st.frozen, close = false)
          // the versions its Done would have pruned (round, then `round_source`)
          RoundSourceSnapshot.retain(roundId)
          val extra = JsObject(Seq("job" -> JsNumber(job.id),
            "abandoned" -> JsBoolean(true), "left" -> JsNumber(st.counts.left)))
          RoundChanges.logged(roundId, user.id, ContestChangeJdbc.RoundFiltersReapplied,
            RoundChanges.Path.SourceEditAbandoned, extra = extra, comment = Some(text))(())
          // the lists only its "remove" read trimmed to their counts, as at Done: an abandoned job never runs again
          JobJdbc.update(job.id, JobStatus.Cancelled,
            Json.toJsObject(st.copy(frozen = Nil, abandonedBy = user.id, removals = Removals(count = st.removals.count),
              unvotedAtCommit = Removals(count = st.unvotedAtCommit.count),
              recheck = st.recheck.withoutRankings)),
            JobScheduler.progressOf(job), job.error)
        }
        job
      }
      jobs.handler(job.kind).foreach(_.forget(jobId))
      val what = if (job.kind == Kind) "round_membership_abandoned" else "round_quorum_abandoned"
      logger.info(s"$what roundId=${job.subjectId.getOrElse(0L)} jobId=$jobId accountId=${user.getId}")
      Started(PoolTxRunner.read(implicit s => JobJdbc.findById(jobId)).getOrElse(job))
    } catch {
      case RefusedBy(outcome) => outcome
    }
  }

  /** [[abandon]] of a quorum change (R5, docs/plans/2026-11-30-round-quorum.md §3): refused while its Retry is
    * possible ([[RoundRebalanceHandler.quorumRetryPossible]]) unless its failure would repeat
    * ([[RoundRebalanceHandler.quorumLastResort]], the source edit's rule); else Cancelled with
    * `abandonedBy`, and a change log entry (path `quorum_abandoned`, the reason its comment): the new N stays saved,
    * the tasks as the job left them. Lock order: `job` (held), the round, `contest_change`.
    */
  private def abandonQuorum(user: User, job: Job, text: String)(implicit session: DBSession,
      refuse: (String, Seq[String]) => Nothing): Unit = {
    val st = RoundRebalanceHandler.quorumStateOf(job)
    val roundId = RoundRebalanceHandler.roundIdOf(job)
    Round.lock((st.frozen :+ roundId).distinct.sorted)
    val round = Round.findById(roundId).getOrElse(refuse(AbandonNotKey, Nil))
    // the source edit's last-resort rule ([[RoundRebalanceHandler.quorumLastResort]])
    if (!RoundRebalanceHandler.quorumLastResort(job) && RoundRebalanceHandler.quorumRetryPossible(job, round))
      refuse(RoundQuorum.AbandonRetryKey, Seq(round.number.toString))
    Round.release(st.frozen, close = false)
    val extra = Json.obj("job" -> job.id, "abandoned" -> true, "added" -> st.added, "removed" -> st.removed)
    RoundChanges.logged(roundId, user.id, ContestChangeJdbc.RoundChanged,
      RoundChanges.Path.QuorumAbandoned,
      extra = extra, comment = Some(text))(())
    JobJdbc.update(job.id, JobStatus.Cancelled,
      Json.toJsObject(st.copy(frozen = Nil, abandonedBy = user.id)), JobScheduler.progressOf(job), job.error)
  }

  private def queue(user: User, roundId: Long, previewJobId: Long, voted: Option[String], reason: String,
      alsoToContest: Option[Boolean])(implicit session: DBSession): (Job, String) = {
    def refuse(key: String, args: Seq[String] = Nil): Nothing = throw RefusedBy(Refused(key, args))
    val round = Round.findById(roundId).getOrElse(refuse(PreviewKey))
    val pv = JobJdbc.findById(previewJobId).filter(_.subjectId.contains(roundId)).getOrElse(refuse(PreviewKey))
    val proposed = SourcePreview.proposedOf(pv, round)
    val rounds = Round.findByContest(round.contestId)
    val linked = RoundLineage.links(round, rounds).next ++ RoundLineage.excluders(round, rounds)
    Round.lock((round.previousIds ++ proposed.previousIds ++ round.excludeRounds ++ proposed.excludeRounds ++
      linked.flatMap(_.id) :+ roundId).distinct.sorted)
    // read again under the locks
    val fresh = Round.findById(roundId).getOrElse(refuse(PreviewKey))
    val preview = JobJdbc.findById(previewJobId).getOrElse(refuse(PreviewKey))
    // its latest source edit failed after saving its change: that one is retried first
    RoundJobGate.halfApplied(roundId).foreach(j => refuse(RoundJobGate.keyOf(j), Seq(fresh.number.toString)))
    RoundMembershipHandler.refusal(fresh, preview, SourcePreview.proposedOf(preview, fresh), stale = true)
      .foreach(e => refuse(e.key, e.args))
    val st = SourcePreview.stateOf(preview)
    // the voted files leaving, the filters' and the upload dates' (design D, step 5, part 3): one choice for them all
    val votedRemovals = st.diff.votedRemovals
    if (votedRemovals > 0 && voted.isEmpty) refuse(VotedChoiceKey)
    // files to add (or left out as not checked yet, which the apply's lookup may take): its jurors take them
    if (st.diff.count(SourcePreview.Category.Added) > 0 || st.unchecked > 0)
      try DistributeImages.checkJury(fresh, User.distributionJurors(roundId))
      catch { case _: IllegalArgumentException => refuse(JuryKey, Seq(fresh.number.toString)) }
    // no voted removal: nothing to disqualify, whatever was posted
    val choice = if (votedRemovals == 0) Voted.Keep else voted.getOrElse(Voted.Keep)
    // "Also add these files to the contest's files" (V123) as saved with the change: on only for the proposed source a
    // File list or a Commons category; turned on now, the follow-up's search links the round's files already in it
    val toContest = alsoToContest.map(_ && SourcePreview.sourceModeOf(preview).exists(RoundSourceSnapshot.Checked))
    val toContestParams = toContest.fold(Json.obj())(on =>
      Json.obj(AlsoToContestParam -> on,
        AlsoToContestOnParam -> (on && !fresh.alsoToContest)))
    val job = jobs.enqueue(NewJob(
      kind = Kind,
      contestId = Some(fresh.contestId),
      subjectType = Some(RoundDistributionHandler.SubjectType),
      subjectId = Some(roundId),
      dedupeKey = Some(RoundDistributionHandler.dedupeKey(roundId)),
      params = Json.obj("roundId" -> roundId, "previewJobId" -> previewJobId, "action" -> Action.SourceEdit,
        "voted" -> choice, "reason" -> reason) ++ toContestParams,
      state = Json.toJsObject(MembershipState()),
      progress = Progress(unit = Some("images")),
      createdBy = user.id
    )) match {
      case Right(j) => j
      case Left(_)  => refuse(BusyKey, Seq(fresh.number.toString))
    }
    (job,
      s"before=${st.before} unvoted=${st.diff.count(SourcePreview.Category.Unvoted)} voted=$votedRemovals " +
        s"outside=${st.diff.count(SourcePreview.Category.Outside)} " +
        s"votedChoice=$choice added=${st.diff.count(SourcePreview.Category.Added)}" +
        toContest.fold("")(on => s" alsoToContest=$on"))
  }
}

object RoundMembershipService {

  /** What [[RoundMembershipService.applySourceEdit]] did. */
  sealed trait Outcome
  final case class Started(job: Job) extends Outcome

  /** Refused, nothing written: a message key and its arguments. */
  final case class Refused(key: String, args: Seq[String] = Nil) extends Outcome

  private final case class RefusedBy(outcome: Outcome) extends RuntimeException(null, null, false, false)
}
