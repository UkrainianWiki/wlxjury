package services.imports

import db.scalikejdbc.ImageJdbc
import db.scalikejdbc.PoolTxRunner
import gatling.setup.HeapWatcher
import play.api.Configuration
import play.api.libs.json.JsObject
import services.ImageService
import services.jobs.{JobScheduler, JobStatus}
import testkit.DbSpec
import testkit.TestData
import testkit.{CsvRows, SerialGroup}
import ua.org.wikimedia.wlx.jury.Image

import java.io.File
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

/** Imports the WLM UA 2025 fixture (data/wlm-UA-images-2025.csv, ~38k files) into a new
  * contest through a background scheduler, over a fake Commons with
  * `-Dimport.latencyMs` per API call, and reports the time and the heap after GC
  * (target/gatling/import-memory.txt). Off by default: `-Dimport.scale=true`.
  */
class ImportScaleSpec extends DbSpec with SerialGroup {
  override protected def serialReason: String =
    "starts or polls a job scheduler, which reads every job"

  skipAllUnless(sys.props.get("import.scale").contains("true"))

  private val latencyMs = sys.props.get("import.latencyMs").map(_.toLong).getOrElse(0L)
  private val pageSize = sys.props.get("import.pageSize").map(_.toInt).getOrElse(50)

  private def fixture(): Seq[Image] = {
    val rows = CsvRows.withHeaders(new File("data/wlm-UA-images-2025.csv"))
    rows.flatMap { row =>
      row.get("page_id").flatMap(_.toLongOption).map { pageId =>
        Image(
          pageId = pageId,
          title = row.getOrElse("title", ""),
          url = row.get("url").filter(_.nonEmpty),
          pageUrl = row.get("page_url").filter(_.nonEmpty),
          width = row.get("width").flatMap(_.toIntOption).getOrElse(0),
          height = row.get("height").flatMap(_.toIntOption).getOrElse(0),
          monumentId = row.get("monument_id").filter(_.nonEmpty),
          author = row.get("author").filter(_.nonEmpty),
          size = row.get("size_bytes").flatMap(_.toIntOption),
          mime = row.get("mime").filter(_.nonEmpty)
        )
      }
    }.distinctBy(_.pageId)
  }

  /** A file page's text as on Commons: {{Information}} and the monument template. */
  private def text(i: Image) =
    s"""== {{int:filedesc}} ==
       |{{Information
       ||description={{uk|1=${i.title.stripPrefix("File:")}}}{{Monument Ukraine|${i.monumentId.getOrElse("")}}}
       ||date=2025-09-15
       ||source={{own}}
       ||author=[[User:${i.author.getOrElse("")}|${i.author.getOrElse("")}]]
       |}}
       |
       |== {{int:license-header}} ==
       |{{self|cc-by-sa-4.0}}
       |{{Wiki Loves Monuments 2025|ua}}
       |[[Category:Images from Wiki Loves Monuments 2025 in Ukraine]]""".stripMargin

  private def heapUsedAfterGcMb(): Long = {
    System.gc()
    ManagementFactory.getMemoryPoolMXBeans.asScala
      .filter(_.getType == MemoryType.HEAP)
      .map(p => Option(p.getCollectionUsage).map(_.getUsed).getOrElse(0L))
      .sum / 1024 / 1024
  }

  "importing the WLM UA 2025 fixture" should {
    "hold about one page of files" in {
      val images = fixture()
      // as an account with apihighlimits for a page size over 50: one details request per step,
      // up to the API's 500
      val maxIds = math.min(math.max(pageSize, CommonsLogin.Limit), CommonsLogin.HighLimit)
      val commons = new FakeCommonsSource(images.map(i => FakeFile(i, Some(text(i)))), maxIds) {
        override def listFiles(source: ImportSource, cursor: JsObject, limit: Int): FilePage = {
          Thread.sleep(latencyMs)
          super.listFiles(source, cursor, limit)
        }
        override def files(pageIds: Seq[Long], info: Boolean, text: Boolean) = {
          Thread.sleep(latencyMs)
          super.files(pageIds, info, text)
        }
      }
      val contest = TestData.insertContest("Wiki Loves Monuments", 2025, "Ukraine",
        monumentIdTemplate = Some("Monument Ukraine"))
      val handler = new ImageImportHandler(commons, Configuration("jobs.commonsImport.pageSize" -> pageSize))
      val scheduler = new JobScheduler(Seq(handler),
        JobScheduler.Settings(
          workers = 2, fetchWorkers = 2, kindLimits = Map(ImageImportHandler.Kind -> 1), pollInterval = 200.millis))
      scheduler.start()
      try {
        val service = new ImageService(scheduler, handler,
          new MonumentListImportHandler(new FakeMonumentListSource(), Configuration.empty), tx = PoolTxRunner)
        val baseline = heapUsedAfterGcMb() // the fake Commons holds the whole fixture
        HeapWatcher.start("import")
        val started = System.nanoTime()
        val job = service.importFiles(contest, "Category:Images from Wiki Loves Monuments 2025 in Ukraine", "")
          .toOption.get
        val done = scheduler.await(job.id, 60.minutes)
        val seconds = (System.nanoTime() - started) / 1e9
        val memory = HeapWatcher.end()
        val line = f"import of ${images.size} files, page size $pageSize, latency $latencyMs ms: " +
          f"$seconds%.1f s, ${ImageImportHandler.stateOf(done).inserted} inserted; heap after GC: " +
          s"baseline (with the fake Commons) $baseline MB, max during the import " +
          s"${memory.flatMap(_.maxAfterGcMb).getOrElse(-1L)} MB, ${memory.map(_.gcs).getOrElse(0)} GCs " +
          s"(${memory.map(_.fullGcs).getOrElse(0)} full), max heap ${HeapWatcher.maxHeapMb} MB"
        println(line)
        HeapWatcher.report(line, "import-memory.txt")
        done.status === JobStatus.Done
        ImageJdbc.countByContest(contestDao.findById(contest.getId).get) === images.size.toLong
      } finally scheduler.stop()
    }
  }
}
