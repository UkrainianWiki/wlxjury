package services

import controllers.Global
import db.scalikejdbc.{ContestJuryJdbc, ImageJdbc, PoolTxRunner, Round, ScreenProfileJdbc, ThumbPrefetchJdbc}
import org.intracer.wmua.{Image, ThumbSizes}
import play.api.libs.json._
import scalikejdbc.DBSession
import services.LocalImageCacheService.{FillCounts, filledWidths}
import services.jobs._

import javax.inject.{Inject, Singleton}
import scala.concurrent.Await
import scala.concurrent.duration._

/** Which round and jurors a `thumb_prefetch` job fills the thumbnails of (`job.params`).
  *
  * @param roundId the round
  * @param jurors  the jurors whose files it fills, at the sizes their screen profiles need
  */
final case class ThumbPrefetchParams(roundId: Long, jurors: Seq[Long])

object ThumbPrefetchParams {
  implicit val format: OFormat[ThumbPrefetchParams] = Json.format[ThumbPrefetchParams]
}

/** The resume cursor and the figures of a `thumb_prefetch` job (`job.state`), as a switch's
  * ([[ThumbSwitchState]]): `done` files covered, of them `cached` with nothing to do, `scaled` here, `downloaded`,
  * `renamed`, `deleted` on Commons and `failed` otherwise.
  */
final case class ThumbPrefetchState(
    cursor: Long = 0L,
    done: Long = 0L,
    cached: Long = 0L,
    scaled: Long = 0L,
    downloaded: Long = 0L,
    renamed: Long = 0L,
    deleted: Long = 0L,
    failed: Long = 0L
)

object ThumbPrefetchState {
  implicit val format: OFormat[ThumbPrefetchState] = Json.using[Json.WithDefaultValues].format[ThumbPrefetchState]
}

/** What one fetch of a `thumb_prefetch` job did: the files after the cursor, up to the next cursor, filled.
  *
  * @param last whether they were the last: also when the contest is no longer at the standard sizes, or the round
  *             is gone, which end the job with nothing filled
  */
final case class ThumbPrefetchChunk(files: Int, counts: FillCounts, nextCursor: Long, last: Boolean)

/** The paced prefetch (the own-gallery plan §3.5, "Screen profile and prefetch", Q11, C1): a `thumb_prefetch` job
  * that fills, for some jurors of a round of a contest at the standard sizes, the thumbnail widths their screen
  * profiles need ([[ThumbPrefetchHandler.widths]]) of the files they were given, so that their galleries find them
  * cached. Queued by the jobs that give jurors files, as they end ([[ThumbPrefetchHandler.followUp]]), and by a
  * juror's first profile, or one of another density class ([[ScreenProfiles.report]]).
  *
  * Each step is [[chunkSize]] files by page id, as a switch's ([[ThumbSwitchHandler]]):
  *  1. fetched on the scheduler's fetch lane, outside any transaction: the round's files given to the jurors, those
  *     not deleted on Commons, and the jurors' profiles read in one read; then the files filled
  *     ([[LocalImageCacheService.fill]]), in the one fill lane the switch's fills share, so that the fills together
  *     download at most `wlxjury.thumbs.rate-per-second`; one at a time over all contests (the kind's concurrency, 1).
  *     A fill that outlasts [[chunkTimeout]] fails the step and is stopped, as a switch's;
  *  2. written in the step's transaction: the cursor and the figures.
  *
  * A contest switched back to the legacy sizes, or a round gone, ends the job at its next step with nothing more
  * filled. A Cancel or a failure leaves what it filled; a later page view fills any miss, as always.
  */
@Singleton
class ThumbPrefetchHandler(cache: LocalImageCacheService, chunkSize: Int, chunkTimeout: FiniteDuration)
    extends FetchingJobHandler[ThumbPrefetchChunk] {

  import ThumbPrefetchHandler._

  @Inject() def this(cache: LocalImageCacheService) = this(cache, ThumbPrefetchHandler.ChunkSize, 10.minutes)

  require(chunkSize > 0, "chunkSize must be positive")

  val kind: String = Kind

  override def title(job: Job): JobTitle =
    JobTitle.OfRound("job.title.thumbs.prefetch", paramsOf(job).map(_.roundId))

  override def details(job: Job): JsObject = Json.toJsObject(stateOf(job))

  def cursorOf(job: Job): JsValue = Json.obj("cursor" -> stateOf(job).cursor)

  def fetch(job: Job): ThumbPrefetchChunk = {
    val st = stateOf(job)
    val read = PoolTxRunner.read { implicit session =>
      for {
        params <- paramsOf(job)
        round <- Round.findById(params.roundId)
        if ContestJuryJdbc.storedThumbSizes(round.contestId) == ThumbSizes.Standard
      } yield {
        val files = ThumbPrefetchJdbc.jurorFiles(params.roundId, params.jurors, st.cursor, chunkSize)
        val images = ImageJdbc.findByPageIds(files.map(_._1))
        (files, images, ScreenProfileJdbc.findAll(params.jurors).map { case (id, p) => id -> p.density })
      }
    }
    read.fold(ThumbPrefetchChunk(0, FillCounts(), st.cursor, last = true)) { case (files, images, densities) =>
      // each file at the widths of the density classes of those of its jurors who reported a profile
      val classes = files.map { case (page, jurors) => page -> jurors.flatMap(densities.get) }.toMap
      val toFill = files.flatMap { case (page, _) => images.get(page) }.filter(i => classes(i.pageId).nonEmpty)
      val run = cache.fill(toFill, image => widthsOf(image, classes.getOrElse(image.pageId, Set.empty)),
        s"round=${paramsOf(job).fold(0L)(_.roundId)} job=${job.id}")
      // a fill given up on (its time out, or the step's thread interrupted) stopped: none outlives its step
      val counts = try Await.result(run.done, chunkTimeout)
      finally run.stop()
      ThumbPrefetchChunk(files.size, counts.copy(cached = counts.cached + files.size - toFill.size),
        files.lastOption.fold(st.cursor)(_._1), files.size < chunkSize)
    }
  }

  def write(job: Job, chunk: ThumbPrefetchChunk, ctx: StepContext): StepResult = {
    val st = stateOf(job)
    val c = chunk.counts
    val next = st.copy(cursor = chunk.nextCursor, done = st.done + chunk.files, cached = st.cached + c.cached,
      scaled = st.scaled + c.scaled, downloaded = st.downloaded + c.downloaded, renamed = st.renamed + c.renamed,
      deleted = st.deleted + c.deleted, failed = st.failed + c.failed)
    val progress = Progress(Some(next.done), None, Some("images"))
    if (chunk.last) StepResult.Done(Json.toJsObject(next), progress)
    else StepResult.Continue(Json.toJsObject(next), progress)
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
    val factors = if (density <= 1) Seq(1.0, 1.5) else Seq(2.0)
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

  /** The prefetch for the jurors `jurorIds` of the round `roundId` of the contest `contestId`, those with a screen
    * profile, if the contest is at the
    * standard sizes as stored (read in the caller's transaction, db practices §5.4): queued by `by`, under a key of
    * the round and `trigger` (the job that gave the files, or the account that reported its profile), so that one
    * trigger queues it once. None if no juror has a profile, or the contest is at the legacy sizes.
    */
  def newJob(roundId: Long, contestId: Long, jurorIds: Seq[Long], trigger: String, by: Option[Long])(implicit
      session: DBSession): Option[NewJob] =
    if (jurorIds.isEmpty || ContestJuryJdbc.storedThumbSizes(contestId) != ThumbSizes.Standard) None
    else
      Some(ScreenProfileJdbc.findAll(jurorIds).keys.toSeq.sorted).filter(_.nonEmpty).map { jurors =>
        NewJob(kind = Kind, contestId = Some(contestId), dedupeKey = Some(s"$Kind:$roundId:$trigger"),
          params = Json.toJsObject(ThumbPrefetchParams(roundId, jurors)),
          state = Json.toJsObject(ThumbPrefetchState()), progress = Progress(unit = Some("images")), createdBy = by)
      }

  /** [[newJob]] as the follow-up of the job `trigger`, which gave the jurors `jurorIds` files of the round
    * ([[StepResult.Done.followUp]]).
    */
  def followUp(round: Round, jurorIds: Seq[Long], trigger: Job)(implicit session: DBSession): Option[NewJob] =
    newJob(round.getId, round.contestId, jurorIds, s"job${trigger.id}", trigger.createdBy)

  def paramsOf(job: Job): Option[ThumbPrefetchParams] = job.params.asOpt[ThumbPrefetchParams]

  def stateOf(job: Job): ThumbPrefetchState = job.state.asOpt[ThumbPrefetchState].getOrElse(ThumbPrefetchState())
}
