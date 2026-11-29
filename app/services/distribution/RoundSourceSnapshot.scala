package services.distribution

import controllers.EditRound
import db.scalikejdbc.Round
import org.intracer.wmua.Image
import play.api.libs.json.{JsObject, Json, OFormat}
import scalikejdbc._

/** The settings and image metadata that were reviewed with a checked source. */
object RoundSourceSnapshot {
  implicit val imageFormat: OFormat[Image] = Json.format[Image]
  final case class Summary(id: Long, mode: String, eligible: Int, held: Int)

  /** A source's modes (`round_source.mode`), a checked file's dispositions and a list line's
    * outcomes, as V117's CHECK constraints have them; the pages show each by its message key.
    */
  val Modes: Seq[String] = Seq("all", "category", "previous", "list")
  val Dispositions: Seq[String] = Seq("pending", "eligible", "held")
  val Outcomes: Seq[String] = Seq("found", "renamed", "duplicate", "missing", "unreadable", "unresolved")

  def summaries(roundIds: Seq[Long]): Map[Long, Summary] =
    if (roundIds.isEmpty) Map.empty else DB.readOnly { implicit session =>
      sql"""SELECT s.round_id, s.id, s.mode,
                   COUNT(CASE WHEN f.disposition = 'eligible' THEN 1 END),
                   COUNT(CASE WHEN f.disposition = 'held' THEN 1 END)
            FROM round_source s JOIN
              (SELECT round_id, MAX(id) latest FROM round_source WHERE round_id IN ($roundIds) GROUP BY round_id) x
              ON x.latest = s.id
            LEFT JOIN round_source_file f ON f.source_id = s.id
            GROUP BY s.round_id, s.id, s.mode"""
        .map(rs => rs.long(1) -> Summary(rs.long(2), rs.string(3), rs.int(4), rs.int(5))).list().toMap
    }

  def filters(round: Round): JsObject = {
    val r = round.withFixedCategories.withCanonicalCategoryRule
    Json.obj("contest" -> r.contestId,
      "previous" -> r.previousIds, "category" -> r.category, "excludeCategory" -> r.excludeCategory,
      "categoryClause" -> r.categoryClause, "excludeRounds" -> r.excludeRounds,
      "excludeCoi" -> r.excludeCoi, "regions" -> r.regions, "monuments" -> r.monuments,
      "minMpx" -> r.minMpx, "minImageSize" -> r.minImageSize, "mediaType" -> r.mediaType,
      "specialNomination" -> r.specialNomination)
  }

  def settings(edit: EditRound): String =
    Json.stringify(filters(edit.round) + ("list" -> Json.toJson(edit.sourceFileList.map(lines))))

  /** A list's text with its line endings as LF: a browser posts a textarea's as CRLF. */
  def lines(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n')

  /** The original text is retained with the source version for a fresh check in review. */
  def inputOf(roundId: Long): Option[String] = DistributionSource.currentList(roundId).flatMap { id =>
    DB.readOnly { implicit session =>
      sql"SELECT settings_json FROM round_source WHERE id = $id".map(_.stringOpt(1)).single().flatten
    }.flatMap(text => scala.util.Try((Json.parse(text) \ "list").asOpt[String]).toOption.flatten)
  }
}
