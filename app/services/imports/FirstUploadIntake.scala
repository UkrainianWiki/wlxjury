package services.imports

import db.scalikejdbc.FirstUploadJdbc
import scalikejdbc.DBSession
import play.api.Logging
import scala.util.control.NonFatal

/** Bounded first-version lookups are fetched before a write transaction. */
object FirstUploadIntake extends Logging {
  def fetch(source: CommonsSource, pageIds: Seq[Long]): Map[Long, CommonsSource.FirstUpload] = {
    val ids = pageIds.distinct
    val checked = FirstUploadJdbc.find(ids).keySet
    val pending = ids.filterNot(checked)
    if (pending.isEmpty) Map.empty
    else {
      try {
        val found = source.firstUploads(pending)
        pending.map(id => id -> found.getOrElse(id, CommonsSource.FirstUpload(None, None))).toMap
      } catch {
        case NonFatal(e) =>
          logger.warn(s"first_upload_lookup_failed count=${pending.size} error=${e.getClass.getSimpleName}")
          Map.empty
      }
    }
  }

  def write(values: Map[Long, CommonsSource.FirstUpload])(implicit session: DBSession): Unit =
    values.toSeq.sortBy(_._1).foreach { case (id, info) =>
      FirstUploadJdbc.recordIfUnchecked(id, info.at, info.uploader)
    }
}
