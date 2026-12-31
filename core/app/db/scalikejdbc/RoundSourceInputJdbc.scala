package db.scalikejdbc

import scalikejdbc._

/** A list version's lines (`round_source_input`, V117): the outcomes of its lookup. */
object RoundSourceInputJdbc {

  /** A looked-up line: its number in the version, its outcome (never `pending`: the lookup resolves every line it
    * is given) and the file it names, if any.
    */
  final case class Outcome(lineNumber: Int, outcome: String, pageId: Option[Long])

  /** The lines one statement writes: a lookup step's lines (Commons' ids per request, 500 at most) in one. */
  val UpdateChunk = 500

  /** Writes the outcomes of a version's lines still `pending`: one `UPDATE` per [[UpdateChunk]] lines, each line
    * by its number (`CASE line_number`), in line order (a number given twice: its first outcome, as the statement a
    * line wrote, since no outcome is `pending`); a line no longer pending, or a number with no line, is left as it
    * is. Writes what one `UPDATE … WHERE line_number = ? AND outcome = 'pending'` a line wrote, without a statement
    * a line (db practices §3.6). In the caller's transaction, the round locked: `round_source_input` last (§7.1).
    *
    * @return the lines written
    */
  def resolve(sourceId: Long, outcomes: Seq[Outcome])(implicit session: DBSession): Int =
    outcomes.distinctBy(_.lineNumber).sortBy(_.lineNumber).grouped(UpdateChunk).map { chunk =>
      val outcome = sqls.join(chunk.map(o => sqls"WHEN ${o.lineNumber} THEN ${o.outcome}"), sqls"")
      val pageId = sqls.join(chunk.map(o => sqls"WHEN ${o.lineNumber} THEN ${o.pageId}"), sqls"")
      sql"""UPDATE round_source_input
            SET outcome = CASE line_number $outcome END, page_id = CASE line_number $pageId END
            WHERE source_id = $sourceId AND line_number IN (${chunk.map(_.lineNumber)}) AND outcome = 'pending'"""
        .update()
    }.sum
}
