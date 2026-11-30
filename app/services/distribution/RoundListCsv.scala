package services.distribution

import com.github.tototoshi.csv.{CSVFormat, CSVParser, CSVReader, QUOTE_MINIMAL, Quoting}

import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, CodingErrorAction, StandardCharsets}
import scala.util.control.NonFatal

/** An uploaded CSV file as a round's file list (R6a, docs/plans/2026-11-28-round-editing-parity.md R6): the
  * file becomes the list's text, one line per row, so that it goes through the pasted list's pipeline
  * ([[RoundSourceSnapshot.parse]], the version's lines, the fill's lookup) with each line numbered as the
  * file's row (a spreadsheet's row: the header is row 1).
  *
  *  - **With a header row** (its first non-empty row names a `filename` column, else `img_name`, and
  *    optionally `file_id`, in any case, a BOM ignored; comma, semicolon or tab separated): each later row's
  *    file name, with its `file_id` after [[RoundSourceSnapshot.GivenIdMarker]]; other columns are ignored.
  *    A header with only `file_id` is refused (page ids alone aren't looked up). A file with one column,
  *    `filename`, is read as a list after its header (a name may hold a comma).
  *  - **Without one:** one file name or Commons link per line, as pasted; a line that is one quoted CSV
  *    cell is that cell. A first line with several cells that is no file name (no extension at its end) is
  *    refused: it looks like a header without a `filename` column.
  *
  * A cell that starts with `'` before a character a spreadsheet reads as a formula has that `'` removed,
  * so that a CSV this tool wrote (`controllers.Csv.text`, Montage's downloads alike) reads back unchanged.
  * The bytes are UTF-8 (a BOM ignored), or UTF-16 with its BOM; anything else is refused, never guessed.
  * A refusal is a message key ([[Refused]]), never the parser's text. The list's limits
  * ([[RoundSourceSnapshot.tooLong]]) are the form's, checked on the text.
  */
object RoundListCsv {

  /** A file the tool can't take, by its message key and arguments. */
  final case class Refused(key: String, args: Seq[Any] = Nil)

  val EmptyKey = "round.source.csv.empty"
  val EncodingKey = "round.source.csv.encoding"
  val UnreadableKey = "round.source.csv.unreadable"
  val NoColumnKey = "round.source.csv.no.column"
  val NoNameKey = "round.source.csv.no.name"

  /** The file name's columns, by preference (Montage's too). */
  val NameColumns: Seq[String] = Seq("filename", "img_name")
  val IdColumn = "file_id"

  /** The separators a header row is read with, in this order. */
  val Delimiters: Seq[Char] = Seq(',', ';', '\t')

  private def format(separator: Char): CSVFormat = new CSVFormat {
    val delimiter: Char = separator
    val quoteChar: Char = '"'
    val escapeChar: Char = '"'
    val lineTerminator: String = "\r\n"
    val quoting: Quoting = QUOTE_MINIMAL
    val treatEmptyLineAsNil: Boolean = false
  }

  /** The list's text of an uploaded file, or why it can't be taken. */
  def toList(bytes: Array[Byte]): Either[Refused, String] =
    decode(bytes).flatMap { decoded =>
      val text = RoundSourceSnapshot.lines(decoded.stripPrefix(Bom))
      val physical = text.split("\n", -1).toSeq
      physical.indexWhere(_.trim.nonEmpty) match {
        case -1 => Left(Refused(EmptyKey))
        case first =>
          header(physical(first)) match {
            case Some((separator, columns)) => withHeader(text, physical, first, separator, columns)
            case None                       => withoutHeader(physical, first)
          }
      }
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

  private def key(cell: String): String = cell.replace(Bom, "").trim.toLowerCase(java.util.Locale.ROOT)

  /** The first non-empty line's separator and column keys, if it is a header (it names a file name or a
    * file_id column, read with one of [[Delimiters]]).
    */
  private def header(line: String): Option[(Char, Seq[String])] =
    Delimiters.iterator.flatMap { separator =>
      cells(line, separator).map(_.map(key)).filter(keys => keys.exists((NameColumns :+ IdColumn).contains))
        .map(separator -> _)
    }.nextOption()

  /** A line's cells, if it parses as one CSV record with `separator`. */
  private def cells(line: String, separator: Char): Option[Seq[String]] =
    try CSVParser.parse(line, '"', separator, '"') catch { case NonFatal(_) => None }

  private def withHeader(text: String, physical: Seq[String], first: Int, separator: Char,
      columns: Seq[String]): Either[Refused, String] =
    NameColumns.map(columns.indexOf).find(_ >= 0) match {
      case None => Left(Refused(NoNameKey))
      // one column: its rows as a list's lines (an unquoted name with a comma stays whole)
      case Some(_) if columns.count(_.nonEmpty) == 1 =>
        Right((physical.take(first + 1).map(_ => "") ++ physical.drop(first + 1).map(line)).mkString("\n"))
      case Some(nameAt) =>
        val idAt = Some(columns.indexOf(IdColumn)).filter(_ >= 0)
        records(text, separator).map { rows =>
          // a row is a record: a quoted cell may hold a line break, and the header is the first non-empty one
          val headerAt = rows.indexWhere(_.exists(_.trim.nonEmpty))
          rows.zipWithIndex.map {
            case (_, i) if i <= headerAt => ""
            case (row, _) =>
              val name = cellText(row.lift(nameAt).getOrElse(""))
              val id = idAt.flatMap(row.lift).map(cellText).getOrElse("")
              if (id.isEmpty) name else name + RoundSourceSnapshot.GivenIdMarker + id
          }.mkString("\n")
        }
    }

  /** The file's records, or its refusal: quotes that don't close, or any other parse failure. */
  private def records(text: String, separator: Char): Either[Refused, Seq[Seq[String]]] =
    try {
      val reader = CSVReader.open(new StringReader(text))(format(separator))
      try Right(reader.all()) finally reader.close()
    } catch { case NonFatal(_) => Left(Refused(UnreadableKey)) }

  private def withoutHeader(physical: Seq[String], first: Int): Either[Refused, String] = {
    val firstLine = physical(first)
    val severalCells = Seq(',', ';').exists(s => cells(firstLine, s).exists(_.count(_.trim.nonEmpty) > 1))
    if (severalCells && !looksLikeFileName(firstLine)) Left(Refused(NoColumnKey))
    else Right(physical.map(line).mkString("\n"))
  }

  private val FileExtension = """\.[A-Za-z0-9]{2,5}$""".r

  /** A line ending in a file extension: a file name or link, not a header. */
  private def looksLikeFileName(line: String): Boolean =
    FileExtension.findFirstIn(line.trim.stripPrefix("\"").stripSuffix("\"").trim).isDefined

  /** A list line of a file without columns: one quoted CSV cell as that cell, else the line as it is. */
  private def line(text: String): String = {
    val trimmed = text.trim
    val cell = if (trimmed.startsWith("\"")) cells(trimmed, ',').collect { case Seq(only) => only } else None
    clean(cell.getOrElse(trimmed))
  }

  /** A line of a file without columns: trimmed, without a formula guard's `'` (a tab stays: a pasted
    * spreadsheet row's first cell is its name, as in a pasted list).
    */
  private def clean(text: String): String = unguard(text.trim)

  /** A header file's cell as a line's part: on one line, with no tab (the line's own separator). */
  private def cellText(cell: String): String = unguard(cell.replaceAll("[\\r\\n\\t]+", " ").trim)

  /** What `'` guards in a spreadsheet cell: this tool's `Csv.text` and Montage's guard. */
  private val Guarded: Set[Char] = Set('=', '+', '-', '@', '\'', '\t', '\r')

  /** A cell without the formula guard's leading `'` ([[controllers.Csv.text]]: before `= + - @`, a tab or a
    * CR, or before white space and one of `= + - @`; Montage also guards a `'`). A real name starting so
    * loses its `'`; such names are rare, and reading back a download matters more.
    */
  def unguard(cell: String): String =
    if (cell.length > 1 && cell.head == '\'' && (Guarded(cell(1)) ||
        (cell(1).isWhitespace && cell.drop(1).dropWhile(_.isWhitespace).headOption.exists("=+-@".contains(_)))))
      cell.tail
    else cell
}
