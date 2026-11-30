package security

import org.specs2.mutable.Specification

/** G8 (N3): every CSV export goes through `controllers.Csv` (whose `text` neutralises a cell
  * that a spreadsheet would read as a formula) and is served by `Csv.download` (`GalleryController.csvStream`
  * and the round source exports, R6a, call it):
  * no `CSVWriter` or `text/csv` anywhere else in `app/`. A new export adds its file here only
  * after it writes its rows through `Csv.writeRow`/`Csv.write` (each cell through `Csv.cell`).
  */
class ExportsSpec extends Specification {

  private val Allowed: Map[String, String] = Map(
    "app/controllers/Csv.scala" ->
      "the CSV writer; every non-numeric cell through Csv.text (Csv.cell); Csv.download serves the rows as text/csv"
  )

  "CSV writing" should {
    "happen only in Csv" in {
      val hits = SourceScan.hits(SourceScan.files("app", ".scala", ".html"), """CSVWriter|text/csv""".r)
      (hits.keySet -- Allowed.keySet) must beEmpty
    }
  }
}
