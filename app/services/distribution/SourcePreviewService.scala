package services.distribution

import db.scalikejdbc.{PoolTxRunner, Round, WriteTx}
import play.api.Logging
import play.api.libs.json.Json
import scalikejdbc.DBSession
import services.RoundService
import services.SettingsHash
import services.jobs.{Job, JobJdbc, JobScheduler, NewJob, Progress}

import javax.inject.Inject

/** Starts a source preview of a distributed round (R2b plan §3, "Gate"), after the caller has validated
  * the proposed settings (writing nothing): first an earlier failed preview of the round is cancelled,
  * in its own transaction, as Cancel does ([[JobScheduler.cancelOrRefuse]]: never under the round's lock,
  * on which it would wait through a second connection); then the queueing transaction locks only the
  * round and queues the job, refused (nothing queued) while a job of the round's distribution key is
  * active (fill, distribute, rebalance, reassign), and answering with the running preview while one is
  * queued or running. Authorization is the caller's: the round's contest's admins and root.
  *
  * Proposed versions (R2b PR 2, V120): the queueing transaction deletes the round's earlier proposed version (a
  * round keeps at most one) and, for a list, writes the new one, its lines pending, with the new job's id. Lock
  * order: `round`, then the job's insert, then `round_source` (the delete, then the insert and its lines).
  */
class SourcePreviewService @Inject() (jobs: JobScheduler) extends Logging {

  import SourcePreviewService._

  /** Queues the preview of `proposed` (the stored round with the posted filters and upload-date rule, canonical and
    * validated) with the source `sourceMode` (a list's text `list`, validated), by `by`. `toContest`: the edit page's
    * "Also add these files to the contest's files" for a File list or Commons category, carried with the proposed
    * change (its apply saves it; None: the round's setting kept).
    */
  def start(proposed: Round, sourceMode: String, by: Option[Long], list: Option[String] = None,
      toContest: Option[SourcePreview.ToContest] = None): Outcome = {
    val roundId = proposed.getId
    // step 2: the round's earlier failed preview cancelled (its own transaction, its proposed list deleted by
    // its Cancel); the one write a POST refused in step 3 may leave
    PoolTxRunner.read(implicit s => SourcePreview.latestPreview(roundId)).filter(_.isFailed).foreach(j =>
      jobs.cancelOrRefuse(j.id, by))
    try {
      val job = WriteTx.write { implicit session => queue(proposed, sourceMode, by, list, toContest) }
      logger.info(s"Round $roundId: source preview queued (job ${job.id}) by user ${by.getOrElse("-")}")
      jobs.started(job.id)
      Started(PoolTxRunner.read(implicit s => JobJdbc.findById(job.id)).getOrElse(job))
    } catch {
      case Refused(outcome) => outcome
    }
  }

  /** Step 3, under the round's lock: read again, still distributed, no job of its distribution key, no
    * preview queued or running (read plainly before the insert, so that the insert never waits on a
    * running job's row through the unique key), then the job.
    */
  private def queue(proposed: Round, sourceMode: String, by: Option[Long], list: Option[String],
      toContest: Option[SourcePreview.ToContest])(implicit session: DBSession): Job = {
    val roundId = proposed.getId
    Round.lock(Seq(roundId))
    val fresh = Round.findById(roundId).filter(SourcePreview.editable).getOrElse(throw Refused(NotEditable))
    JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(roundId)).foreach(j => throw Refused(Busy(j)))
    JobJdbc.activeByDedupeKey(SourcePreview.dedupeKey(roundId)).foreach(j => throw Refused(Running(j)))
    // nor while its latest source edit is half applied (failed after saving its change): its Retry first; the
    // POST shows the refusal's key, as the rounds to leave out's
    RoundJobGate.requireNotHalfApplied(fresh)
    // the proposed filters and upload-date rule on the round as it is now: its conflict-of-interest choice and the rest
    // are its own
    val evaluated = RoundService.withFilters(fresh, proposed).copy(uploadWindow = proposed.uploadWindow)
    def previous(r: Round) = if (r.previousIds.isEmpty) Nil else Round.findByIds(r.contestId, r.previousIds)
    val settings = RoundService.canonicalSettings(evaluated, previous(evaluated), Some(sourceMode))
    val currentSource = DistributionSource.currentSource(roundId)
    val baseMode = currentSource.map(_._2).orElse(RoundSourceSnapshot.legacyMode(fresh))
    val base = SourcePreview.Base(currentSource.map(_._1), baseMode,
      SettingsHash.of(RoundService.canonicalSettings(fresh, previous(fresh), baseMode)))
    jobs.enqueue(NewJob(
      kind = SourcePreview.Kind,
      contestId = Some(fresh.contestId),
      subjectType = Some(SourcePreview.SubjectType),
      subjectId = Some(roundId),
      dedupeKey = Some(SourcePreview.dedupeKey(roundId)),
      params = Json.obj(
        "roundId" -> roundId,
        "sourceMode" -> sourceMode,
        "filters" -> SourcePreview.filtersJson(evaluated),
        "excludeCoi" -> evaluated.excludeCoi,
        // the upload-date rule as posted, its window computed when previewed (the contest's dates as they are then):
        // the apply saves this one, whatever the contest's dates are by then
        "uploadWindow" -> SourcePreview.windowJson(evaluated.uploadWindow),
        // the canonical settings: the rated previous rounds' rules and the rejected-by mode are read from here
        "settings" -> settings,
        "settingsHash" -> SettingsHash.of(settings),
        "base" -> Json.toJson(base),
        // the round's own filters and conflict-of-interest choice when previewed: the page's settings diff, which
        // must still say what the preview proposed once the round changed (an apply of it, a later edit)
        "baseFilters" -> SourcePreview.filtersJson(fresh),
        "baseExcludeCoi" -> fresh.excludeCoi,
        "baseUploadWindow" -> SourcePreview.windowJson(fresh.uploadWindow),
        // "Also add these files to the contest's files" (V123): the round's when previewed, and the one proposed
        "baseAlsoToContest" -> fresh.alsoToContest
      ) ++ toContest.fold(Json.obj())(t => Json.obj("alsoToContest" -> t.on, "alsoToContestConfirmed" -> t.confirmed)),
      state = Json.toJsObject(RoundSourcePreviewHandler.initialState),
      progress = Progress(unit = Some("images")),
      createdBy = by
    )) match {
      case Right(job) =>
        // after the job (round, job, round_source): the earlier proposed version gone, a list's written
        RoundSourceSnapshot.deleteProposed(roundId)
        // a list's with its lines; a Commons category's (R6b) with none: the job lists the category's files
        if (RoundSourceSnapshot.Checked(sourceMode))
          RoundSourceSnapshot.write(roundId, fresh.contestId,
            by.getOrElse(throw new IllegalArgumentException("no account")),
            sourceMode, list, previewJobId = Some(job.id))
        job
      case Left(active) => throw Refused(Running(active))
    }
  }
}

object SourcePreviewService {

  /** What [[SourcePreviewService.start]] did. */
  sealed trait Outcome
  final case class Started(job: Job) extends Outcome

  /** A preview of the round is queued or running already: shown instead. */
  final case class Running(job: Job) extends Outcome

  /** A job of the round's distribution key is active: refused, nothing queued. */
  final case class Busy(job: Job) extends Outcome

  /** The round is no longer distributed (read under its lock): refused. */
  case object NotEditable extends Outcome

  private final case class Refused(outcome: Outcome) extends RuntimeException(null, null, false, false)
}
