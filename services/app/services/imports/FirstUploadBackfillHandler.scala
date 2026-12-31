package services.imports

import db.scalikejdbc.{FirstUploadJdbc, ImageJdbc, PoolTxRunner, User}
import play.api.libs.json._
import scalikejdbc._
import services.jobs._

import javax.inject.{Inject, Singleton}

/** The stored files' first-upload coverage when a backfill ends (files not marked deleted on Commons):
  * a time known, checked with no time (Commons answered a history without one), not checked yet.
  */
final case class FirstUploadCoverage(known: Long, unknown: Long, unchecked: Long)
object FirstUploadCoverage { implicit val format: OFormat[FirstUploadCoverage] = Json.format[FirstUploadCoverage] }

/** A backfill's resume cursor and counts (`job.state`).
  *
  * @param cursor     the last page id looked at
  * @param firstUploadsRecorded   files recorded by this job (named apart from other jobs' counts: the job
  *                               status line labels a details key by its name)
  * @param unknown                of them, those Commons answered with no time
  * @param skipped                files an import or a fill recorded meanwhile
  * @param firstUploadsUnanswered files Commons answered no history for (deleted meanwhile, a page it
  *                               can't give): left unchecked, asked again by the next run
  */
final case class FirstUploadBackfillState(cursor: Long = 0L, firstUploadsRecorded: Long = 0L, unknown: Long = 0L,
    skipped: Long = 0L, firstUploadsUnanswered: Long = 0L, total: Option[Long] = None,
    coverage: Option[FirstUploadCoverage] = None)
object FirstUploadBackfillState {
  implicit val format: OFormat[FirstUploadBackfillState] =
    Json.using[Json.WithDefaultValues].format[FirstUploadBackfillState]
}

/** The files of one step and what Commons answered for them. */
final case class FirstUploadChunk(ids: Seq[Long], uploads: CommonsSource.FirstUploads, total: Option[Long])

/** Root's "Check first uploads": every stored file not checked yet and not marked deleted on Commons, in
  * page order, `chunkRows` (at most [[CommonsSource.AuthorBatch]]: one request, more for long histories)
  * per step: looked up outside a transaction, written with the cursor in the step's. A file Commons
  * answers no history for stays unchecked; a step whose request failed fails the job (Retry resumes at
  * the cursor). Its cost: about one request per 50 files.
  */
@Singleton
class FirstUploadBackfillHandler(source: CommonsSource, chunkRows: Int) extends FetchingJobHandler[FirstUploadChunk] {
  import FirstUploadBackfillHandler._
  @Inject() def this(source: CommonsSource) = this(source, CommonsSource.AuthorBatch)
  require(chunkRows > 0 && chunkRows <= CommonsSource.AuthorBatch)
  val kind: String = Kind
  override def title(job: Job): JobTitle = JobTitle.Plain("job.title.first.uploads")
  override def details(job: Job): JsObject = Json.toJsObject(stateOf(job))
  def cursorOf(job: Job): JsValue = Json.obj("cursor" -> stateOf(job).cursor)

  /** Root's job: its status, Cancel and Retry are root's too (it has no contest). */
  override def mayManage(job: Job, user: User): Boolean = user.isRoot

  def fetch(job: Job): FirstUploadChunk = {
    val st = stateOf(job)
    val (ids, total) = PoolTxRunner.read { implicit s =>
      val total = st.total.orElse(sql"""SELECT COUNT(*) FROM images
        WHERE first_upload_checked = FALSE AND deleted_at IS NULL""".map(_.long(1)).single())
      val ids = sql"""SELECT page_id FROM images WHERE page_id > ${st.cursor} AND first_upload_checked = FALSE
        AND deleted_at IS NULL ORDER BY page_id LIMIT $chunkRows""".map(_.long(1)).list()
      (ids, total)
    }
    FirstUploadChunk(ids, if (ids.isEmpty) CommonsSource.FirstUploads.empty else source.firstUploads(ids), total)
  }

  def write(job: Job, chunk: FirstUploadChunk, ctx: StepContext): StepResult = {
    implicit val session: DBSession = ctx.session
    val st = stateOf(job)
    if (chunk.uploads.allFailed)
      // nothing learned: the job fails at its cursor, and Retry asks these files again
      StepResult.Failed(JobError(FailedKey, Nil, chunk.uploads.reference), Json.toJsObject(st), progress(st))
    else {
      val found = chunk.uploads.found.filter { case (id, _) => chunk.ids.contains(id) }
      val ids = found.keys.toSeq.sorted
      ImageJdbc.lockFiles(ids)
      val written = ids.map(id =>
        (FirstUploadJdbc.recordIfUnchecked(id, found(id).at, found(id).uploader), found(id).at.isEmpty))
      val next = st.copy(cursor = chunk.ids.lastOption.getOrElse(st.cursor), total = st.total.orElse(chunk.total),
        firstUploadsRecorded = st.firstUploadsRecorded + written.count(_._1),
        unknown = st.unknown + written.count(x => x._1 && x._2), skipped = st.skipped + written.count(!_._1),
        firstUploadsUnanswered = st.firstUploadsUnanswered + (chunk.ids.size - found.size))
      if (chunk.ids.isEmpty) {
        val coverage =
          sql"""SELECT COUNT(CASE WHEN first_upload_checked = TRUE AND first_upload_ms IS NOT NULL THEN 1 END),
          COUNT(CASE WHEN first_upload_checked = TRUE AND first_upload_ms IS NULL THEN 1 END),
          COUNT(CASE WHEN first_upload_checked = FALSE THEN 1 END) FROM images WHERE deleted_at IS NULL"""
            .map(rs => FirstUploadCoverage(rs.long(1), rs.long(2), rs.long(3))).single()
        StepResult.Done(Json.toJsObject(next.copy(coverage = coverage)), progress(next))
      } else StepResult.Continue(Json.toJsObject(next), progress(next))
    }
  }
}

object FirstUploadBackfillHandler {
  val Kind = "first_upload_backfill"

  /** A step's lookup failed whole (Commons down or refusing): the job fails, Retry resumes. A
    * `job.error.` key: [[JobError.decode]] shows only those.
    */
  val FailedKey = "job.error.first.uploads"

  def stateOf(job: Job): FirstUploadBackfillState =
    job.state.validate[FirstUploadBackfillState].getOrElse(FirstUploadBackfillState())

  def progress(st: FirstUploadBackfillState): Progress =
    Progress(done = Some(st.firstUploadsRecorded + st.skipped + st.firstUploadsUnanswered), total = st.total,
      unit = Some("files"))

  def newJob(by: User): NewJob = NewJob(kind = Kind, dedupeKey = Some(Kind),
    state = Json.toJsObject(FirstUploadBackfillState()), progress = Progress(done = Some(0L), unit = Some("files")),
    createdBy = by.id)
}
