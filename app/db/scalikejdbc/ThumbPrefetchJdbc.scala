package db.scalikejdbc

import scalikejdbc._

/** The reads of the paced prefetch of thumbnails ([[services.ThumbPrefetchHandler]]): which of a round's files its
  * jurors were given.
  */
object ThumbPrefetchJdbc {

  /** The round's files `in` it (`round_image`) after page id `after`, given to any of the jurors `jurorIds` (a row
    * of theirs in `vote`) and not deleted on Commons (`images.deleted_at`), the first `limit` by page id: each with
    * those of the jurors who have it. One read of two statements: the files by the round's primary key, then their
    * jurors' rows by `vote_page_jury_round_uidx`.
    */
  def jurorFiles(roundId: Long, jurorIds: Seq[Long], after: Long, limit: Int)(implicit
      session: DBSession): Seq[(Long, Set[Long])] =
    if (jurorIds.isEmpty) Nil
    else {
      val jurors = jurorIds.distinct
      val pages =
        sql"""SELECT ri.page_id FROM round_image ri STRAIGHT_JOIN images i ON i.page_id = ri.page_id
              WHERE ri.round_id = $roundId AND ri.status = ${RoundImageJdbc.Status.In} AND ri.page_id > $after
                AND i.deleted_at IS NULL
                AND EXISTS (SELECT 1 FROM vote v
                            WHERE v.page_id = ri.page_id AND v.round_id = ri.round_id AND v.jury_id IN ($jurors))
              ORDER BY ri.page_id LIMIT $limit""".map(_.long(1)).list()
      if (pages.isEmpty) Nil
      else {
        val holders = sql"""SELECT page_id, jury_id FROM vote
                            WHERE round_id = $roundId AND page_id IN ($pages) AND jury_id IN ($jurors)"""
          .map(rs => rs.long(1) -> rs.long(2)).list().groupMap(_._1)(_._2)
        pages.map(page => page -> holders.getOrElse(page, Nil).toSet)
      }
    }
}
