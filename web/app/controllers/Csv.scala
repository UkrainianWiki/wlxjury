package controllers

import db.scalikejdbc.{ImageJdbc, PoolTxRunner, Round, User, VoteJdbc}
import de.siegmar.fastcsv.writer.CsvWriter
import org.apache.pekko.NotUsed
import org.apache.pekko.http.scaladsl.model.ContentTypes
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import play.api.http.{HttpEntity, Status}
import play.api.i18n.Messages
import play.api.mvc.{ResponseHeader, Result}
import scalikejdbc.DBSession
import ua.org.wikimedia.wlx.jury.ImageWithRating.Ranks
import ua.org.wikimedia.wlx.jury.{BinaryOrder, CommentJdbc, CriteriaRate, CriteriaResults, ImageWithRating}
import views.CommentRound

import java.io.{StringWriter, Writer}
import scala.concurrent.{ExecutionContext, Future}

object Csv {

  /** Files per query of a streamed CSV ([[rateRows]]). */
  val Chunk = 1000

  def writeStringBuffer(data: Seq[Seq[Any]]): StringBuffer = {
    val writer = new StringWriter()
    write(data, writer)
    writer.getBuffer
  }

  /** The exports' CSV writer (FastCSV 4.4.1, #258): `,`, `"`, CRLF, quotes only where required (a comma, a
    * quote, a CR or an LF; a quote doubled), as scala-csv wrote them before (`CsvFormatSpec` pins the bytes).
    * Its comment character, whose leading occurrence in a row's first cell FastCSV quotes, is set to U+0000,
    * which no cell holds, so a first cell starting with `#` is written as it is, as before. No buffer of its
    * own (`bufferSize(0)`): it writes into the caller's writer, so a streamed export allocates none per row.
    */
  private def writer(out: Writer): CsvWriter =
    CsvWriter.builder().commentCharacter('\u0000').bufferSize(0).build(out)

  /** A row's cells as the writer takes them: through [[cell]] (`forUpload`: [[uploadCell]]), so no export can
    * write a formula; null as empty.
    */
  private def cells(data: Seq[Any], forUpload: Boolean = false): Seq[String] =
    data.map(if (forUpload) uploadCell _ else cell _).map(c => if (c == null) "" else c.toString)

  /** One CSV line; every cell through [[cell]], so no export can write a formula. */
  def writeRow(data: Seq[Any]): String = csvLine(data, forUpload = false)

  /** One CSV line of an export meant to be uploaded again as a round's file list (R6a): every cell through
    * [[uploadCell]].
    */
  def uploadRow(data: Seq[Any]): String = csvLine(data, forUpload = true)

  private def csvLine(data: Seq[Any], forUpload: Boolean): String = {
    val out = new StringWriter()
    writer(out).writeRecord(cells(data, forUpload): _*)
    out.toString
  }

  /** CSV lines; every cell through [[cell]], so no export can write a formula. The writer is closed after. */
  def write(data: Seq[Seq[Any]], out: Writer): Unit = {
    val csv = writer(out)
    try data.foreach(row => csv.writeRecord(cells(row): _*))
    finally csv.close()
  }

  /** A cell as written: a number (by type, or a string such as `-1` or `2.5`) as it is, any
    * other string through [[text]].
    */
  def cell(value: Any): Any = value match {
    case s: String if !Number.matches(s) => text(s)
    case other                           => other
  }

  /** [[cell]] of an export meant to be uploaded again (R6a): any other string through [[uploadText]]. */
  def uploadCell(value: Any): Any = value match {
    case s: String if !Number.matches(s) => uploadText(s)
    case other                           => other
  }

  private val Number = """-?\d+(\.\d+)?""".r

  /** The rows of `files`: rank, title, the overall rate, a criteria round's average of each
    * of `criteria` (id and name; their averages by page id and criterion id,
    * [[ua.org.wikimedia.wlx.jury.CriteriaRate.averages]], U8), then each juror's rate.
    */
  def exportRates(
      files: Seq[ImageWithRating],
      jurors: Seq[User],
      round: Round,
      order: BinaryOrder = BinaryOrder.Default,
      criteria: Seq[(Long, String)] = Nil,
      averages: Map[Long, Map[Long, BigDecimal]] = Map.empty
  ): Seq[Seq[String]] = {
    val ranks = ImageWithRating.rankImages(files, round, order)
    header(jurors, criteria) +: files.zip(ranks).map { case (file, rank) =>
      row(file, rank, jurors, round, criteria, averages)
    } ++: legend(round, files.exists(_.worstMarks > 0)).toSeq
  }

  /** The list's page ids and rank keys in its order, read at once in the action's read: [[rateRows]]'s. */
  def rateKeys(list: RoundList)(implicit session: DBSession): Seq[(Long, Seq[Long])] =
    list.query.pageKeys(list.rankKey.columns.map(_._1))

  /** Whether the legend notes worst marks: a rated round's, given while its option was on (its option off now, and
    * a vote below 0 in it), read in the action's read: [[rateRows]]'s `anyWorst`.
    */
  def worstGiven(round: Round)(implicit session: DBSession): Boolean =
    round.isRated && !round.worstMark && VoteJdbc.hasRejected(round.getId)

  /** A list's files as [[exportRates]] has them, the header first with a BOM, streamed: the
    * list's page ids and rank keys read at once ([[rateKeys]], in the action's read), then their votes (and in a criteria round
    * their averages of `criteria`, the list juror's or all the jurors') a [[Chunk]] of files
    * at a time, on `ec`, as the rows are sent, never holding the round's votes. The ranks
    * come from that first read, so they follow the rows' order even if votes change
    * mid-export (a row's votes are those when its chunk is read).
    */
  def rateRows(list: RoundList, pageKeys: Seq[(Long, Seq[Long])], anyWorst: Boolean, jurors: Seq[User],
      criteria: Seq[(Long, String)] = Nil, chunk: Int = Chunk)(implicit
      ec: ExecutionContext
  ): Source[Seq[String], NotUsed] = {
    val query = list.query
    val ranks = Ranks.of(pageKeys.map(_._2))
    val rankOf = pageKeys.map { case (pageId, values) => pageId -> ranks(values) }.toMap
    val juror = Option.when(list.asUserId != 0)(list.asUserId)
    Source.single(addBom(Seq(header(jurors, criteria))).head) ++
      Source.fromIterator(() => pageKeys.map(_._1).grouped(chunk))
        .mapAsync(1)(ids =>
          Future {
            // a read per chunk: no connection held while the rows stream
            PoolTxRunner.read { implicit s =>
              val averages = if (criteria.isEmpty) Map.empty[Long, Map[Long, BigDecimal]]
              else CriteriaRate.averages(list.round.getId, ids, juror)
              query.withVotes(ids) -> averages
            }
          })
        .mapConcat { case (files, averages) =>
          files.map(file => row(file, rankOf.getOrElse(file.pageId, ""), jurors, list.round, criteria, averages))
        } ++
      Source(legend(list.round, anyWorst).toList)
  }

  /** The list's page ids in its order, read at once in the action's read: [[commentRows]]'s. */
  def commentPageIds(list: RoundList)(implicit session: DBSession): Seq[Long] = list.query.pageKeys(Nil).map(_._1)

  /** The comments report's header ([[commentRows]]), in English as the rates' is. */
  val CommentHeader: Seq[String] = Seq("File", "Page id", "Commons URL", "Author", "Time (UTC)", "Round", "Comment")

  /** The comments report's comments ([[GalleryView.CommentsCsv]]), one row each, the header
    * first with a BOM: the file's title, page id and page on Commons, the comment's author,
    * time (UTC, ISO 8601; its stored text if that can't be read, [[ua.org.wikimedia.wlx.jury.Comment.parseTime]]),
    * round (as its badge names it, views.CommentRound: "Round 3", "Round “Final”", or "a deleted round", never its
    * id) and text. Its files as the report lists them: the
    * list's (juror, filter, region, order) with comments in its scope ([[CommentScope]]; with the
    * filter by author, [[RoundList.commentsBy]], only that account's comments, files and rows), their
    * page ids read at once ([[commentPageIds]], in the action's read), then their files and comments a [[Chunk]] of files at a time on
    * `ec` as the rows are sent; each file's comments in the order written. Every cell through
    * [[cell]] ([[writeRow]]): an author's name or a text can't be a formula; a text's line
    * breaks and quotes are kept, quoted.
    */
  def commentRows(list: RoundList, pageIds: Seq[Long], contestRounds: Seq[Round], chunk: Int = Chunk)(
      implicit
      ec: ExecutionContext,
      messages: Messages): Source[Seq[String], NotUsed] = {
    // a comment's round by its label, "a deleted round" if it no longer exists (views.CommentRound), never its id: of
    // the contest's rounds (`contestRounds`, read in the action's read)
    val rounds = contestRounds.map(r => r.getId -> r).toMap
    Source.single(addBom(Seq(CommentHeader)).head) ++
      Source.fromIterator(() => pageIds.grouped(chunk))
        .mapAsync(1)(ids =>
          Future {
            // a read per chunk: no connection held while the rows stream
            PoolTxRunner.read { implicit s =>
              (ids, ImageJdbc.findByPageIds(ids),
                CommentJdbc.findByRooms(list.round.contestId, ids, list.commentsRound, list.commentsBy,
                  list.hiddenCommentRounds).groupBy(_.room))
            }
          })
        .mapConcat { case (ids, images, comments) =>
          for {
            pageId <- ids
            image <- images.get(pageId).toSeq
            comment <- comments.getOrElse(pageId, Nil)
          } yield Seq(image.title, pageId.toString, Global.commonsPageUrl(image), comment.username,
            comment.createdInstant.fold(comment.createdAt)(_.toString),
            CommentRound.of(rounds, comment.roundId).badge, comment.body)
        }
  }

  /** A binary round's last row, after the files: what its "Overall" and juror columns hold,
    * the votes as they are stored (1, -1, 0), the column of a juror the file isn't assigned
    * to empty; a rated round's where it has the worst mark, or any worst mark (`anyWorst`: given while
    * the option was on, kept when it was turned off). In English, as the header is.
    */
  private def legend(round: Round, anyWorst: Boolean): Option[Seq[String]] =
    if (round.isBinary) Some(BinaryLegend)
    else Option.when(round.isRated && (round.worstMark || anyWorst))(WorstMarkLegend)

  val BinaryLegend: Seq[String] =
    Seq("", "Overall: approvals. Jurors: 1 selected, -1 rejected, 0 not voted yet, empty not assigned")

  /** A rated round with the worst mark's last row: a worst mark (rate -1) counted as 0, the
    * file's count of them in words after its score ([[worstMarksText]]), as the pages' plain texts
    * have it (no icon, and no glyph that a spreadsheet's font may lack).
    */
  val WorstMarkLegend: Seq[String] =
    Seq("",
      "Overall: the score, a worst mark counted as 0, then \"— worst marks: n\", the file's worst marks. " +
        "Jurors: the rate, -1 a worst mark, 0 not rated yet, empty not assigned")

  /** What follows a rated round's file's score where it has worst marks: " — worst marks: 2".
    * No ";" or ",": a spreadsheet in a locale whose list separator is ";" (uk, ru, fr) would
    * split an unquoted cell there.
    */
  def worstMarksText(count: Int): String = s" — worst marks: $count"

  /** A criteria round's "Overall": the jurors' sums of the criteria, averaged, beside each
    * criterion's own average, so the header says so (criteria rounds, Q1). In English, as the
    * rest of the header is.
    */
  val CriteriaOverall = "Overall (sum of the criteria)"

  /** The juror names, criteria names (an admin's fallback text, [[ua.org.wikimedia.wlx.jury.Criterion]])
    * and file titles here are user text: [[writeRow]] neutralises them.
    */
  private def header(jurors: Seq[User], criteria: Seq[(Long, String)]): Seq[String] =
    Seq("Rank", "File", if (criteria.isEmpty) "Overall" else CriteriaOverall) ++ criteria.map(_._2) ++
      jurors.map(_.fullname)

  /** A file's row; a criterion's average empty where no juror rated the file in all the
    * criteria (U5).
    */
  private def row(file: ImageWithRating, rank: String, jurors: Seq[User], round: Round,
      criteria: Seq[(Long, String)], averages: Map[Long, Map[Long, BigDecimal]]): Seq[String] = {
    val ofFile = averages.getOrElse(file.pageId, Map.empty)
    // a rated round's file's worst marks after its score: "14.50 (29 / 2) — worst marks: 1"
    val worst = if (round.isBinary || file.worstMarks == 0) "" else worstMarksText(file.worstMarks)
    Seq(rank, file.image.title, file.rateString(round) + worst) ++
      criteria.map { case (id, _) => ofFile.get(id).fold("")(CriteriaResults.format) } ++
      jurors.map(file.jurorRateStr)
  }

  /** Characters that make a spreadsheet read a cell as a formula (OWASP "CSV injection"). */
  val FormulaStarts: Set[Char] = Set('=', '+', '-', '@', '\t', '\r')

  /** Text as text to a spreadsheet: one that starts with a formula character, or with
    * whitespace and then `= + - @`, gets a leading `'`. [[writeRow]] and [[write]] pass every
    * non-numeric cell through it. A text that starts with `'` is written as it is (see [[uploadText]]).
    */
  def text(cell: String): String = {
    val formula = cell.headOption.exists(FormulaStarts.contains) ||
      cell.headOption.exists(_.isWhitespace) && cell.dropWhile(_.isWhitespace).headOption.exists("=+-@".contains(_))
    if (formula) "'" + cell else cell
  }

  /** [[text]] for the exports meant to be uploaded again as a round's file list (R6a: a round's entries, a
    * list's line report): a text that starts with `'` gets a leading `'` too (as Montage's guard does), so that
    * removing one guard `'` reads every text back exactly (`services.distribution.RoundListCsv.unguard`:
    * `'@Beach.jpg` is written `''@Beach.jpg`, not taken for a guarded `@Beach.jpg`). The other exports keep
    * their bytes ([[text]], `CsvFormatSpec`).
    */
  def uploadText(cell: String): String = if (cell.startsWith("'")) "'" + cell else text(cell)

  /** CSV rows as a download named `filename` (`.csv` added; ASCII without quotes, built by the caller),
    * sent as they are read, each row through [[writeRow]] (so every cell through [[cell]]).
    */
  def download(lines: Source[Seq[Any], _], filename: String): Result = served(lines, filename, writeRow)

  /** [[download]] of an export meant to be uploaded again as a round's file list (R6a): each row through
    * [[uploadRow]].
    */
  def uploadDownload(lines: Source[Seq[Any], _], filename: String): Result = served(lines, filename, uploadRow)

  private def served(lines: Source[Seq[Any], _], filename: String, rowOf: Seq[Any] => String): Result =
    Result(
      ResponseHeader(Status.OK, Map("Content-Disposition" -> ("attachment; filename=\"" + filename + ".csv\""))),
      HttpEntity.Streamed(lines.map(line => ByteString(rowOf(line))), None,
        Some(ContentTypes.`text/csv(UTF-8)`.value))
    )

  def addBom(data: Seq[Seq[String]]): Seq[Seq[String]] = {
    val BOM = "\ufeff"
    val header = data.head
    val headerWithBom = (BOM + header.head) +: header.tail
    headerWithBom +: data.tail
  }
}
