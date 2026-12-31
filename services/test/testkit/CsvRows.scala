package testkit

import de.siegmar.fastcsv.reader.{CsvReader, FieldMismatchStrategy}

import java.io.File
import scala.jdk.CollectionConverters._
import scala.util.Using

/** The specs' CSV reading (FastCSV, as the app's since #258): an export's rows, or a data file's records by
  * its header. RFC 4180 with FastCSV's defaults, but an unclosed quote is an error (never read to the end) and
  * rows may differ in length (an export's last legend row has two cells), as scala-csv read them.
  */
object CsvRows {

  private val Bom = new String(Character.toChars(0xfeff))

  private def reader = CsvReader.builder().allowUnclosedQuote(false)
    .extraFieldStrategy(FieldMismatchStrategy.IGNORE).missingFieldStrategy(FieldMismatchStrategy.IGNORE)

  /** The rows of `text` (an export, its BOM dropped), each its cells. */
  def apply(text: String): List[List[String]] =
    Using.resource(reader.ofCsvRecord(text.stripPrefix(Bom)))(
      _.stream().toList.asScala.toList.map(_.getFields.asScala.toList))

  /** The records of the file, each by its header's names. */
  def withHeaders(file: File): List[Map[String, String]] = eachWithHeaders(file)(_.toList)

  /** The records of the file as [[withHeaders]] reads them, one at a time as `f` takes them, so a large file
    * (the Gatling fixture's monuments) is never all in memory. The file is open only while `f` runs: `f`
    * doesn't keep the iterator.
    */
  def eachWithHeaders[A](file: File)(f: Iterator[Map[String, String]] => A): A =
    Using.resource(reader.detectBomHeader(true).ofNamedCsvRecord(file.toPath)) { records =>
      f(records.iterator().asScala.map(_.getFieldsAsMap.asScala.toMap))
    }
}
