package services

import controllers.Global
import db.scalikejdbc.{ContestJuryJdbc, ImageJdbc, PoolTxRunner, Round, ScreenProfileJdbc, ThumbPrefetchJdbc}
import play.api.Logging
import play.api.libs.json._
import scalikejdbc.DBSession
import services.LocalImageCacheService.{FillCounts, LaneWaitsBeforeFailure, filledWidths, laneBlocked}
import services.jobs._
import ua.org.wikimedia.wlx.jury.{Image, ThumbSizes}

import javax.inject.{Inject, Singleton}
import scala.concurrent.duration._

/** Which rounds a `thumb_prefetch` job fills the thumbnails of (`job.params`), in order: one round, under the round's
  * key, when files were given to its jurors or a juror's screen changed; a contest's open rounds, under the contest's
  * key, when it was switched to the standard sizes.
  */
final case class ThumbPrefetchParams(rounds: Seq[Long])

object ThumbPrefetchParams {
  implicit val format: OFormat[ThumbPrefetchParams] = Json.format[ThumbPrefetchParams]
}

/** The resume cursor and the figures of a `thumb_prefetch` job (`job.state`), as a switch's
  * ([[ThumbSwitchState]]): `done` files covered, of them `cached` with nothing to do, `scaled` here, `downloaded`,
  * `renamed`, `deleted` on Commons and `failed` otherwise.
  *
  * @param roundAt the round of [[ThumbPrefetchParams.rounds]] it is at
  * @param cursor  the last page id of that round a committed step covered
  * @param rescan  whether files were given in its rounds since it started ([[ThumbPrefetchHandler.request]]): it
  *                covers them all again once it reaches the end
  * @param laneWaits the steps in a row whose fill waited for the fill lane for their whole time, as a switch's
  *                ([[ThumbSwitchState.laneWaits]])
  */
final case class ThumbPrefetchState(
    roundAt: Int = 0,
    cursor: Long = 0L,
    rescan: Boolean = false,
    done: Long = 0L,
    cached: Long = 0L,
    scaled: Long = 0L,
    downloaded: Long = 0L,
    renamed: Long = 0L,
    deleted: Long = 0L,
    failed: Long = 0L,
    laneWaits: Int = 0
)

object ThumbPrefetchState {
  implicit val format: OFormat[ThumbPrefetchState] = Json.using[Json.WithDefaultValues].format[ThumbPrefetchState]
}

/** What one fetch of a `thumb_prefetch` job did: the files of its round after the cursor, up to the next cursor,
  * filled: `files` of them given to its jurors with a profile.
  *
  * @param roundDone whether they were the round's last: also when the round is no longer open or has no juror with
  *                  a profile left, which skip it
  * @param stop      whether the job ends here: the contest no longer at the standard sizes, or gone
  * @param laneWait  whether its fill waited for the fill lane for the step's whole time and filled nothing
  */
final case class ThumbPrefetchChunk(files: Int, counts: FillCounts, nextCursor: Long, roundDone: Boolean,
    stop: Boolean = false, laneWait: Boolean = false)

/** The paced prefetch (the own-gallery plan §3.5, "Screen profile and prefetch", Q11, C1): a `thumb_prefetch` job
  * that fills, for the jurors of a contest's rounds who can vote there and reported a screen profile, the thumbnail
  * widths their profiles need ([[ThumbPrefetchHandler.widths]]) of the files they were given, so that their galleries
  * find them cached. One per round at a time ([[ThumbPrefetchHandler.request]]): queued by the jobs that give jurors
  * files, as they end ([[ThumbPrefetchHandler.followUp]]), and by a juror's first profile, or one that needs other
  * widths ([[ScreenProfiles.report]]); and one per contest by a switch to the standard sizes, as its flip's
  * follow-up ([[ThumbSwitchHandler]]), for the profiles stored while the contest was at the legacy sizes.
  *
  * Each step is [[chunkSize]] files of its round by page id, as a switch's ([[ThumbSwitchHandler]]):
  *  1. fetched on the scheduler's fetch lane, outside any transaction, in one read: whether the round is still open
  *     and its contest at the standard sizes, the round's jurors who can vote with their profiles (a juror removed or
  *     paused meanwhile is no longer covered), the round's next files not deleted on Commons and which of them the
  *     jurors were given (a keyset step of the round, [[ThumbPrefetchJdbc.jurorFiles]]); then those files filled
  *     ([[LocalImageCacheService.fill]]), in the one fill lane the switch's fills share, so that the fills together
  *     download at most `wlxjury.thumbs.rate-per-second`; one at a time over all contests (the kind's concurrency, 1).
  *     A fill still waiting for the lane after [[chunkTimeout]] fills nothing, is logged (`thumb_lane_wait`) and the
  *     step is tried again, the job failed after [[LocalImageCacheService.LaneWaitsBeforeFailure]] such steps in a
  *     row; one that runs longer than that fails the step and is stopped, as a switch's;
  *  2. written in the step's transaction: the cursor and the figures; at a round's end the next round, and after the
  *     last one, all of them again if files were given meanwhile (`rescan`).
  *
  * A contest switched back to the legacy sizes, or gone, ends the job at its next step with nothing more filled; a
  * round closed or gone is skipped. A Cancel or a failure leaves what it filled; a later page view fills any miss, as
  * always.
  */
@Singleton
class ThumbPrefetchHandler(cache: LocalImageCacheService, chunkSize: Int, chunkTimeout: FiniteDuration)
    extends FetchingJobHandler[ThumbPrefetchChunk]
    with Logging {

  import ThumbPrefetchHandler._

  @Inject() def this(cache: LocalImageCacheService) = this(cache, ThumbPrefetchHandler.ChunkSize, 10.minutes)

  require(chunkSize > 0, "chunkSize must be positive")

  val kind: String = Kind

  override def title(job: Job): JobTitle =
    JobTitle.OfRound("job.title.thumbs.prefetch", roundOf(job, stateOf(job)))

  override def details(job: Job): JsObject = Json.toJsObject(stateOf(job))

  // `rescan` left out: a request that sets it while a step is under way doesn't make that step's write wasted
  def cursorOf(job: Job): JsValue = Json.obj("roundAt" -> stateOf(job).roundAt, "cursor" -> stateOf(job).cursor)

  def fetch(job: Job): ThumbPrefetchChunk = {
    val st = stateOf(job)
    val skip = ThumbPrefetchChunk(0, FillCounts(), st.cursor, roundDone = true)
    // Left: nothing to fill, the job ended (true: the contest no longer at the standard sizes) or the round skipped
    val read = PoolTxRunner.read { implicit session =>
      roundOf(job, st).flatMap(Round.findById) match {
        case None                                                                                    => Left(false)
        case Some(round) if ContestJuryJdbc.storedThumbSizes(round.contestId) != ThumbSizes.Standard => Left(true)
        case Some(round) if Round.openIds(Seq(round.getId)).isEmpty                                  => Left(false)
        case Some(round)                                                                             =>
          val densities = ThumbPrefetchJdbc.profiledJurors(round.getId)
          val files = ThumbPrefetchJdbc.jurorFiles(round.getId, densities.keys.toSeq, st.cursor, chunkSize)
          Right((files, ImageJdbc.findByPageIds(files.collect { case (page, js) if js.nonEmpty => page }), densities))
      }
    }
    read match {
      case Left(stop)                            => skip.copy(stop = stop)
      case Right((files, _, _)) if files.isEmpty => skip
      case Right((files, images, densities))     =>
        // of the step's files, those given to a juror with a profile, each at the widths of those jurors' classes
        val held = files.filter(_._2.nonEmpty)
        val classes = held.map { case (page, jurors) => page -> jurors.flatMap(densities.get) }.toMap
        val toFill = held.flatMap { case (page, _) => images.get(page) }
        def chunk(counts: FillCounts) = ThumbPrefetchChunk(held.size,
          counts.copy(cached = counts.cached + held.size - toFill.size), files.last._1, files.size < chunkSize)
        if (toFill.isEmpty) chunk(FillCounts())
        else {
          val run = cache.fill(toFill, image => widthsOf(image, classes.getOrElse(image.pageId, Set.empty)),
            s"round=${roundOf(job, st).getOrElse(0L)} job=${job.id}")
          // a fill given up on (its time out, or the step's thread interrupted) stopped: none outlives its step; one
          // still waiting for the fill lane after the time out is no failure: nothing filled, the step tried again
          run.await(chunkTimeout).fold {
            logger.warn(s"thumb_lane_wait kind=$kind jobId=${job.id} waits=${st.laneWaits + 1} timeout=$chunkTimeout")
            ThumbPrefetchChunk(0, FillCounts(), st.cursor, roundDone = false, laneWait = true)
          }(chunk)
        }
    }
  }

  def write(job: Job, chunk: ThumbPrefetchChunk, ctx: StepContext): StepResult = {
    val st = stateOf(job)
    val rounds = paramsOf(job).fold(0)(_.rounds.size)
    val c = chunk.counts
    val counted = st.copy(cursor = chunk.nextCursor, done = st.done + chunk.files, cached = st.cached + c.cached,
      scaled = st.scaled + c.scaled, downloaded = st.downloaded + c.downloaded, renamed = st.renamed + c.renamed,
      deleted = st.deleted + c.deleted, failed = st.failed + c.failed,
      laneWaits = if (chunk.laneWait) st.laneWaits + 1 else 0)
    val progress = Progress(Some(counted.done), None, Some("images"))
    if (counted.laneWaits >= LaneWaitsBeforeFailure)
      StepResult.Failed(laneBlocked(counted.laneWaits), Json.toJsObject(counted), progress)
    else if (chunk.stop) StepResult.Done(Json.toJsObject(counted), progress)
    else if (!chunk.roundDone) StepResult.Continue(Json.toJsObject(counted), progress)
    else if (st.roundAt + 1 < rounds)
      StepResult.Continue(Json.toJsObject(counted.copy(roundAt = st.roundAt + 1, cursor = 0L)), progress)
    else if (st.rescan)
      StepResult.Continue(Json.toJsObject(counted.copy(roundAt = 0, cursor = 0L, rescan = false)), progress)
    else StepResult.Done(Json.toJsObject(counted), progress)
  }
}

object ThumbPrefetchHandler {

  val Kind = "thumb_prefetch"

  /** Files a step fills: at 10 downloads a second, about 5 s if none can be scaled here. */
  val ChunkSize = 50

  /** The thumbnail widths a juror whose screen is of density class `density` (1, 2 or 3, [[ScreenProfile]]) asks
    * for the image at in the standard scheme, on the pages that show a round's files: the binary gallery's height,
    * the rated lists' box and the large view's strip ([[Global.gallerySizeY]], [[Global.gallerySizeX]],
    * [[Global.thumbSizeX]]), each at the candidates the class takes, as [[Global.schemePx]] gives them (a pixel ratio
    * up to 1.5 takes the 1x and 1.5x ones, a higher one the 2x one, the widest); with the standard set a fill makes
    * anyway ([[LocalImageCacheService.filledWidths]]); those narrower than the file, narrowest first. None for a file
    * of unknown width.
    */
  def widths(image: Image, density: Int): Seq[Int] = {
    val factors = if (widthClass(density) == 1) Seq(1.0, 1.5) else Seq(2.0)
    val shown = factors.flatMap { f =>
      def scaled(px: Int) = (px * f).toInt
      Seq(image.resizeTo(scaled(Global.gallerySizeY)),
        image.resizeTo(scaled(Global.gallerySizeX), scaled(Global.gallerySizeY)),
        image.resizeTo(scaled(Global.thumbSizeX), scaled(Global.thumbSizeY)))
    }
    (filledWidths(image, ThumbSizes.Standard) ++ shown.map(Global.schemePx(image, _, ThumbSizes.Standard)))
      .filter(px => px > 0 && px < image.width).distinct.sorted
  }

  /** [[widths]] of the image for each of the density classes `densities`, together, narrowest first. */
  def widthsOf(image: Image, densities: Set[Int]): Seq[Int] =
    densities.toSeq.flatMap(widths(image, _)).distinct.sorted

  /** The class of [[widths]] a density class takes: 1 for a pixel ratio up to 1.5, 2 above it (density 2 and 3
    * take the same widths), so that a profile that changes only between 2 and 3 queues no prefetch.
    */
  def widthClass(density: Int): Int = if (density <= 1) 1 else 2

  /** The prefetch of the round `roundId` of the contest `contestId`, whose jurors `jurorIds` were given files or
    * reported a screen profile, in the caller's transaction (db practices §5.4): one job per round at a time, under
    * the round's key ([[roundKey]]). None if the contest is at the legacy sizes as stored, or none of `jurorIds` has a
    * profile; also None if the round's prefetch is active, which covers them then: one queued and not started yet
    * reads them at its steps, one under way is locked and covers its rounds again once at its end (`rescan`), as the
    * files may be before its cursor. A new one is queued by `by`.
    */
  def request(roundId: Long, contestId: Long, jurorIds: Seq[Long], by: Option[Long])(implicit
      session: DBSession): Option[NewJob] =
    if (jurorIds.isEmpty || ContestJuryJdbc.storedThumbSizes(contestId) != ThumbSizes.Standard) None
    else if (ScreenProfileJdbc.findAll(jurorIds).isEmpty) None
    else queueOrRescan(roundKey(roundId), Seq(roundId), contestId, by)

  /** The prefetch of the contest's open rounds, after a switch to the standard sizes flipped it (in the flip's
    * transaction): the profiles stored while it was at the legacy sizes queued none. Under the contest's key, as
    * [[request]]; None if it has no open round.
    */
  def afterSwitch(contestId: Long, by: Option[Long])(implicit session: DBSession): Option[NewJob] =
    Some(Round.openIdsOf(contestId)).filter(_.nonEmpty).flatMap(queueOrRescan(contestKey(contestId), _, contestId, by))

  /** [[request]] as the follow-up of the job `trigger`, which gave the jurors `jurorIds` files of the round
    * ([[StepResult.Done.followUp]]).
    */
  def followUp(round: Round, jurorIds: Seq[Long], trigger: Job)(implicit session: DBSession): Option[NewJob] =
    request(round.getId, round.contestId, jurorIds, trigger.createdBy)

  def roundKey(roundId: Long): String = s"$Kind:$roundId"

  def contestKey(contestId: Long): String = s"$Kind:contest:$contestId"

  private def queueOrRescan(key: String, rounds: Seq[Long], contestId: Long, by: Option[Long])(implicit
      session: DBSession): Option[NewJob] =
    JobJdbc.activeByDedupeKey(key).flatMap(j => JobJdbc.lock(j.id)).filter(j =>
      JobStatus.active.contains(j.status)) match {
      case Some(active) =>
        val st = stateOf(active)
        if (active.status != JobStatus.Queued || st != ThumbPrefetchState()) JobJdbc.updateState(active.id,
          Json.toJsObject(st.copy(rescan = true)))
        None
      case None =>
        Some(NewJob(kind = Kind, contestId = Some(contestId), dedupeKey = Some(key),
          params = Json.toJsObject(ThumbPrefetchParams(rounds)), state = Json.toJsObject(ThumbPrefetchState()),
          progress = Progress(unit = Some("images")), createdBy = by))
    }

  /** The round the job is at. */
  private def roundOf(job: Job, st: ThumbPrefetchState): Option[Long] = paramsOf(job).flatMap(_.rounds.lift(st.roundAt))

  def paramsOf(job: Job): Option[ThumbPrefetchParams] = job.params.asOpt[ThumbPrefetchParams]

  def stateOf(job: Job): ThumbPrefetchState = job.state.asOpt[ThumbPrefetchState].getOrElse(ThumbPrefetchState())
}
