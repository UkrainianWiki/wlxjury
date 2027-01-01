package controllers
package round.files

import db.scalikejdbc._
import play.api.libs.json.Json
import scalikejdbc._
import services.distribution.RoundSourceSnapshot
import testkit.{AppDbSpecBase, RoundPhaseFixtures}
import ua.org.wikimedia.wlx.jury.Image

/** List versions written as a round's fill leaves them, for the specs of Matching files' lines tab
  * ([[RoundFilesLinesSpec]], [[RoundFilesStatementsSpec]]).
  */
trait RoundListVersions { self: AppDbSpecBase with RoundPhaseFixtures =>

  import RoundListVersions.L

  /** A version of `r`'s source (`mode`), with `lines`; a proposed one of the source preview `preview`. Written after the
    * round's others: its current source unless it is proposed or another is written after it.
    */
  def version(c: PhaseContest, r: Round, lines: Seq[L], mode: String = "list", preview: Option[Long] = None)
      : Long = {
    val id = sql"""INSERT INTO round_source (round_id, contest_id, checked_by, mode, preview_job_id)
        VALUES (${r.getId}, ${c.id}, ${c.admin.getId}, $mode, $preview)""".updateAndReturnGeneratedKey()
    lines.zipWithIndex.foreach { case (l, i) =>
      sql"""INSERT INTO round_source_input (source_id, line_number, submitted, outcome, page_id)
          VALUES ($id, ${i + 1}, ${l.submitted}, ${l.outcome}, ${l.pageId})""".update()
      for (p <- l.pageId; d <- l.disposition) {
        val info =
          Json.stringify(Json.toJson(Image(p, l.submitted))(RoundSourceSnapshot.imageFormat))
        sql"""INSERT INTO round_source_file (source_id, page_id, checked_title, checked_info, disposition, reason)
            VALUES ($id, $p, ${l.submitted}, $info, $d, ${l.reason})""".update()
      }
    }
    id
  }

  /** Five lines, one of each sub-tab: eligible, not eligible for its size and as a conflict of interest, not found, and
    * an entries export's row not taken (skipped).
    */
  def five(c: PhaseContest): Seq[L] = Seq(
    L("File:Eligible.jpg", "found", Some(c.id * 1000 + 1), Some("eligible")),
    L("File:Small.jpg", "found", Some(c.id * 1000 + 2), Some("ineligible"), Some("mpx")),
    L("File:Author.jpg", "found", Some(c.id * 1000 + 3), Some("ineligible"), Some("coi")),
    L("File:Missing.jpg", "missing"),
    L("File:Gone.jpg\tfile_id=7\tround_status=dq", "unreadable"))
}

object RoundListVersions {

  /** A line of a list version: as submitted, its outcome, and the file it names with that file's disposition and why
    * it is not eligible.
    */
  final case class L(submitted: String, outcome: String, pageId: Option[Long] = None,
      disposition: Option[String] = None, reason: Option[String] = None)
}
