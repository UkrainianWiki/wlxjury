package services.imports

import db.scalikejdbc.{FirstUploadJdbc, User}
import javax.inject.{Inject, Singleton}
import play.api.libs.json._
import scalikejdbc._
import services.jobs._

final case class FirstUploadCoverage(known: Long, unknown: Long, unchecked: Long)
object FirstUploadCoverage { implicit val format: OFormat[FirstUploadCoverage] = Json.format[FirstUploadCoverage] }
final case class FirstUploadBackfillState(cursor: Long = 0L, checked: Long = 0L, unknown: Long = 0L,
    skipped: Long = 0L, total: Option[Long] = None, coverage: Option[FirstUploadCoverage] = None)
object FirstUploadBackfillState { implicit val format: OFormat[FirstUploadBackfillState] = Json.format[FirstUploadBackfillState] }
final case class FirstUploadChunk(ids: Seq[Long], uploads: Map[Long, CommonsSource.FirstUpload], total: Option[Long])

/** Fetch outside a transaction; commit each bounded window with its cursor. */
@Singleton
class FirstUploadBackfillHandler(source: CommonsSource, chunkRows: Int) extends FetchingJobHandler[FirstUploadChunk] {
  import FirstUploadBackfillHandler._
  @Inject() def this(source: CommonsSource) = this(source, CommonsSource.AuthorBatch)
  require(chunkRows > 0 && chunkRows <= CommonsSource.AuthorBatch)
  val kind: String = Kind
  override def title(job: Job): String = "Checking first uploads"
  override def details(job: Job): JsObject = Json.toJsObject(stateOf(job))
  def cursorOf(job: Job): JsValue = Json.obj("cursor" -> stateOf(job).cursor)

  def fetch(job: Job): FirstUploadChunk = {
    val st = stateOf(job)
    val (ids, total) = DB.readOnly { implicit s =>
      val total = st.total.orElse(sql"SELECT COUNT(*) FROM images WHERE first_upload_checked = FALSE".map(_.long(1)).single())
      val ids = sql"""SELECT page_id FROM images WHERE page_id > ${st.cursor} AND first_upload_checked = FALSE
        ORDER BY page_id LIMIT $chunkRows""".map(_.long(1)).list()
      (ids, total)
    }
    FirstUploadChunk(ids, if (ids.isEmpty) Map.empty else source.firstUploads(ids), total)
  }

  def write(job: Job, chunk: FirstUploadChunk, ctx: StepContext): StepResult = {
    implicit val session: DBSession = ctx.session
    val st = stateOf(job)
    if (chunk.ids.nonEmpty)
      sql"SELECT page_id FROM images WHERE page_id IN (${chunk.ids}) ORDER BY page_id FOR UPDATE".map(_.long(1)).list()
    val written = chunk.ids.map { id =>
      val info = chunk.uploads.getOrElse(id, CommonsSource.FirstUpload(None, None))
      val saved = FirstUploadJdbc.recordIfUnchecked(id, info.at, info.uploader)
      (saved, info.at.isEmpty)
    }
    val next = st.copy(cursor = chunk.ids.lastOption.getOrElse(st.cursor), total = st.total.orElse(chunk.total),
      checked = st.checked + written.count(_._1), unknown = st.unknown + written.count(x => x._1 && x._2),
      skipped = st.skipped + written.count(!_._1))
    val progress = Progress(done = Some(next.checked + next.skipped), total = next.total, unit = Some("files"))
    if (chunk.ids.isEmpty) {
      val coverage = sql"""SELECT COUNT(CASE WHEN first_upload_checked = TRUE AND first_upload_ms IS NOT NULL THEN 1 END),
        COUNT(CASE WHEN first_upload_checked = TRUE AND first_upload_ms IS NULL THEN 1 END),
        COUNT(CASE WHEN first_upload_checked = FALSE THEN 1 END) FROM images"""
        .map(rs => FirstUploadCoverage(rs.long(1), rs.long(2), rs.long(3))).single()
      StepResult.Done(Json.toJsObject(next.copy(coverage = coverage)), progress)
    } else StepResult.Continue(Json.toJsObject(next), progress)
  }
}

object FirstUploadBackfillHandler {
  val Kind = "first_upload_backfill"
  def stateOf(job: Job): FirstUploadBackfillState = job.state.validate[FirstUploadBackfillState].getOrElse(FirstUploadBackfillState())
  def newJob(by: User): NewJob = NewJob(kind = Kind, dedupeKey = Some(Kind),
    state = Json.toJsObject(FirstUploadBackfillState()), progress = Progress(done = Some(0L), unit = Some("files")), createdBy = by.id)
}
