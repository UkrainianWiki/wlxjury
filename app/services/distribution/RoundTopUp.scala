package services.distribution

import db.scalikejdbc._
import org.intracer.wmua.Vote
import org.intracer.wmua.cmd.DistributeImages
import scalikejdbc._

/** Giving a round's files their missing jurors, window by window: the distribution's top-up tick ("Also give out
  * the waiting files", round-editing plan §7) and a quorum change's "fill" (docs/plans/2026-11-30-round-quorum.md
  * §2.3) share it. A file's taker is one of `jurors` with no row of it in `vote` or `vote_aside`, never its author
  * (the maintainer's decision D2 of 2026-11-30, also in rounds that keep conflict-of-interest files), the least
  * loaded (unrated rows) first. The files' `round_image` rows exist and keep their origin
  * ([[RoundImageJdbc.addVoted]]); the rows are written `manual`.
  */
object RoundTopUp {

  /** One window: the pages read (the cursor's next value is their largest), their vote rows before, the rows
    * written, and the files left short of `perFile` with the reason ([[RoundQuorum.Reason]]).
    */
  final case class Window(pages: Seq[Long], before: Map[Long, Int], rows: Seq[Vote], short: Seq[(Long, String)]) {
    def filesGiven: Int = rows.map(_.pageId).distinct.size
  }

  /** The round's acted-on files after `cursor` (`in`, not deleted on Commons) with their vote rows, by page id. */
  private def allWindow(roundId: Long, cursor: Long, limit: Int)(implicit session: DBSession): Seq[(Long, Int)] =
    sql"""SELECT ri.page_id, (SELECT COUNT(*) FROM vote v WHERE v.round_id = $roundId AND v.page_id = ri.page_id)
          FROM round_image ri WHERE ${RoundQuorum.actedOn(roundId)} AND ri.page_id > $cursor
          ORDER BY ri.page_id LIMIT $limit""".map(rs => rs.long(1) -> rs.int(2)).list()

  /** The next window after `cursor`, given out: with `perFile` > 0, the files waiting for a juror
    * ([[RoundReassign.waitingWindow]]), each up to `perFile` rows; with 0, every acted-on file, each to every one of
    * `jurors` without a row of it. The window's images are read in share mode, in page order (their monument ids
    * and authors as committed now; one marked deleted on Commons meanwhile is left out). Under the round's lock
    * (the caller's).
    */
  def window(roundId: Long, perFile: Int, jurors: Seq[User], cursor: Long, size: Int)(implicit
      session: DBSession): Window = {
    val listed =
      if (perFile > 0) RoundReassign.waitingWindow(roundId, perFile, cursor, size) else allWindow(roundId, cursor, size)
    if (listed.isEmpty) Window(Nil, Map.empty, Nil, Nil)
    else {
      val pages = listed.map(_._1)
      val images = sql"""SELECT page_id, monument_id, author, deleted_at IS NOT NULL FROM images WHERE page_id IN ($pages)
                         ORDER BY page_id LOCK IN SHARE MODE"""
        .map(rs => rs.long(1) -> (rs.stringOpt(2), rs.stringOpt(3), rs.boolean(4))).list().toMap
      val ids = jurors.map(_.getId)
      val holders = RoundReassign.holders(roundId, pages, ids)
      val members = RoundQuorum.authors(jurors)
      val load = scala.collection.mutable.Map.from(RoundRebalanceHandler.unratedCounts(roundId, ids))
      val given = listed.flatMap { case (page, count) =>
        images.get(page).filterNot(_._3).map { case (monumentId, author, _) =>
          val byJurors = RoundQuorum.authorOf(members)(author)
          val free = jurors.filterNot(j => holders.getOrElse(page, Set.empty[Long]).contains(j.getId))
          val takers = free.filterNot(j => byJurors.contains(j.getId))
          val need = if (perFile > 0) perFile - count else takers.size
          val chosen = takers.sortBy(j => (load.getOrElse(j.getId, 0L), j.getId)).take(math.max(0, need))
          chosen.foreach(j => load.update(j.getId, load.getOrElse(j.getId, 0L) + 1))
          val rows = chosen.map(j => Vote(pageId = page, juryId = j.getId, roundId = roundId, rate = 0, monumentId = monumentId))
          // short of N: the author's block is the reason only if the author's accounts would have been enough
          val short = Option.when(perFile > 0 && chosen.size < need)(
            page -> (if (free.size > takers.size && free.size >= need) RoundQuorum.Reason.Author
                     else RoundQuorum.Reason.Jurors))
          (rows, short)
        }
      }
      val rows = given.flatMap(_._1)
      DistributeImages.insertRows(rows, RoundImageJdbc.Origin.Manual)
      Window(pages, listed.toMap, rows, given.flatMap(_._2))
    }
  }

  /** How many of the files a window would act on some of `jurors` could still take (no row of it, not its author):
    * the count check at the end of a top-up or a fill (0 when done). With `perFile` > 0 the waiting files, with 0
    * every acted-on file. The candidates found by SQL (at most `limit`), the author rule applied to them.
    */
  def takeable(roundId: Long, perFile: Int, jurors: Seq[User], limit: Int = 100000)(implicit session: DBSession): Long =
    if (jurors.isEmpty) 0L
    else {
      val ids = jurors.map(_.getId)
      val cond = if (perFile > 0) RoundReassign.waitingCond(roundId, perFile) else RoundQuorum.actedOn(roundId)
      val pages = sql"""SELECT ri.page_id, i.author FROM round_image ri JOIN images i ON i.page_id = ri.page_id
            WHERE $cond AND EXISTS (SELECT 1 FROM users u WHERE u.id IN ($ids)
              AND NOT EXISTS (SELECT 1 FROM vote y WHERE y.round_id = $roundId AND y.page_id = ri.page_id AND y.jury_id = u.id)
              AND NOT EXISTS (SELECT 1 FROM vote_aside a WHERE a.round_id = $roundId AND a.page_id = ri.page_id
                              AND a.jury_id = u.id))
            ORDER BY ri.page_id LIMIT $limit""".map(rs => rs.long(1) -> rs.stringOpt(2)).list()
      if (pages.isEmpty) 0L
      else {
        val holders = RoundReassign.holders(roundId, pages.map(_._1), ids)
        val members = RoundQuorum.authors(jurors)
        pages.count { case (page, author) =>
          val by = RoundQuorum.authorOf(members)(author)
          ids.exists(j => !holders.getOrElse(page, Set.empty[Long]).contains(j) && !by.contains(j))
        }.toLong
      }
    }
}
