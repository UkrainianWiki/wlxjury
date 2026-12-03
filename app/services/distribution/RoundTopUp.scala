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
      // the least loaded first: with N > 0 only (with 0 every taker gets the file, so the order doesn't matter and the
      // round's grouped count of open work isn't read again for each of a large round's many small windows; review
      // of #261). With N > 0 a window gives up to `chunkRows` rows to files missing a few each: few windows
      val load = scala.collection.mutable.Map.from(
        if (perFile > 0) RoundRebalanceHandler.unratedCounts(roundId, ids) else Map.empty[Long, Long])
      val given = listed.flatMap { case (page, count) =>
        images.get(page).filterNot(_._3).map { case (monumentId, author, _) =>
          val byJurors = RoundQuorum.authorOf(members)(author)
          val free = jurors.filterNot(j => holders.getOrElse(page, Set.empty[Long]).contains(j.getId))
          val takers = free.filterNot(j => byJurors.contains(j.getId))
          val need = if (perFile > 0) perFile - count else takers.size
          val chosen = takers.sortBy(j => (load.getOrElse(j.getId, 0L), j.getId)).take(math.max(0, need))
          chosen.foreach(j => load.update(j.getId, load.getOrElse(j.getId, 0L) + 1))
          val rows = chosen.map(j => Vote(pageId = page, juryId = j.getId, roundId = roundId, rate = 0, monumentId = monumentId))
          val short = Option.when(perFile > 0 && chosen.size < need)(page -> reasonOf(free.size, takers.size, need))
          (rows, short)
        }
      }
      val rows = given.flatMap(_._1)
      DistributeImages.insertRows(rows, RoundImageJdbc.Origin.Manual)
      Window(pages, listed.toMap, rows, given.flatMap(_._2))
    }
  }

  /** Why a file stays short of N: its author's block only if the author's accounts would have been enough.
    * @param free   the jurors without a row of it
    * @param takers of them, those not its author
    * @param need   the rows it lacks
    */
  private def reasonOf(free: Int, takers: Int, need: Int): String =
    if (free > takers && free >= need) RoundQuorum.Reason.Author else RoundQuorum.Reason.Jurors

  /** How many of the files a window would act on some of `jurors` could still take (no row of it, not its author):
    * the count check at the end of a top-up or a fill (0 when done). With `perFile` > 0 the waiting files, with 0
    * every acted-on file. The candidates found by SQL in keyset pages of `page`, the author rule applied to each page,
    * to the last: a page whose files only their authors could take is not the end (review of #261).
    */
  def takeable(roundId: Long, perFile: Int, jurors: Seq[User], page: Int = 10000)(implicit session: DBSession): Long =
    if (jurors.isEmpty) 0L
    else {
      val ids = jurors.map(_.getId)
      val members = RoundQuorum.authors(jurors)
      val cond = if (perFile > 0) RoundReassign.waitingCond(roundId, perFile) else RoundQuorum.actedOn(roundId)
      @scala.annotation.tailrec
      def from(cursor: Long, found: Long): Long = {
        val pages = sql"""SELECT ri.page_id, i.author FROM round_image ri JOIN images i ON i.page_id = ri.page_id
              WHERE $cond AND ri.page_id > $cursor AND EXISTS (SELECT 1 FROM users u WHERE u.id IN ($ids)
                AND NOT EXISTS (SELECT 1 FROM vote y WHERE y.round_id = $roundId AND y.page_id = ri.page_id AND y.jury_id = u.id)
                AND NOT EXISTS (SELECT 1 FROM vote_aside a WHERE a.round_id = $roundId AND a.page_id = ri.page_id
                                AND a.jury_id = u.id))
              ORDER BY ri.page_id LIMIT $page""".map(rs => rs.long(1) -> rs.stringOpt(2)).list()
        if (pages.isEmpty) found
        else {
          val holders = RoundReassign.holders(roundId, pages.map(_._1), ids)
          val here = pages.count { case (p, author) =>
            val by = RoundQuorum.authorOf(members)(author)
            ids.exists(j => !holders.getOrElse(p, Set.empty[Long]).contains(j) && !by.contains(j))
          }.toLong
          if (pages.size < page) found + here else from(pages.last._1, found + here)
        }
      }
      from(0L, 0L)
    }

  /** The files still short of `perFile` (> 0; none for 0, every file to every juror) with the reason, as a fill
    * reports them ([[window]]): the waiting files by page id, in keyset pages of `page`. A fill's final figures, read
    * once [[takeable]] is 0 (review of #261).
    */
  def shortfall(roundId: Long, perFile: Int, jurors: Seq[User], page: Int = 2000)(implicit
      session: DBSession): Seq[(Long, String)] =
    if (perFile <= 0) Nil
    else {
      val ids = jurors.map(_.getId)
      val members = RoundQuorum.authors(jurors)
      @scala.annotation.tailrec
      def from(cursor: Long, acc: Vector[(Long, String)]): Vector[(Long, String)] = {
        val listed = sql"""SELECT ri.page_id, i.author,
                (SELECT COUNT(*) FROM vote v WHERE v.round_id = $roundId AND v.page_id = ri.page_id)
              FROM round_image ri JOIN images i ON i.page_id = ri.page_id
              WHERE ${RoundReassign.waitingCond(roundId, perFile)} AND ri.page_id > $cursor
              ORDER BY ri.page_id LIMIT $page""".map(rs => (rs.long(1), rs.stringOpt(2), rs.int(3))).list()
        if (listed.isEmpty) acc
        else {
          val holders = RoundReassign.holders(roundId, listed.map(_._1), ids)
          val here = listed.map { case (p, author, count) =>
            val byJurors = RoundQuorum.authorOf(members)(author)
            val free = ids.filterNot(j => holders.getOrElse(p, Set.empty[Long]).contains(j))
            p -> reasonOf(free.size, free.count(j => !byJurors.contains(j)), perFile - count)
          }
          if (listed.size < page) acc ++ here else from(listed.last._1, acc ++ here)
        }
      }
      from(0L, Vector.empty)
    }
}
