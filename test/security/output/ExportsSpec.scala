package security
package output

import org.specs2.mutable.Specification

/** G8 (N3): every CSV export goes through `controllers.Csv` (whose `text` neutralises a cell
  * that a spreadsheet would read as a formula) and is served by `Csv.download` (`GalleryController.csvStream`
  * calls it) or, for the round source exports meant for upload again (R6a), `Csv.uploadDownload`:
  * no CSV writer (FastCSV's `CsvWriter`, scala-csv's `CSVWriter`) or `text/csv` anywhere else in `app/`. A new export adds its file here only
  * after it writes its rows through `Csv.writeRow`/`Csv.write` (each cell through `Csv.cell`).
  */
class ExportsSpec extends Specification {
  sequential

  private val Allowed: Map[String, String] = Map(
    "app/controllers/Csv.scala" ->
      "the CSV writer; every non-numeric cell through Csv.text (Csv.cell); Csv.download serves the rows as text/csv"
  )

  "CSV writing" should {
    "happen only in Csv" in {
      // FastCSV's writer (#258), and scala-csv's (no longer used by app/, still on the classpath through scalawiki-wlx)
      val hits = SourceScan.hits(SourceScan.files("app", ".scala", ".html"), """CsvWriter|CSVWriter|text/csv""".r)
      (hits.keySet -- Allowed.keySet) must beEmpty
    }
  }
}
