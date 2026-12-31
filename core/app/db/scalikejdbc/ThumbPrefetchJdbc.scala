package db.scalikejdbc

import scalikejdbc._

/** The reads of the paced prefetch of thumbnails ([[services.ThumbPrefetchHandler]]): a round's jurors with a screen
  * profile, and which of its files they were given.
  */
object ThumbPrefetchJdbc {

  /** The round's jurors who can vote there ([[RoundUser.votingJurorCond]]: active, the account not deleted, a jury
    * member of its contest) and reported a screen profile, with its density class: one read of the round's
    * `round_user` rows, each joined to its `screen_profile` row by the account.
    */
  def profiledJurors(roundId: Long)(implicit session: DBSession): Map[Long, Int] =
    sql"""SELECT ru.user_id, sp.density FROM round_user ru JOIN round r ON r.id = ru.round_id
          JOIN screen_profile sp ON sp.user_id = ru.user_id
          WHERE ru.round_id = $roundId AND ${RoundUser.votingJurorCond}"""
      .map(rs => rs.long(1) -> rs.int(2)).list().toMap

  /** The round's files `in` it (`round_image`) after page id `after` and not deleted on Commons
    * (`images.deleted_at`), the first `limit` by page id, each with those of the jurors `jurorIds` who were given it (a
    * row of theirs in `vote`), none for a file given only to others: a keyset step of the round, whatever share of
    * its files the jurors have. One read of two statements: the files by `round_image`'s primary key from the cursor
    * on, then the jurors' rows of them by `vote_page_jury_round_uidx` (an `EXISTS` of the jurors' rows in the first
    * would be materialized as all their rows of the round, each step: `plans.QueryPlanSpec`).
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
