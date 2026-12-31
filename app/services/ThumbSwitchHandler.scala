package services

import db.scalikejdbc.{ContestJuryJdbc, ContestThumbSizes, ImageJdbc, PoolTxRunner}
import play.api.Logging
import play.api.libs.json._
import scalikejdbc.DBSession
import services.LocalImageCacheService.{FillCounts, LaneWaitsBeforeFailure, laneBlocked}
import services.jobs._
import ua.org.wikimedia.wlx.jury.{Image, ThumbSizes}

import javax.inject.{Inject, Singleton}
import scala.concurrent.duration._

/** The resume cursor and the figures of a `contest_thumb_switch` job (`job.state`).
  *
  * @param cursor     the last page id a committed step covered
  * @param total      the contest's files when the job started
  * @param done       of those, covered so far
  * @param cached     of [[done]], nothing to do: the standard set filled before, or not a Commons image
  * @param scaled     of [[done]], scaled here from a cached width wide enough
  * @param downloaded of [[done]], downloaded from Wikimedia
  * @param renamed    of [[done]], renamed on Commons: filled under their new name
  * @param deleted    of [[done]], deleted on Commons: marked so, their thumbnails on disk kept
  * @param failed     of [[done]], failed otherwise (logged): a later page view fills them, as any miss
  * @param laneWaits  the steps in a row whose fill waited for the fill lane for their whole time, filling nothing
  *                   ([[LocalImageCacheService.LaneWaitsBeforeFailure]] of them fail the job); 0 again after a step
  *                   that filled
  */
final case class ThumbSwitchState(
    cursor: Long = 0L,
    total: Option[Long] = None,
    done: Long = 0L,
    cached: Long = 0L,
    scaled: Long = 0L,
    downloaded: Long = 0L,
    renamed: Long = 0L,
    deleted: Long = 0L,
    failed: Long = 0L,
    laneWaits: Int = 0
)

object ThumbSwitchState {
  implicit val format: OFormat[ThumbSwitchState] = Json.using[Json.WithDefaultValues].format[ThumbSwitchState]
}

/** What one fetch of a `contest_thumb_switch` job did: the files after the cursor, up to the next cursor, filled.
  *
  * @param found whether the contest is there: a contest deleted meanwhile ends the job, flipping nothing
  * @param laneWait whether its fill waited for the fill lane for the step's whole time and filled nothing
  */
final case class ThumbSwitchChunk(files: Int, counts: FillCounts, nextCursor: Long, last: Boolean,
    total: Option[Long], found: Boolean = true, laneWait: Boolean = false)

/** "Switch to standard sizes" (the own-gallery plan §3.5, Q8, C1): a contest's job of kind `contest_thumb_switch`
  * that fills the standard set of each of the contest's files and then flips the contest to the standard scheme
  * (`contest_jury.thumb_sizes`), which its pages ask for from then on.
  *
  * Each step is [[chunkSize]] files by page id:
  *  1. fetched on the scheduler's fetch lane, outside any transaction: the files read, then their standard sets
  *     filled ([[LocalImageCacheService.fillStandard]]): scaled here from a cached width wide enough, else downloaded
  *     at `wlxjury.thumbs.rate-per-second`; a file's failure is counted, not fatal. The fills of all jobs take turns
  *     in one lane ([[LocalImageCacheService.fill]]): a fill still waiting for it after [[chunkTimeout]] (a prefetch
  *     ahead at Wikimedia's 429s) fills nothing, is logged (`thumb_lane_wait`) and the step is tried again, the job
  *     failed after [[LocalImageCacheService.LaneWaitsBeforeFailure]] such steps in a row (a lane blocked); one that
  *     runs longer than that from when it took the lane fails the step and is stopped, so that a Retry's fill is the
  *     only one asking Wikimedia;
  *  2. written in the step's transaction: the cursor and the figures; after the last files, the flip
  *     ([[ContestJuryJdbc.setThumbSizes]]), its cached scheme dropped once it has committed
  *     ([[ContestThumbSizes.invalidate]], db practices §3.4), and as its follow-up the paced prefetch of the
  *     contest's open rounds for the screen profiles of their jurors ([[ThumbPrefetchHandler.afterSwitch]]).
  *
  * A Cancel or a failure flips nothing: the contest stays as it was, its files filled so far kept (the proxy serves
  * both schemes' widths at all times). A restart resumes at the cursor; a fetch done again fills nothing twice.
  */
@Singleton
class ThumbSwitchHandler(cache: LocalImageCacheService, chunkSize: Int, chunkTimeout: FiniteDuration)
    extends FetchingJobHandler[ThumbSwitchChunk]
    with Logging {

  import ThumbSwitchHandler._

  @Inject() def this(cache: LocalImageCacheService) = this(cache, ThumbSwitchHandler.ChunkSize, 10.minutes)

  require(chunkSize > 0, "chunkSize must be positive")

  val kind: String = Kind

  override def title(job: Job): JobTitle = JobTitle.Plain("job.title.thumbs.switch")

  override def details(job: Job): JsObject = Json.toJsObject(stateOf(job))

  def cursorOf(job: Job): JsValue = Json.obj("cursor" -> stateOf(job).cursor)

  /** A Retry of a failed switch, refused (the job stays failed) once it is stale: when a newer switch of its contest
    * exists, or the contest isn't at the legacy sizes (switched since, or switched back after a newer switch). Resumed
    * at its old cursor, it would flip the contest without the cost page; a new switch tells its cost first.
    */
  override def onRetry(job: Job, ctx: StepContext): JsObject = {
    implicit val session: DBSession = ctx.session
    job.contestId.foreach { contestId =>
      val newer = JobJdbc.ofContest(contestId, Seq(Kind), 1).headOption.exists(_.id != job.id)
      if (newer || ContestJuryJdbc.storedThumbSizes(contestId) != ThumbSizes.Legacy)
        throw JobScheduler.RetryRefusal("thumbs.switch.retry.stale")
    }
    job.state
  }

  def fetch(job: Job): ThumbSwitchChunk = {
    val st = stateOf(job)
    val read = PoolTxRunner.read { implicit session =>
      job.contestId.flatMap(id => ContestJuryJdbc.findById(id)).map { contest =>
        val images = contest.categoryId.fold(List.empty[Image])(ImageJdbc.findByCategoryAfter(_, st.cursor, chunkSize))
        (images, st.total.orElse(Some(ImageJdbc.countByContest(contest))))
      }
    }
    read.fold(ThumbSwitchChunk(0, FillCounts(), st.cursor, last = true, st.total, found = false)) {
      case (images, total) =>
        val run = cache.fillStandard(images, s"contest=${job.contestId.getOrElse(0L)} job=${job.id}")
        // a fill given up on (its time out, or the step's thread interrupted) stopped: none outlives its step; one still
        // waiting for the fill lane after the time out is no failure: nothing filled, the step tried again next turn
        run.await(chunkTimeout).fold {
          logger.warn(s"thumb_lane_wait kind=$kind jobId=${job.id} waits=${st.laneWaits + 1} timeout=$chunkTimeout")
          ThumbSwitchChunk(0, FillCounts(), st.cursor, last = false, total, laneWait = true)
        } { counts =>
          ThumbSwitchChunk(images.size, counts, images.lastOption.fold(st.cursor)(_.pageId), images.size < chunkSize,
            total)
        }
    }
  }

  def write(job: Job, chunk: ThumbSwitchChunk, ctx: StepContext): StepResult = {
    implicit val session: DBSession = ctx.session
    val st = stateOf(job)
    val c = chunk.counts
    val next = st.copy(cursor = chunk.nextCursor, total = chunk.total, done = st.done + chunk.files,
      cached = st.cached + c.cached, scaled = st.scaled + c.scaled, downloaded = st.downloaded + c.downloaded,
      renamed = st.renamed + c.renamed, deleted = st.deleted + c.deleted, failed = st.failed + c.failed,
      laneWaits = if (chunk.laneWait) st.laneWaits + 1 else 0)
    val progress = Progress(Some(next.done), next.total, Some("images"))
    if (next.laneWaits >= LaneWaitsBeforeFailure)
      StepResult.Failed(laneBlocked(next.laneWaits), Json.toJsObject(next), progress)
    else (job.contestId, chunk.found, chunk.last) match {
      case (Some(contestId), true, true) =>
        ContestJuryJdbc.setThumbSizes(contestId, Target)
        ctx.afterCommit(ContestThumbSizes.invalidate(contestId))
        // the profiles stored while it was at the legacy sizes queued no prefetch, nor did its distributions meanwhile
        StepResult.Done(Json.toJsObject(next), progress, ThumbPrefetchHandler.afterSwitch(contestId, job.createdBy))
      case (Some(_), true, false) => StepResult.Continue(Json.toJsObject(next), progress)
      case _                      =>
        StepResult.Failed(JobError("error.contest.not.found"), Json.toJsObject(next), progress)
    }
  }
}

object ThumbSwitchHandler {

  val Kind = "contest_thumb_switch"

  /** The scheme a switch flips its contest to: the files' standard sets are what it fills. */
  val Target: ThumbSizes = ThumbSizes.Standard

  /** Files a step fills: at 10 downloads a second, about 5 s if none can be scaled here. */
  val ChunkSize = 50

  /** One switch of a contest at a time. */
  def dedupeKey(contestId: Long): String = s"$Kind:$contestId"

  /** The switch of the contest, queued by `by`. */
  def newJob(contestId: Long, by: Long): NewJob =
    NewJob(kind = Kind, contestId = Some(contestId), dedupeKey = Some(dedupeKey(contestId)),
      state = Json.toJsObject(ThumbSwitchState()), progress = Progress(unit = Some("images")), createdBy = Some(by))

  def stateOf(job: Job): ThumbSwitchState = job.state.asOpt[ThumbSwitchState].getOrElse(ThumbSwitchState())
}
