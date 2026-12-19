package services.distribution

import db.scalikejdbc.RoundImageJdbc
import de.siegmar.fastcsv.reader.{CommentStrategy, CsvParseException, CsvReader, CsvRecordHandler, FieldMismatchStrategy}
import services.imports.FileTitles

import java.io.StringReader
import java.lang.{StringBuilder => JStringBuilder}
import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, CodingErrorAction, StandardCharsets}
import java.util.Locale
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

/** An uploaded CSV file as a round's file list (R6a, docs/plans/2026-11-28-round-editing-parity.md R6): the
  * file becomes the list's text, one line per row, so that it goes through the pasted list's pipeline
  * ([[RoundSourceSnapshot.parse]], the version's lines, the fill's lookup) with each line numbered as the
  * file's row (a spreadsheet's row: the header is row 1).
  *
  *  - **With a header row** (its first non-empty row names a `filename` column, else `img_name`, and
  *    optionally `file_id`, in any case, a BOM ignored; comma, semicolon or tab separated): each later row's
  *    file name, with its `file_id` after [[RoundSourceSnapshot.GivenIdMarker]]; other columns are ignored.
  *    A header with only `file_id` is refused (page ids alone aren't looked up). A round's entries export
  *    (`controllers.RoundSourceController.entries`: its header has `status` and `added_how`) gives only its files
  *    with status `in` to take (the maintainer's decision Q8 of 2026-11-30): another row's line carries its status
  *    ([[RoundSourceSnapshot.SkippedMarker]]), so the line report lists it as not taken, and why. A file whose header is one
  *    cell, `filename`, is read as a list after its header (a name may hold a comma); a header with empty
  *    cells after it (a spreadsheet's stray columns) is read as columns.
  *  - **Without one:** one file name or Commons link per line, as pasted; a line that is one quoted CSV
  *    cell is that cell, and one whose opening quote is never closed is refused ([[UnclosedKey]], its row).
  *  - **Columns named otherwise, or none named** (the maintainer, 2026-12-02: a filename column was a rule
  *    nobody could guess): when the first line has several cells and is no file name, or names file_id but
  *    no file name column, the column of file names is found by what its cells hold ([[byContent]]: a file
  *    extension, `File:`, a Commons link), over the file's first [[SampleRows]] rows; the first row is a
  *    header when its cell there is no file name (a file_id column then named by it is read too). No such
  *    column: [[NoColumnKey]].
  *
  * A cell that starts with `'` before a character the formula guard protects (a formula's, or `'`) has that
  * one `'` removed, so that a CSV this tool wrote (`controllers.Csv.uploadText`, Montage's downloads alike) reads
  * back unchanged ([[unguard]]).
  * The bytes are UTF-8 (a BOM ignored), or UTF-16 with its BOM; anything else is refused, never guessed.
  * A refusal is a message key ([[Refused]]), never a parser's text.
  *
  * Records are read by FastCSV 4.4.1 (the maintainer's choice of 2026-11-30, #258), one pass over the decoded
  * text, linear in it (at most `controllers.FormFileParser.MaxFileBytes`; secure-coding §18), with explicit
  * limits ([[MaxFields]], [[MaxFieldChars]]): RFC 4180 quoting, `""` a quote inside a quoted cell; a quote
  * only opens a quoted cell at a cell's start (elsewhere it is text: Commons titles may hold `"`); text after a
  * closing quote is kept, merged with the quoted text (`"Hello" bar.jpg` is `Hello bar.jpg`); empty lines are
  * rows. An unclosed quote is refused, never read silently to the end (`allowUnclosedQuote(false)`: FastCSV's
  * default is to allow it), naming the row where its record began ([[UnclosedKey]]); any other parse failure
  * is [[UnreadableKey]]; the library's message is never shown or logged (it may quote the input). Only CR
  * and LF end a line (scala-csv also ended one at U+0085, U+2028 and U+2029, which are now cell text).
  * The rows are the list's lines: past [[RoundSourceSnapshot.MaxLines]] rows that name a file, or
  * [[RoundSourceSnapshot.MaxChars]] characters, the reading stops with the list's own refusal
  * ([[TooLongKey]]).
  */
object RoundListCsv {

  /** A file the tool can't take, by its message key and arguments. */
  final case class Refused(key: String, args: Seq[Any] = Nil)

  val EmptyKey = "round.source.csv.empty"
  val EncodingKey = "round.source.csv.encoding"
  val UnreadableKey = "round.source.csv.unreadable"
  val NoColumnKey = "round.source.csv.no.column"
  val NoNameKey = "round.source.csv.no.name"

  /** The file ended inside a quoted cell: the row where its record began. */
  val UnclosedKey = "round.source.csv.unclosed"

  /** A file over the list's limits: the form's own message, with the limits. */
  val TooLongKey = "round.source.list.too.long"

  /** The file name's columns, by preference (Montage's too). */
  val NameColumns: Seq[String] = Seq("filename", "img_name")
  val IdColumn = "file_id"

  /** An entries export's columns (`controllers.RoundSourceController.EntriesHeader`): with both, a row's status. */
  val StatusColumn = "status"
  val AddedHowColumn = "added_how"

  /** The separators a header row is read with, in this order. */
  val Delimiters: Seq[Char] = Seq(',', ';', '\t')

  /** The rows [[byContent]] looks at to find the column of file names. */
  val SampleRows = 200

  /** The reader's limits, set rather than left at FastCSV's defaults: columns a row may have, and characters a
    * cell (and a row) may hold: more than a 10 MB file decodes to, so a file within the upload limit is never
    * refused by them, and its unclosed quote is reported as such.
    */
  val MaxFields = 1024
  val MaxFieldChars: Int = 11 * 1024 * 1024

  /** The reader for `separator` (FastCSV: see the object's comment). */
  private def reader(separator: Char): CsvReader.CsvReaderBuilder =
    CsvReader.builder().fieldSeparator(separator).quoteCharacter('"').commentStrategy(CommentStrategy.NONE)
      .skipEmptyLines(false).allowUnclosedQuote(false).allowExtraCharsAfterClosingQuote(true)
      .trimWhitespacesAroundQuotes(false).extraFieldStrategy(FieldMismatchStrategy.IGNORE)
      .missingFieldStrategy(FieldMismatchStrategy.IGNORE)

  private def handler(): CsvRecordHandler =
    CsvRecordHandler.builder().maxFields(MaxFields).maxFieldSize(MaxFieldChars).maxRecordSize(MaxFieldChars).build()

  private def tooLong = Refused(TooLongKey, Seq(RoundSourceSnapshot.MaxLines, RoundSourceSnapshot.MaxChars))

  /** The list's text of an uploaded file, or why it can't be taken. */
  def toList(bytes: Array[Byte]): Either[Refused, String] =
    decode(bytes).flatMap { decoded =>
      // the decoded text read in place: from after a BOM, its lines ended by CRLF, LF or CR (no copy of it)
      val text = decoded
      val start = if (text.startsWith(Bom)) Bom.length else 0
      val lines = new Lines(text, start)
      // the blank lines before the first one with text: rows too (their numbers count)
      var blank = 0
      var first: Option[String] = None
      while (first.isEmpty && lines.hasNext) {
        val line = lines.next()
        if (line.trim.nonEmpty) first = Some(line) else blank += 1
      }
      first match {
        case None       => Left(Refused(EmptyKey))
        case Some(line) =>
          val out = new ListText
          header(line) match {
            case Some((separator, columns)) => withHeader(text, start, blank + 1, separator, columns, lines, out)
            case None                       => withoutHeader(text, start, blank, line, lines, out)
          }
      }
    }

  /** A text's lines from `start`, one at a time, each ended by CRLF, LF or CR (as FastCSV ends a row), never
    * holding them all and never copying the whole text.
    */
  private final class Lines(text: String, start: Int) extends Iterator[String] {
    private var at = start
    private var done = false
    def hasNext: Boolean = !done
    def next(): String = {
      var end = at
      while (end < text.length && text.charAt(end) != '\n' && text.charAt(end) != '\r') end += 1
      val line = text.substring(at, end)
      if (end >= text.length) done = true
      else
        at = if (text.charAt(end) == '\r' && end + 1 < text.length && text.charAt(end + 1) == '\n') end + 2 else end + 1
      line
    }
  }

  /** The list's text being written, a line per row; false from [[add]] past the list's limits. */
  private final class ListText {
    private val text = new JStringBuilder
    private var count = 0
    private var named = 0

    def add(line: String): Boolean = {
      if (count > 0) text.append('\n')
      text.append(line)
      count += 1
      if (line.trim.nonEmpty) named += 1
      named <= RoundSourceSnapshot.MaxLines && text.length <= RoundSourceSnapshot.MaxChars
    }

    def result: String = text.toString

    /** The rows added so far. */
    def rows: Int = count
  }

  /** UTF-8 (its BOM dropped later), or UTF-16 by its BOM; strictly, a byte that isn't refused. */
  private def decode(bytes: Array[Byte]): Either[Refused, String] = {
    def bom(b: Int*) = bytes.length >= b.size && b.indices.forall(i => (bytes(i) & 0xff) == b(i))
    val (charset, skip) =
      if (bom(0xff, 0xfe)) (StandardCharsets.UTF_16LE, 2)
      else if (bom(0xfe, 0xff)) (StandardCharsets.UTF_16BE, 2)
      else (StandardCharsets.UTF_8, 0)
    try Right(charset.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes, skip, bytes.length - skip)).toString)
    catch { case _: CharacterCodingException => Left(Refused(EncodingKey)) }
  }

  private val Bom = new String(Character.toChars(0xfeff))

  private def key(cell: String): String = cell.replace(Bom, "").trim.toLowerCase(Locale.ROOT)

  /** A line's cells with `separator`, if it is one whole record (none if a quote is left open, or malformed). */
  private def cells(line: String, separator: Char): Option[Seq[String]] =
    try Some(reader(separator).ofSingleCsvRecord(handler(), line).getFields.asScala.toSeq)
    catch { case NonFatal(_) => None }

  /** The first non-empty line's separator and column keys, if it is a header (it names a file name or a
    * file_id column, read with one of [[Delimiters]]).
    */
  private def header(line: String): Option[(Char, Seq[String])] =
    Delimiters.iterator.flatMap { separator =>
      cells(line, separator).map(_.map(key)).filter(keys => keys.exists((NameColumns :+ IdColumn).contains))
        .map(separator -> _)
    }.nextOption()

  /** A file with a header at row `headerRow` (its rows before it blank). */
  private def withHeader(text: String, start: Int, headerRow: Int, separator: Char, columns: Seq[String], lines: Lines,
      out: ListText): Either[Refused, String] =
    NameColumns.map(columns.indexOf).find(_ >= 0) match {
      // a file_id column but no file name column by its name: the file names by what the cells hold
      case None => byContent(text, start, headerRow - 1, separator).getOrElse(Left(Refused(NoNameKey)))
      // a header of one cell: its rows as a list's lines (an unquoted name with a comma stays whole)
      case Some(_) if columns.size == 1 =>
        (1 to headerRow).foreach(_ => out.add(""))
        listLines(None, lines, out)
      case Some(nameAt) =>
        val idAt = Some(columns.indexOf(IdColumn)).filter(_ >= 0)
        // an entries export (Q8): its rows' status, a row not `in` the round not taken
        val statusAt = Some(columns.indexOf(StatusColumn)).filter(_ >= 0 && columns.contains(AddedHowColumn))
        withColumns(text, start, headerRow, separator, nameAt, idAt, statusAt, out)
    }

  /** A file's rows read as columns: up to `headerRow` (blank rows and its header; 0 for none) as empty lines, then
    * each row's file name (column `nameAt`) with its file_id and, for an entries export, its status.
    */
  private def withColumns(text: String, start: Int, headerRow: Int, separator: Char, nameAt: Int, idAt: Option[Int],
      statusAt: Option[Int], out: ListText): Either[Refused, String] =
    records(text, start, separator) { (row, cells) =>
      if (row <= headerRow) out.add("")
      else {
        val name = cellText(cells.lift(nameAt).getOrElse(""))
        val id = idAt.flatMap(cells.lift).map(cellText).getOrElse("")
        val skipped = statusAt.map(at => cellText(cells.lift(at).getOrElse("")))
          .filter(status => name.nonEmpty && status != RoundImageJdbc.Status.In)
          .fold("")(status => RoundSourceSnapshot.SkippedMarker + RoundSourceSnapshot.skippedCode(status))
        out.add((if (id.isEmpty) name else name + RoundSourceSnapshot.GivenIdMarker + id) + skipped)
      }
    }.map(_ => out.result)

  /** The file's column of file names found by what its cells hold, its rows from `blank` blank ones on: the
    * column, of the first [[SampleRows]] rows after the first, whose most non-empty cells look like a file
    * ([[looksLikeFile]]), at least half of them (a tie: the leftmost); the first row a header unless its cell
    * there looks like a file, and then a file_id column named in it read too. None: no such column, or the
    * sample can't be read (the reading proper then says why).
    */
  private def byContent(text: String, start: Int, blank: Int, separator: Char): Option[Either[Refused, String]] = {
    val sample: Option[Vector[Seq[String]]] =
      try {
        val in = new StringReader(text)
        in.skip(start.toLong)
        val csv = reader(separator).maxBufferSize(MaxFieldChars).build(handler(), in)
        try Some(csv.iterator().asScala.slice(blank, blank + SampleRows).map(_.getFields.asScala.toSeq).toVector)
        finally csv.close()
      } catch { case NonFatal(_) => None }
    sample.filter(_.nonEmpty).flatMap { rows =>
      val first = rows.head
      val rest = rows.tail
      val width = rows.map(_.size).max
      val scored = (0 until width).map { at =>
        val filled = rest.flatMap(_.lift(at)).map(_.trim).filter(_.nonEmpty)
        (at, filled.count(looksLikeFile), filled.size)
      }
      // a file of one data row: its first row decides
      val best = if (rest.isEmpty) (0 until width).find(at => first.lift(at).exists(looksLikeFile)).map(at => (at, 1, 1))
      else scored.filter { case (_, files, filled) => files > 0 && files * 2 >= filled }.sortBy(c =>
        (-c._2, c._1)).headOption
      best.map { case (nameAt, _, _) =>
        val headed = !first.lift(nameAt).exists(looksLikeFile)
        val keys = first.map(key)
        val idAt = Some(keys.indexOf(IdColumn)).filter(at => headed && at >= 0 && at != nameAt)
        val statusAt = Some(keys.indexOf(StatusColumn)).filter(at => headed && at >= 0 && keys.contains(AddedHowColumn))
        withColumns(text, start, blank + (if (headed) 1 else 0), separator, nameAt, idAt, statusAt, new ListText)
      }
    }
  }

  /** A cell that names a file as a list's line would ([[services.imports.FileTitles.title]]: a name with or without
    * its namespace, a link to its page or to the file itself, full size or a thumbnail, a wiki link or gallery
    * line), the name ending in a file extension.
    */
  private def looksLikeFile(cell: String): Boolean =
    FileTitles.title(unguard(cell.trim)).exists(name => FileExtension.findFirstIn(name.trim).isDefined)

  /** The file's records from its start, each given to `take` with its row (a record's number: a quoted cell's
    * line breaks are inside one row), false to stop (over the list's limits); or the refusal: an unclosed
    * quote, naming the row where its record began, or any other parse failure (the library's text is never
    * shown).
    */
  private def records(text: String, start: Int, separator: Char)(take: (Int, Seq[String]) => Boolean)
      : Either[Refused, Unit] = {
    var row = 0
    try {
      // the text from after its BOM, read in place
      val in = new StringReader(text)
      in.skip(start.toLong)
      val csv = reader(separator).maxBufferSize(MaxFieldChars).build(handler(), in)
      try {
        val each = csv.iterator()
        var more = true
        while (more && each.hasNext) {
          val record = each.next()
          row += 1
          more = take(row, record.getFields.asScala.toSeq)
        }
        if (more) Right(()) else Left(tooLong)
      } finally csv.close()
    } catch {
      // the record after the last one read began at its quote: FastCSV's only failure at the end of the input
      case e: CsvParseException if unclosedQuote(e) => Left(Refused(UnclosedKey, Seq(row + 1)))
      case NonFatal(_)                              => Left(Refused(UnreadableKey))
    }
  }

  /** FastCSV's unclosed-quote failure (`allowUnclosedQuote(false)`), told by its message, which is never shown. */
  private def unclosedQuote(e: Throwable): Boolean =
    Iterator.iterate(e)(_.getCause).takeWhile(_ != null).take(5)
      .exists(t => Option(t.getMessage).exists(_.startsWith("Unclosed quoted field")))

  /** The lines of a file without columns (after `first`, if given, its first line with text), each numbered as
    * its row (the rows before it, a header's and blank ones, already in `out`).
    */
  private def listLines(first: Option[String], lines: Lines, out: ListText): Either[Refused, String] = {
    val all = first.iterator ++ lines
    var refused: Option[Refused] = None
    while (refused.isEmpty && all.hasNext)
      line(all.next(), out.rows + 1) match {
        // never an entries export's marker (Q8): only its status column writes one. The tab is kept (a name is read
        // up to it, `FileTitles.title`); a space after it stops the marker matching
        case Right(text) =>
          if (!out.add(text.replace(RoundSourceSnapshot.SkippedMarker, "\t round_status="))) refused = Some(tooLong)
        case Left(r) => refused = Some(r)
      }
    refused.toLeft(out.result)
  }

  private def withoutHeader(text: String, start: Int, blank: Int, firstLine: String, lines: Lines, out: ListText)
      : Either[Refused, String] = {
    // the separator giving the first line the most non-empty cells (a tab's too), if more than one
    val split = Delimiters.flatMap(s => cells(firstLine, s).map(c => s -> c.count(_.trim.nonEmpty)))
      .filter(_._2 > 1).sortBy(-_._2).headOption.map(_._1)
    if (split.isDefined && !looksLikeFileName(firstLine))
      byContent(text, start, blank, split.get).getOrElse(Left(Refused(NoColumnKey)))
    else {
      (1 to blank).foreach(_ => out.add(""))
      listLines(Some(firstLine), lines, out)
    }
  }

  private val FileExtension = """\.[A-Za-z0-9]{2,5}$""".r

  /** A line ending in a file extension: a file name or link, not a header. */
  private def looksLikeFileName(line: String): Boolean =
    FileExtension.findFirstIn(line.trim.stripPrefix("\"").stripSuffix("\"").trim).isDefined

  /** A list line of a file without columns, row `row`: one quoted CSV cell as that cell, else the line as it is
    * (a quote inside a name, or after its start, is the name's). A line that opens a quote and never closes it
    * is refused ([[UnclosedKey]], its row), as in a file with columns: never read as its raw text.
    */
  private def line(text: String, row: Int): Either[Refused, String] = {
    val trimmed = text.trim
    if (!trimmed.startsWith("\"")) Right(clean(trimmed))
    else
      try Right(clean(reader(',').ofSingleCsvRecord(handler(), trimmed).getFields.asScala.toSeq match {
          case Seq(only) => only
          case _         => trimmed
        }))
      catch {
        case NonFatal(e) if unclosedQuote(e) => Left(Refused(UnclosedKey, Seq(row)))
        case NonFatal(_)                     => Right(clean(trimmed))
      }
  }

  /** A line of a file without columns: trimmed, without a formula guard's `'` (a tab stays: a pasted
    * spreadsheet row's first cell is its name, as in a pasted list).
    */
  private def clean(text: String): String = unguard(text.trim)

  /** A header file's cell as a line's part: on one line, with no tab (the line's own separator). */
  private def cellText(cell: String): String = unguard(cell.replaceAll("[\\r\\n\\t]+", " ").trim)

  /** What `'` guards in a spreadsheet cell: this tool's `Csv.uploadText` and Montage's guard. */
  private val Guarded: Set[Char] = Set('=', '+', '-', '@', '\'', '\t', '\r')

  /** A cell without the formula guard's leading `'` ([[controllers.Csv.uploadText]]: before `= + - @`, `'`, a tab or a
    * CR, or before white space and one of `= + - @`; Montage's guard alike): exactly one removed, so a text this
    * tool wrote reads back as it was (`'@Beach.jpg` written `''@Beach.jpg`). A name typed into a spreadsheet as
    * `'=x` (no guard of ours) loses its `'`; such names are rare, and reading back a download matters more.
    */
  def unguard(cell: String): String =
    if (cell.length > 1 && cell.head == '\'' && (Guarded(cell(1)) ||
        (cell(1).isWhitespace && cell.drop(1).dropWhile(_.isWhitespace).headOption.exists("=+-@".contains(_)))))
      cell.tail
    else cell
}
