package db.scalikejdbc
package round

import db.scalikejdbc.RoundSourceInputJdbc.{Outcome, UpdateChunk}
import scalikejdbc._
import testkit.ScopedRollbackDbSpec
import testkit.TestData

/** A list version's lookup outcomes written a chunk of lines a statement ([[RoundSourceInputJdbc.resolve]]): the
  * same rows as the statement a line it replaces ([[perLine]]), on two versions with the same lines.
  */
class RoundSourceInputJdbcSpec extends ScopedRollbackDbSpec {

  /** Two versions of one round, each with the lines `lines` (number, outcome on saving), returned in that order. */
  private def twoVersions(lines: Seq[(Int, String)])(implicit session: DBSession): (Long, Long) = {
    val contest = newContest()
    val round = TestData.insertRound(Round(None, 1, Some("R"), contest.getId, active = true))
    val Seq(checker) = newJurorIds(1)
    def version(): Long = {
      val id = sql"""INSERT INTO round_source (round_id, contest_id, checked_by, mode)
                     VALUES (${round.getId}, ${contest.getId}, $checker, 'list')""".updateAndReturnGeneratedKey()
      if (lines.nonEmpty)
        SQL("INSERT INTO round_source_input (source_id, line_number, submitted, outcome) VALUES (?, ?, ?, ?)")
          .batch(lines.map { case (n, outcome) => Seq(id, n, s"File:L$n.jpg", outcome) }: _*).apply[Seq]()
      id
    }
    (version(), version())
  }

  /** The statement a line that [[RoundSourceInputJdbc.resolve]] replaces. */
  private def perLine(sourceId: Long, outcomes: Seq[Outcome])(implicit session: DBSession): Int =
    outcomes.map { o =>
      sql"""UPDATE round_source_input SET outcome = ${o.outcome}, page_id = ${o.pageId}
            WHERE source_id = $sourceId AND line_number = ${o.lineNumber} AND outcome = 'pending'""".update()
    }.sum

  private def rows(sourceId: Long)(implicit session: DBSession): Seq[(Int, String, Option[Long])] =
    sql"SELECT line_number, outcome, page_id FROM round_source_input WHERE source_id = $sourceId ORDER BY line_number"
      .map(rs => (rs.int(1), rs.string(2), rs.longOpt(3))).list()

  "resolving a version's lines" should {
    "write each line's outcome and file; leave a line not pending, a number with no line and the other version" in
      AutoRollbackDb { implicit session =>
        // line 4 a duplicate on saving, 5 unreadable; 7 still to look up (not in this chunk)
        val (batch, reference) = twoVersions(Seq(1 -> "pending", 2 -> "pending", 3 -> "pending", 4 -> "duplicate",
          5 -> "unreadable", 6 -> "pending", 7 -> "pending", 8 -> "pending"))
        val outcomes = Seq(Outcome(1, "found", Some(101L)), Outcome(2, "renamed", Some(102L)),
          Outcome(3, "missing", None), Outcome(4, "found", Some(104L)), Outcome(6, "unresolved", Some(106L)),
          Outcome(8, "duplicate", Some(101L)), Outcome(9, "found", Some(109L)),
          // a number given twice: its first outcome, as the second statement found the line no longer pending
          Outcome(2, "missing", None))
        val written = RoundSourceInputJdbc.resolve(batch, outcomes)
        val otherUntouched = rows(reference).forall(_._3.isEmpty)
        val expected = perLine(reference, outcomes)
        (written === 5) and (written === expected) and (otherUntouched must beTrue) and
          (rows(batch) === Seq((1, "found", Some(101L)), (2, "renamed", Some(102L)), (3, "missing", None),
            (4, "duplicate", None), (5, "unreadable", None), (6, "unresolved", Some(106L)), (7, "pending", None),
            (8, "duplicate", Some(101L)))) and
          (rows(batch) === rows(reference))
      }

    "write nothing for no lines" in AutoRollbackDb { implicit session =>
      val (batch, _) = twoVersions(Seq(1 -> "pending"))
      (RoundSourceInputJdbc.resolve(batch, Nil) === 0) and (rows(batch) === Seq((1, "pending", None)))
    }

    "write a chunk of lines that name no file (every page id NULL) as the statement a line does" in
      AutoRollbackDb { implicit session =>
        val (batch, reference) = twoVersions((1 to 4).map(_ -> "pending"))
        val outcomes = (1 to 3).map(Outcome(_, "missing", None))
        val written = RoundSourceInputJdbc.resolve(batch, outcomes)
        val expected = perLine(reference, outcomes)
        (written === 3) and (written === expected) and (rows(batch) === rows(reference)) and
          (rows(batch) === Seq((1, "missing", None), (2, "missing", None), (3, "missing", None), (4, "pending", None)))
      }

    "write a list longer than a statement's chunk, given in any order, as the statement a line does" in
      AutoRollbackDb { implicit session =>
        val n = UpdateChunk * 2 + 3
        val (batch, reference) = twoVersions((1 to n).map(i => i -> (if (i % 7 == 0) "unreadable" else "pending")))
        val outcomes = (1 to n).reverse.map { i =>
          if (i % 3 == 0) Outcome(i, "missing", None)
          else Outcome(i, if (i % 2 == 0) "found" else "renamed", Some(i * 10L))
        }
        val written = RoundSourceInputJdbc.resolve(batch, outcomes)
        val expected = perLine(reference, outcomes)
        val stored = rows(batch)
        (written === n - n / 7) and (written === expected) and (stored === rows(reference)) and
          (stored.count(_._2 == "pending") === 0) and (stored.find(_._1 == n).map(_._3) must beSome(Option(n * 10L)))
      }
  }
}
