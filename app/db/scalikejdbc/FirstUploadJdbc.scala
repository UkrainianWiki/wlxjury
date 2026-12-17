package db.scalikejdbc

import scalikejdbc._

import java.time.Instant

/** First Commons file-version metadata, independent of the credited author. */
object FirstUploadJdbc {
  final case class Checked(at: Option[Instant], uploader: Option[String])

  /** Only checked rows are returned; a checked row may have unknown fields. */
  def find(pageIds: Seq[Long])(implicit session: DBSession = AutoSession): Map[Long, Checked] =
    pageIds.distinct.grouped(1000).flatMap { ids =>
      sql"""SELECT page_id, first_upload_ms, original_uploader FROM images
        WHERE page_id IN ($ids) AND first_upload_checked = TRUE"""
        .map(rs => rs.long(1) -> Checked(rs.longOpt(2).map(Instant.ofEpochMilli), rs.stringOpt(3))).list()
    }.toMap

  /** A retry or later scan never overwrites the first completed check. */
  def recordIfUnchecked(pageId: Long, at: Option[Instant], uploader: Option[String])(
      implicit session: DBSession): Boolean = {
    val millis = at.map(_.toEpochMilli)
    sql"""UPDATE images SET first_upload_ms = $millis, original_uploader = $uploader, first_upload_checked = TRUE
      WHERE page_id = $pageId AND first_upload_checked = FALSE""".update() == 1
  }
}
