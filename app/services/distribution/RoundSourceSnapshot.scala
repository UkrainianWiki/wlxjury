package services.distribution

import db.scalikejdbc.Round
import org.intracer.wmua.{CategoryOperation, Image}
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
    * found (missing, unresolved, unreadable), and its lines still to look up. A round from before sources
    * were recorded has no version (`id` None): its mode is what its settings establish
    * ([[legacyMode]]), or None.
    */
  final case class Summary(id: Option[Long], mode: Option[String], eligible: Int = 0, ineligible: Int = 0,
      notFound: Int = 0, pending: Int = 0, early: Int = 0, late: Int = 0, unknown: Int = 0, noTime: Int = 0,
      // an entries export's rows not `in` the round (Q8): not taken, counted apart from `notFound`
      skipped: Int = 0) {
    def recorded: Boolean = id.isDefined

    /** A list's files its round's upload-date rule left out (V121): counted among `ineligible`. */
    def dated: Boolean = early + late + unknown + noTime > 0
  }

  /** A source's modes (`round_source.mode`), a checked file's dispositions and a list line's outcomes,
    * as V117's CHECK constraints have them; the pages show each by its message key. `deleted`: a file
    * Commons gave but the tool had marked deleted on Commons when the version was resolved: not
    * eligible, so no fill of this version takes it (a version's dispositions never change, but for
    * `unknown`, below; a re-apply
    * in review writes a new version, which looks it up again). The page lists it under Not eligible.
    * `early`, `late`, `unknown`, `no_time` (V121): a file the other rules take that the round's upload-date
    * rule leaves out; a first upload not checked yet (`unknown`) is looked up again by each later fill, which
    * records it and the file's disposition by the rule (the one change a version's disposition gets);
    * `no_time`: Commons answered with no upload time, never asked again.
    */
  val Modes: Seq[String] = Seq("all", "category", "previous", "list")
  val Dispositions: Seq[String] = Seq("eligible", "ineligible", "deleted") ++ org.intracer.wmua.UploadWindow.Dispositions
  val Outcomes: Seq[String] = Seq("pending", "found", "renamed", "duplicate", "missing", "unreadable", "unresolved")

  /** The outcomes of a line that names no file. */
  val NotFound: Seq[String] = Seq("missing", "unresolved", "unreadable")

  /** A list's limits: its non-empty lines and its characters. */
  val MaxLines = 100000
  // an uploaded CSV file's list text (FormFileParser.MaxFileBytes); a typed or pasted list stays within the form's
  // 2 MB (RoundSourceController.MaxFormBytes), about 30,000 lines
  val MaxChars: Int = 10 * 1024 * 1024

  /** The longest list the round form shows in its box (R6a): a longer one (an uploaded file's) would not fit
    * the form's 2 MB when posted back; the form keeps it on the server instead (its `sourceListKept`).
    */
  val InlineChars = 500000

  /** The lines a version's write inserts per JDBC batch. */
  val InsertBatch = 1000

  /** A round's applied versions kept: its current one and the two before it (older ones go on a new save);
    * besides them, at most one proposed version of a source preview (V120).
    */
  val KeptVersions = 3

  /** The round only takes the files of a category (its rule's first category, not only an exclusion). */
  def includesCategory(round: Round): Boolean = {
    val rule = round.categoryRule
    rule.first.isDefined && rule.operation != CategoryOperation.Exclude && rule.operation != CategoryOperation.Unrestricted
  }

  /** The source a round's stored settings establish when none was recorded: its previous rounds, or a
    * category it only takes files from; else None (its files were chosen from the contest's by its
    * filters, which no setting records as a choice).
    */
  def legacyMode(round: Round): Option[String] =
    if (round.previousIds.nonEmpty) Some("previous") else if (includesCategory(round)) Some("category") else None

  /** The rounds' sources: each recorded one's latest version with a list's counts, else what the round's
    * settings establish.
    */
  def summariesFor(rounds: Seq[Round]): Map[Long, Summary] = {
    val recorded = summaries(rounds.flatMap(_.id))
    rounds.flatMap(r => r.id.map(id => id -> recorded.getOrElse(id, Summary(None, legacyMode(r))))).toMap
  }

  /** The rounds' current sources: each round's latest applied version (a source preview's proposed version,
    * V120, is never one).
    */
  def summaries(roundIds: Seq[Long]): Map[Long, Summary] =
    if (roundIds.isEmpty) Map.empty else DB.readOnly { implicit session =>
      val latest = sql"""SELECT s.round_id, s.id, s.mode FROM round_source s JOIN
              (SELECT round_id, MAX(id) latest FROM round_source WHERE round_id IN ($roundIds)
                 AND preview_job_id IS NULL GROUP BY round_id) x
              ON x.latest = s.id""".map(rs => (rs.long(1), rs.long(2), rs.string(3))).list()
      withListCounts(latest).toMap
    }

  /** What follows a line's file name when the line also gives the file's Commons page id (an uploaded
    * CSV's `file_id` column, [[RoundListCsv]]): `A.jpg<TAB>file_id=12345`. The name is read as any line's
    * ([[FileTitles.title]] reads up to a tab); the round's fill takes the file only if Commons gives it
    * under that page id (R6a: a `file_id` that disagrees is reported, never taken).
    */
  val GivenIdMarker = "\tfile_id="

  private val PageIdPattern = "[0-9]{1,18}".r

  /** What ends a line read from a round's entries export whose status there is not `in` (Q8, [[RoundListCsv]]):
    * `A.jpg<TAB>file_id=12345<TAB>round_status=dq`. Such a line names no file to take ([[titleOf]]: stored as
    * `unreadable`, never looked up nor a duplicate) and shows as not taken, with that status ([[Line.shownOutcome]]).
    */
  val SkippedMarker = "\tround_status="

  /** A status as a skipped line records it: `dq` or `deleted`, else `other` (one edited in the file). */
  def skippedCode(status: String): String =
    if (Seq(db.scalikejdbc.RoundImageJdbc.Status.Dq, db.scalikejdbc.RoundImageJdbc.Status.Deleted).contains(status)) status
    else "other"

  /** The status a line read from an entries export carries ([[SkippedMarker]]), if any. */
  def skippedStatus(raw: String): Option[String] = raw.lastIndexOf(SkippedMarker) match {
    case -1 => None
    case at => Some(raw.substring(at + SkippedMarker.length).trim)
  }

  /** The line without a skipped row's status ([[SkippedMarker]]). */
  private def withoutSkipped(raw: String): String = raw.lastIndexOf(SkippedMarker) match {
    case -1 => raw
    case at => raw.substring(0, at)
  }

  /** The line without the page id it gives, if any ([[GivenIdMarker]]). */
  def nameOf(raw: String): String = {
    val line = withoutSkipped(raw)
    line.lastIndexOf(GivenIdMarker) match {
      case -1 => line
      case at => line.substring(0, at)
    }
  }

  /** The page id the line gives: None if it gives none, Some(None) if what it gives is no page id (not
    * a whole number above 0: `1.49673E+08`, `149,673`), Some(Some(id)) otherwise.
    */
  def givenId(raw: String): Option[Option[Long]] =
    givenIdText(raw).map(cell => Option.when(PageIdPattern.matches(cell))(cell.toLong).filter(_ > 0))

  /** What the line gives as its page id, as entered (trimmed), a page id or not (`1.49673E+08`); None if it
    * gives none.
    */
  def givenIdText(raw: String): Option[String] = {
    val line = withoutSkipped(raw)
    line.lastIndexOf(GivenIdMarker) match {
      case -1 => None
      case at => Some(line.substring(at + GivenIdMarker.length).trim)
    }
  }

  /** The line's file title; none for a line whose given page id is no page id, or for an entries export's row not
    * `in` the round (Q8: both stored as `unreadable`).
    */
  def titleOf(raw: String): Option[String] =
    if (givenId(raw).contains(None) || skippedStatus(raw).isDefined) None else FileTitles.title(nameOf(raw).trim)

  /** The summary of one version, applied or proposed (a source preview's, V120), if it exists. */
  def summaryOf(sourceId: Long): Option[Summary] = DB.readOnly { implicit session =>
    val version = sql"SELECT round_id, id, mode FROM round_source WHERE id = $sourceId"
      .map(rs => (rs.long(1), rs.long(2), rs.string(3))).single().toSeq
    withListCounts(version).headOption.map(_._2)
  }

  /** The versions (round, id, mode), each with a list's counts of files (by disposition, V121) and lines. */
  private def withListCounts(latest: Seq[(Long, Long, String)])(implicit session: DBSession): Seq[(Long, Summary)] = {
    val lists = latest.collect { case (_, id, "list") => id }
    val files = if (lists.isEmpty) Map.empty[Long, (Int, Int, Int, Int, Int, Int)] else
      sql"""SELECT source_id, COUNT(CASE WHEN disposition = 'eligible' THEN 1 END),
                   COUNT(CASE WHEN disposition <> 'eligible' THEN 1 END),
                   COUNT(CASE WHEN disposition = 'early' THEN 1 END), COUNT(CASE WHEN disposition = 'late' THEN 1 END),
                   COUNT(CASE WHEN disposition = 'unknown' THEN 1 END), COUNT(CASE WHEN disposition = 'no_time' THEN 1 END)
            FROM round_source_file WHERE source_id IN ($lists) GROUP BY source_id"""
        .map(rs => rs.long(1) -> (rs.int(2), rs.int(3), rs.int(4), rs.int(5), rs.int(6), rs.int(7))).list().toMap
    // an entries export's rows not `in` the round (Q8): counted apart from the lines that name no file; the marker
    // compared as bytes, as [[skippedStatus]] reads it (the column's collation is case-insensitive)
    val lines = if (lists.isEmpty) Map.empty[Long, (Int, Int, Int)] else
      sql"""SELECT source_id, COUNT(CASE WHEN outcome IN ($NotFound) AND LOCATE(BINARY $SkippedMarker, submitted) = 0 THEN 1 END),
                   COUNT(CASE WHEN outcome = 'pending' THEN 1 END),
                   COUNT(CASE WHEN outcome = 'unreadable' AND LOCATE(BINARY $SkippedMarker, submitted) > 0 THEN 1 END)
            FROM round_source_input WHERE source_id IN ($lists) GROUP BY source_id"""
        .map(rs => rs.long(1) -> (rs.int(2), rs.int(3), rs.int(4))).list().toMap
    latest.map { case (roundId, id, mode) =>
      val (eligible, ineligible, early, late, unknown, noTime) = files.getOrElse(id, (0, 0, 0, 0, 0, 0))
      val (notFound, pending, skipped) = lines.getOrElse(id, (0, 0, 0))
      roundId -> Summary(Some(id), Some(mode), eligible, ineligible, notFound, pending, early, late, unknown, noTime,
        skipped)
    }
  }

  /** A list's text with its line endings as LF: a browser posts a textarea's as CRLF. */
  def lines(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n')

  /** The list's non-empty lines: (line number, as submitted, outcome known on saving). A line with no
    * file title is `unreadable`, one with the title of an earlier line `duplicate`, the others
    * `pending` (looked up by the round's fill). A line that gives a page id (an uploaded CSV's `file_id`)
    * is never a duplicate by its title, nor makes a later line one: its file is known only once the fill
    * checks the id (a wrong id on an earlier line must not shadow a later right one), and the fill marks
    * two lines naming one file a duplicate by its page id.
    */
  def parse(list: String): Seq[(Int, String, String)] =
    Option(ParseMemo.get) match {
      case Some(memo) if list.length >= MemoMinChars => memo.getOrElseUpdate(list, parseLines(list))
      case _                                       => parseLines(list)
    }

  /** A request's long lists parsed once (R6a, #258: the form's checks, the service's and the version's write all
    * read them): within [[withParseMemo]] only, on the thread that runs the request's action, by the text
    * (its hash cached by the string), and dropped when the request ends, so nothing outlives it.
    * Short lists are parsed each time.
    */
  private val ParseMemo = new ThreadLocal[scala.collection.mutable.Map[String, Seq[(Int, String, String)]]]
  private val MemoMinChars = 100000

  /** `f`, with the long lists it parses parsed once ([[parse]]); the memo dropped after, however `f` ends. */
  def withParseMemo[A](f: => A): A =
    if (ParseMemo.get != null) f
    else {
      ParseMemo.set(scala.collection.mutable.Map.empty[String, Seq[(Int, String, String)]])
      try f finally ParseMemo.remove()
    }

  private def parseLines(list: String): Seq[(Int, String, String)] = {
    val seen = scala.collection.mutable.Set.empty[String]
    lines(list).split("\n", -1).toSeq.zipWithIndex.collect {
      case (raw, index) if raw.trim.nonEmpty =>
        val title = titleOf(raw)
        val byTitle = givenId(raw).isEmpty
        val outcome = title match {
          case None                          => "unreadable"
          case Some(t) if byTitle && seen(t) => "duplicate"
          case Some(t)                       => if (byTitle) seen.add(t); "pending"
        }
        (index + 1, raw, outcome)
    }
  }

  /** The two texts have the same non-empty lines, each trimmed: a list posted back as the form showed it
    * (a browser's CRLF line endings, a last line break, spaces around a line).
    */
  def sameLines(a: String, b: String): Boolean = parse(a).map(_._2.trim) == parse(b).map(_._2.trim)

  /** The list has a line to look up. */
  def readable(list: String): Boolean = parse(list).exists(_._3 == "pending")

  /** Over [[MaxLines]] non-empty lines or [[MaxChars]] characters. */
  def tooLong(list: String): Boolean = list.length > MaxChars || parse(list).size > MaxLines

  /** Writes the round's new source version, of `mode`, with a list's lines; in the round's
    * transaction, the round locked (no image is locked: the job looks the lines up). The round's applied
    * versions before the last [[KeptVersions]] are deleted with their lines and files: no job can use them (a
    * version's job runs only while it is the round's current one, and none runs now, under the lock).
    * Lock order: round, then `round_source`, then its lines (db practices §7.1).
    *
    * With `previewJobId` (R2b, V120): a source preview's proposed version, written after its job in the
    * preview's queueing transaction ([[SourcePreviewService]]); never the round's current one
    * ([[DistributionSource.currentSource]]), and outside the applied versions' retention (a round keeps at
    * most one: [[deleteProposed]] before it is written).
    *
    * @param retain delete the applied versions past [[KeptVersions]] now; R4's apply of a source edit writes its
    *               version without (its base version must outlive the job, for a later undo) and calls [[retain]]
    *               at its end
    */
  def write(roundId: Long, contestId: Long, by: Long, mode: String, list: Option[String],
      previewJobId: Option[Long] = None, retain: Boolean = true)(implicit session: DBSession): Long = {
    val id = sql"""INSERT INTO round_source (round_id, contest_id, checked_by, mode, preview_job_id)
                   VALUES ($roundId, $contestId, $by, $mode, $previewJobId)""".updateAndReturnGeneratedKey()
    val rows = list.filter(_ => mode == "list").toSeq.flatMap(parse).map { case (line, raw, outcome) =>
      Seq(id, line, raw, outcome)
    }
    // a JDBC batch per InsertBatch lines (a list of up to MaxLines), in this transaction
    rows.grouped(InsertBatch).foreach(batch =>
      SQL("INSERT INTO round_source_input (source_id, line_number, submitted, outcome) VALUES (?, ?, ?, ?)")
        .batch(batch: _*).apply())
    if (previewJobId.isEmpty && retain) this.retain(roundId)
    id
  }

  /** Deletes the round's applied versions before its last [[KeptVersions]] (a source preview's proposed version,
    * `preview_job_id` set, is never counted nor deleted here), with their lines and files (the round locked: no job
    * of it uses them). [[write]]'s, and R4's apply's at its end.
    */
  def retain(roundId: Long)(implicit session: DBSession): Int = {
    val superseded = sql"""SELECT id FROM round_source WHERE round_id = $roundId AND preview_job_id IS NULL
                           ORDER BY id DESC LIMIT 1000 OFFSET $KeptVersions""".map(_.long(1)).list()
    if (superseded.nonEmpty) sql"DELETE FROM round_source WHERE id IN ($superseded)".update() else 0
  }

  /** R4's apply of a list's source edit: the preview's proposed version (V120) made the round's current one, its
    * `preview_job_id` cleared (its id is above the base's). Lock order: round, then `round_source`.
    *
    * @return whether the preview job had a version to promote
    */
  def promote(previewJobId: Long)(implicit session: DBSession): Boolean =
    sql"UPDATE round_source SET preview_job_id = NULL WHERE preview_job_id = $previewJobId".update() > 0

  /** The shared `images` rows a fill of the version `sourceId` needs and a source preview's version lacks (R2b: a
    * preview stores a file whose first upload is unknown in its version only): every file it may take (eligible, or
    * unknown, which a fill's `uploads` phase may make eligible) with no shared row, inserted from the version's
    * checked information, with the first upload the version recorded (if checked). R4's apply of a list, as it
    * promotes the version; the round is locked (round, `round_source`, then `images`).
    *
    * @return how many rows were inserted
    */
  def insertSharedRows(sourceId: Long)(implicit session: DBSession): Int = {
    val missing = sql"""SELECT sf.page_id, sf.checked_info, sf.first_upload_ms, sf.original_uploader, sf.first_upload_checked
          FROM round_source_file sf WHERE sf.source_id = $sourceId
            AND sf.disposition IN (${DistributionSource.TakeableDispositions.toSeq})
            AND NOT EXISTS (SELECT 1 FROM images i WHERE i.page_id = sf.page_id) ORDER BY sf.page_id"""
      .map(rs => (Json.parse(rs.string(2)).as[Image](imageFormat), rs.longOpt(3), rs.stringOpt(4), rs.boolean(5))).list()
    if (missing.isEmpty) 0
    else {
      db.scalikejdbc.ImageJdbc.insertIgnore(missing.map(_._1))
      services.imports.FirstUploadIntake.write(missing.collect { case (image, ms, uploader, true) =>
        image.pageId -> services.imports.CommonsSource.FirstUpload(ms.map(java.time.Instant.ofEpochMilli), uploader)
      }.toMap)
      missing.size
    }
  }

  // ── a source preview's proposed version (R2b, V120) ──────────────────────────

  /** The proposed version a source preview job wrote, if it is still kept. */
  def proposedOf(jobId: Long)(implicit session: DBSession = AutoSession): Option[Long] =
    sql"SELECT id FROM round_source WHERE preview_job_id = $jobId".map(_.long(1)).single()

  /** Deletes the round's proposed versions (it keeps at most one), with their lines and files: a new
    * preview's queueing transaction, the round locked (round, then `round_source`).
    */
  def deleteProposed(roundId: Long)(implicit session: DBSession): Int =
    sql"DELETE FROM round_source WHERE round_id = $roundId AND preview_job_id IS NOT NULL".update()

  /** Deletes the proposed version of the preview job `jobId` (its Cancel: `job`, `round`, `round_source`). */
  def deleteProposedOf(jobId: Long)(implicit session: DBSession): Int =
    sql"DELETE FROM round_source WHERE preview_job_id = $jobId".update()

  /** The version's files whose first upload is not checked yet (`unknown`, V121) that round `roundId` has no row
    * of: those a fill's `uploads` phase may still add (the source preview's "not checked yet" count of a list).
    */
  def uncheckedOutside(sourceId: Long, roundId: Long)(implicit session: DBSession): Long =
    sql"""SELECT COUNT(*) FROM round_source_file sf WHERE sf.source_id = $sourceId AND sf.disposition = 'unknown'
          AND NOT EXISTS (SELECT 1 FROM round_image ri WHERE ri.round_id = $roundId AND ri.page_id = sf.page_id)"""
      .map(_.long(1)).single().getOrElse(0L)

  /** The proposed version's lookup undone, for a Retry that starts the preview again from the start: its files
    * deleted and each line's outcome as on saving ([[parse]]: unreadable, a duplicate title, else pending).
    * Under the round's lock (`job`, `round`, `round_source_file`, `round_source_input`).
    */
  def resetLookup(sourceId: Long)(implicit session: DBSession): Unit = {
    sql"DELETE FROM round_source_file WHERE source_id = $sourceId".update()
    val lines = sql"SELECT line_number, submitted FROM round_source_input WHERE source_id = $sourceId ORDER BY line_number"
      .map(rs => rs.int(1) -> rs.string(2)).list()
    // as [[parse]] has them (a line giving a file_id, R6a, never a duplicate by its title), in JDBC batches
    val seen = scala.collection.mutable.Set.empty[String]
    val rows = lines.map { case (number, raw) =>
      val byTitle = givenId(raw).isEmpty
      val outcome = titleOf(raw) match {
        case None                          => "unreadable"
        case Some(t) if byTitle && seen(t) => "duplicate"
        case Some(t)                       => if (byTitle) seen.add(t); "pending"
      }
      Seq(outcome, sourceId, number)
    }
    rows.grouped(InsertBatch).foreach(batch =>
      SQL("UPDATE round_source_input SET outcome = ?, page_id = NULL WHERE source_id = ? AND line_number = ?")
        .batch(batch: _*).apply())
  }

  /** The round's list as saved (its non-empty lines), for the form. */
  def inputOf(roundId: Long): Option[String] = DistributionSource.currentList(roundId).map(versionInput)

  /** A list version's lines as submitted (a source preview's proposed version: its "Preview again" posts them). */
  def versionInput(sourceId: Long): String =
    DB.readOnly { implicit session =>
      sql"SELECT submitted FROM round_source_input WHERE source_id = $sourceId ORDER BY line_number"
        .map(_.string(1)).list().mkString("\n")
    }

  // ── a list version's page (RoundSourceController.browse) ────────────────────

  /** A named file of a line: its checked information and whether the shared file information differed. */
  final case class File(pageId: Long, title: String, disposition: String, checked: Image, localDifferent: Boolean)

  /** A line as submitted, its outcome, and the file it names (found or renamed); `pageId`: the line's
    * stored page id (also that of a duplicate, and of a [[Mismatch]] line).
    */
  final case class Line(number: Int, submitted: String, outcome: String, file: Option[File], pageId: Option[Long] = None) {

    /** The line's file name as entered, without the page id it gives. */
    def name: String = nameOf(submitted)

    /** The page id the line gives (an uploaded CSV's `file_id`), if it is one. */
    def givenPageId: Option[Long] = givenId(submitted).flatten

    /** The `file_id` the line gives as entered, a page id or not ([[BadId]]); empty if it gives none. */
    def givenIdText: String = RoundSourceSnapshot.givenIdText(submitted).getOrElse("")

    /** Its outcome, with the two a line giving a page id may have ([[DerivedOutcomes]]): `mismatch`, a
      * name whose file Commons gives under another page id (stored as `unresolved` with that page id: an
      * unresolved line otherwise names no file), and `badid`, a given page id that is none (stored as
      * `unreadable`).
      */
    def shownOutcome: String = (outcome, skippedStatus(submitted)) match {
      // its status normalised as the reading records it ([[skippedCode]]): a hand-typed marker is `other`
      case ("unreadable", Some(status)) => Skipped + "_" + skippedCode(status)
      case _ => outcomeOf
    }

    private def outcomeOf: String = outcome match {
      case "unresolved" if pageId.isDefined && givenPageId.isDefined => Mismatch
      case "unreadable" if givenId(submitted).contains(None)   => BadId
      case other                                               => other
    }

    /** Its status's message key: a named file's eligibility, else its outcome. */
    def statusKey: String = file.fold(s"round.source.outcome.$shownOutcome")(f => s"round.source.status.${f.disposition}")

    /** Its status as a code, for the line report: a named file's disposition, else its outcome. */
    def status: String = file.fold(shownOutcome)(_.disposition)
  }

  /** An entries export's row not `in` the round (Q8): not taken, by its status there (stored as `unreadable`).
    * Defined before [[DerivedOutcomes]], which reads them: an object's vals are set in order.
    */
  val Skipped = "skipped"
  val SkippedOutcomes: Seq[String] = Seq("dq", "deleted", "other").map(Skipped + "_" + _)

  /** A line whose `file_id` disagrees with the page id Commons gives for its name: not taken (R6a). */
  val Mismatch = "mismatch"

  /** A line whose `file_id` is no page id. */
  val BadId = "badid"

  /** The outcomes a line may show besides [[Outcomes]] (no stored value of their own: [[Line.shownOutcome]]): a
    * line giving a page id's two, which count as not found, and an entries export's row not `in` the round's
    * ([[SkippedOutcomes]]), counted apart ([[Summary.skipped]], [[Show.SkippedLines]]).
    */
  val DerivedOutcomes: Seq[String] = Seq(Mismatch, BadId) ++ SkippedOutcomes

  /** The lines of a status: all, eligible, not eligible (or marked deleted), not found. */
  object Show {
    val All = "all"
    val Eligible = "eligible"
    val Ineligible = "ineligible"
    val NotFoundLines = "notfound"
    /** An entries export's rows not `in` the round (Q8): their own lines, apart from "not found". */
    val SkippedLines = "skipped"
    val Values: Seq[String] = Seq(All, Eligible, Ineligible, NotFoundLines, SkippedLines)
  }

  /** The list version's round and contest, and its preview job if it is a source preview's proposed version
    * (V120); None if it is no list's.
    */
  def listRound(sourceId: Long): Option[(Long, Long, Option[Long])] = DB.readOnly { implicit s =>
    sql"SELECT round_id, contest_id, preview_job_id FROM round_source WHERE id = $sourceId AND mode = 'list'"
      .map(rs => (rs.long(1), rs.long(2), rs.longOpt(3))).single()
  }

  private val linesJoin = sqls"""FROM round_source_input i LEFT JOIN round_source_file f
    ON f.source_id = i.source_id AND f.page_id = i.page_id AND i.outcome IN ('found', 'renamed')"""

  private def showing(show: String): SQLSyntax = show match {
    case Show.Eligible      => sqls"AND i.outcome IN ('found', 'renamed') AND f.disposition = 'eligible'"
    case Show.Ineligible    => sqls"AND i.outcome IN ('found', 'renamed') AND f.disposition <> 'eligible'"
    // the marker compared as bytes (the column's collation is case-insensitive; [[skippedStatus]] isn't)
    case Show.NotFoundLines => sqls"AND i.outcome IN ($NotFound) AND LOCATE(BINARY $SkippedMarker, i.submitted) = 0"
    case Show.SkippedLines  => sqls"AND i.outcome = 'unreadable' AND LOCATE(BINARY $SkippedMarker, i.submitted) > 0"
    case _                  => sqls""
  }

  /** The number of the version's lines of `show`. */
  def lineCount(sourceId: Long, show: String): Int = DB.readOnly { implicit s =>
    sql"SELECT COUNT(*) $linesJoin WHERE i.source_id = $sourceId ${showing(show)}".map(_.int(1)).single().getOrElse(0)
  }

  /** A page of the version's lines of `show`, in order. */
  def linesPage(sourceId: Long, show: String, limit: Int, offset: Int): Seq[Line] = DB.readOnly { implicit s =>
    sql"""SELECT $lineColumns $linesJoin WHERE i.source_id = $sourceId ${showing(show)}
          ORDER BY i.line_number LIMIT $limit OFFSET $offset""".map(line).list()
  }

  /** The version's next `limit` lines after line `after`, in order (its primary key's range): the line report's
    * windows ([[controllers.RoundSourceController.report]], streamed, a list has up to [[MaxLines]]).
    */
  def linesAfter(sourceId: Long, after: Int, limit: Int): Seq[Line] = DB.readOnly { implicit s =>
    sql"""SELECT $lineColumns $linesJoin WHERE i.source_id = $sourceId AND i.line_number > $after
          ORDER BY i.line_number LIMIT $limit""".map(line).list()
  }

  /** All of the version's lines, in order (specs; a page reads [[linesPage]], the report [[linesAfter]]). */
  def allLines(sourceId: Long): Seq[Line] = linesPage(sourceId, Show.All, MaxLines, 0)

  private val lineColumns = sqls"""i.line_number, i.submitted, i.outcome, i.page_id, f.checked_title, f.disposition,
    f.checked_info, f.local_info"""

  private def line(rs: WrappedResultSet): Line = {
    val file = for (id <- rs.longOpt(4); title <- rs.stringOpt(5); disposition <- rs.stringOpt(6)) yield {
      val checked = Json.parse(rs.stringOpt(7).getOrElse("{}")).as[Image](imageFormat)
      val different = rs.stringOpt(8).exists(local => Json.parse(local).as[Image](imageFormat) != checked.copy(pageUrl = None))
      File(id, title, disposition, checked, different)
    }
    Line(rs.int(1), rs.string(2), rs.string(3), file, rs.longOpt(4))
  }

  /** The first line of the version naming each file it found (found or renamed): the entries export's. */
  def lineOfFiles(sourceId: Long): Map[Long, Int] = DB.readOnly { implicit s =>
    sql"""SELECT page_id, MIN(line_number) FROM round_source_input
          WHERE source_id = $sourceId AND outcome IN ('found', 'renamed') AND page_id IS NOT NULL GROUP BY page_id"""
      .map(rs => rs.long(1) -> rs.int(2)).list().toMap
  }
}
