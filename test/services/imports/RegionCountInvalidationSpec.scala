package services.imports

import db.scalikejdbc.RegionCountCache.Counts
import db.scalikejdbc.{ImageJdbc, RegionCountCache}
import scalikejdbc.DB
import services.TestImportServices
import testkit.DbSpec
import testkit.SerialGroup
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

/** The writes that change a category's region counts invalidate their cache
  * ([[RegionCountCache]]): an import adding files, "Update monuments" changing ids; and those
  * that don't, leave it.
  *
  * In the serial group: it counts the cache's loads, a counter of the JVM's ([[RegionCountCache.loads]]), and a hit
  * is no load at all; another spec's example beside it adds loads of its own and empties the cache (every example's
  * start resets the id-keyed caches, `SharedTestDb.beforeExample`; a monument id change anywhere drops every
  * category's counts), so the counter can't be scoped to the example's category. Its own restart example empties the
  * cache for the JVM too.
  */
class RegionCountInvalidationSpec extends DbSpec with SerialGroup {

  override protected def serialReason: String =
    "counts the region cache's JVM-wide loads, which other specs' examples add to and reset"

  private val template = "MonumentId"

  /** A contest of its own, its source a category of its own. */
  private def contest(): ContestJury =
    TestData.insertContest("WLE", 2015, "Ukraine", images = Some(s"Category:Files${Unique.tag()}"),
      monumentIdTemplate = Some(template))

  /** A file whose text has its monument id. */
  private def file(id: Long, monumentId: String) =
    FakeFile(Image(id, s"File:Image$id.jpg", Some(s"url$id"), Some(s"pageUrl$id"), 640, 480, None, size = Some(1234)),
      Some(s"{{Information|description={{$template|$monumentId}}}}"))

  private def importFiles(c: ContestJury, files: FakeFile*): Unit =
    new TestImportServices(new FakeCommonsSource(files)).imageService.importFiles(c, c.images.get, "")

  /** The contest's counts as the files page reads them: from the cache. */
  private def counts(c: ContestJury): Counts = {
    val categoryId = contestDao.findById(c.getId).get.categoryId.get
    RegionCountCache.category(categoryId)(ImageJdbc.categoryRegionCounts(categoryId))
  }

  private def loads = RegionCountCache.loads.get

  "the region count cache" should {

    "count an import's new files, reloading once" in {
      val c = contest()
      val Seq(p11, p12, p13) = Unique.pageIds(3)
      importFiles(c, file(p11, "07-101-0011"), file(p12, "07-101-0012"))
      counts(c) === Counts(Map("07" -> 2), 0)
      val before = loads
      counts(c)
      loads === before // a hit

      importFiles(c, file(p13, "14-101-0013"))
      counts(c) === Counts(Map("07" -> 2, "14" -> 1), 0)
      counts(c)
      loads === before + 1
    }

    "reflect Update monuments moving a file to another region" in {
      val c = contest()
      val Seq(p11, p12) = Unique.pageIds(2)
      val files = Seq(file(p11, "07-101-0011"), file(p12, "07-101-0012"))
      importFiles(c, files: _*)
      counts(c) === Counts(Map("07" -> 2), 0)

      val moved = new FakeCommonsSource(Seq(file(p11, "14-101-0011"), files(1)))
      new TestImportServices(moved).imageService.updateMonuments(c, c.images.get)
      counts(c) === Counts(Map("07" -> 1, "14" -> 1), 0)
    }

    "keep the counts of a file deleted on Commons, and their cache" in {
      val c = contest()
      val Seq(p11, p12) = Unique.pageIds(2)
      importFiles(c, file(p11, "07-101-0011"), file(p12, "07-101-0012"))
      val before = counts(c)
      val loaded = loads
      DB.localTx { implicit s => DeletedFiles.markDeleted(Seq(p11)) }
      counts(c) === before
      loads === loaded
    }

    "keep another contest's counts when files are imported into one" in {
      val (a, b) = (contest(), contest())
      val Seq(p11, p12, p21) = Unique.pageIds(3)
      importFiles(a, file(p11, "07-101-0011"))
      importFiles(b, file(p21, "14-101-0021"))
      counts(a)
      counts(b)
      val loaded = loads
      importFiles(a, file(p12, "07-101-0012"))
      counts(b) === Counts(Map("14" -> 1), 0)
      loads === loaded // b's from the cache
      counts(a) === Counts(Map("07" -> 2), 0)
      loads === loaded + 1
    }

    "count from the database again after a restart" in {
      val c = contest()
      val Seq(p11, p12) = Unique.pageIds(2)
      importFiles(c, file(p11, "07-101-0011"), file(p12, "14-101-0012"))
      val before = counts(c)
      RegionCountCache.clear()
      val loaded = loads
      counts(c) === before
      loads === loaded + 1
    }
  }
}
