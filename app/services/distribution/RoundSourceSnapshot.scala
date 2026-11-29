package services.distribution

import org.intracer.wmua.Image
import play.api.libs.json.{Json, OFormat}
import scalikejdbc._
import services.imports.FileTitles

/** A round's explicit file source (V117, decided 2026-11-29: saved with the round, its list checked by
  * the round's fill job): each save writes a version, the round's latest is its source. A list version
  * keeps every non-empty line as submitted; the job resolves the lines on Commons and keeps the files
  * they name with the information Commons gave, apart from the shared `images` rows.
  */
object RoundSourceSnapshot {
  implicit val imageFormat: OFormat[Image] = Json.format[Image]

  /** The round's source on the review and rounds pages: a list's files eligible and not, its lines not
    * found (missing, unresolved, unreadable), and its lines still to look up.
    */
  final case class Summary(id: Long, mode: String, eligible: Int, ineligible: Int, notFound: Int, pending: Int)

  /** A source's modes (`round_source.mode`), a checked file's dispositions and a list line's outcomes,
    * as V117's CHECK constraints have them; the pages show each by its message key.
    */
  val Modes: Seq[String] = Seq("all", "category", "previous", "list")
  val Dispositions: Seq[String] = Seq("eligible", "ineligible")
  val Outcomes: Seq[String] = Seq("pending", "found", "renamed", "duplicate", "missing", "unreadable", "unresolved")

  /** The outcomes of a line that names no file. */
  val NotFound: Seq[String] = Seq("missing", "unresolved", "unreadable")

  /** A list's limits: its non-empty lines and its characters. */
  val MaxLines = 1000
  val MaxChars = 200000

  def summaries(roundIds: Seq[Long]): Map[Long, Summary] =
    if (roundIds.isEmpty) Map.empty else DB.readOnly { implicit session =>
      val latest = sql"""SELECT s.round_id, s.id, s.mode FROM round_source s JOIN
              (SELECT round_id, MAX(id) latest FROM round_source WHERE round_id IN ($roundIds) GROUP BY round_id) x
              ON x.latest = s.id""".map(rs => (rs.long(1), rs.long(2), rs.string(3))).list()
      val lists = latest.collect { case (_, id, "list") => id }
      val files = if (lists.isEmpty) Map.empty[Long, (Int, Int)] else
        sql"""SELECT source_id, COUNT(CASE WHEN disposition = 'eligible' THEN 1 END),
                     COUNT(CASE WHEN disposition = 'ineligible' THEN 1 END)
              FROM round_source_file WHERE source_id IN ($lists) GROUP BY source_id"""
          .map(rs => rs.long(1) -> (rs.int(2), rs.int(3))).list().toMap
      val lines = if (lists.isEmpty) Map.empty[Long, (Int, Int)] else
        sql"""SELECT source_id, COUNT(CASE WHEN outcome IN ($NotFound) THEN 1 END),
                     COUNT(CASE WHEN outcome = 'pending' THEN 1 END)
              FROM round_source_input WHERE source_id IN ($lists) GROUP BY source_id"""
          .map(rs => rs.long(1) -> (rs.int(2), rs.int(3))).list().toMap
      latest.map { case (roundId, id, mode) =>
        val (eligible, ineligible) = files.getOrElse(id, (0, 0))
        val (notFound, pending) = lines.getOrElse(id, (0, 0))
        roundId -> Summary(id, mode, eligible, ineligible, notFound, pending)
      }.toMap
    }

  /** A list's text with its line endings as LF: a browser posts a textarea's as CRLF. */
  def lines(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n')

  /** The list's non-empty lines: (line number, as submitted, outcome known on saving). A line with no
    * file title is `unreadable`, one with the title of an earlier line `duplicate`, the others
    * `pending` (looked up by the round's fill).
    */
  def parse(list: String): Seq[(Int, String, String)] = {
    val seen = scala.collection.mutable.Set.empty[String]
    lines(list).split("\n", -1).toSeq.zipWithIndex.collect {
      case (raw, index) if raw.trim.nonEmpty =>
        val title = FileTitles.title(raw.trim)
        val outcome = title match {
          case None                    => "unreadable"
          case Some(t) if seen(t)      => "duplicate"
          case Some(t)                 => seen.add(t); "pending"
        }
        (index + 1, raw, outcome)
    }
  }

  /** The list has a line to look up. */
  def readable(list: String): Boolean = parse(list).exists(_._3 == "pending")

  /** Over [[MaxLines]] non-empty lines or [[MaxChars]] characters. */
  def tooLong(list: String): Boolean = list.length > MaxChars || parse(list).size > MaxLines

  /** Writes the round's new source version, of `mode`, with a list's lines; in the round's
    * transaction, the round locked (no image is locked: the job looks the lines up).
    */
  def write(roundId: Long, contestId: Long, by: Long, mode: String, list: Option[String])(implicit
      session: DBSession): Long = {
    val id = sql"""INSERT INTO round_source (round_id, contest_id, checked_by, mode)
                   VALUES ($roundId, $contestId, $by, $mode)""".updateAndReturnGeneratedKey()
    val rows = list.filter(_ => mode == "list").toSeq.flatMap(parse).map { case (line, raw, outcome) =>
      Seq(id, line, raw, outcome)
    }
    if (rows.nonEmpty)
      SQL("INSERT INTO round_source_input (source_id, line_number, submitted, outcome) VALUES (?, ?, ?, ?)")
        .batch(rows: _*).apply()
    id
  }

  /** The round's list as saved (its non-empty lines), for the form. */
  def inputOf(roundId: Long): Option[String] = DistributionSource.currentList(roundId).map { id =>
    DB.readOnly { implicit session =>
      sql"SELECT submitted FROM round_source_input WHERE source_id = $id ORDER BY line_number"
        .map(_.string(1)).list().mkString("\n")
    }
  }
}
