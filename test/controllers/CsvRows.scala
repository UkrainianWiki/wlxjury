package controllers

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
    Using.resource(reader.ofCsvRecord(text.stripPrefix(Bom)))(_.stream().toList.asScala.toList.map(_.getFields.asScala.toList))

  /** The records of the file, each by its header's names. */
  def withHeaders(file: File): List[Map[String, String]] =
    Using.resource(reader.detectBomHeader(true).ofNamedCsvRecord(file.toPath))(_.stream().toList.asScala.toList.map(_.getFieldsAsMap.asScala.toMap))
}
