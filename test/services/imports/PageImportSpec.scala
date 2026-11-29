package services.imports

import db.scalikejdbc.ImageJdbc.FileList
import db.scalikejdbc.{ImageJdbc, SharedTestDb, TestDb}
import org.intracer.wmua.{ContestJury, Image}
import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAll, BeforeEach}
import scalikejdbc._
import services.TestImportServices
import services.jobs.{JobJdbc, JobStatus}

/** Importing the files of a WLx contest's winners page ([[ImportSource.PageFiles]]) or a
  * list: each with its country, of the contest's country category it is in
  * ([[ContestCountries]]); of a page, only those in one, not the icons and logo it shows.
  */
class PageImportSpec extends Specification with TestDb with BeforeAll with BeforeEach {

  sequential

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()

  private val winners = "Commons:Wiki Loves Earth 2026/Winners"
  private val root = "Category:Images from Wiki Loves Earth 2026"

  private def file(id: Long, title: String, countries: String*) =
    withCategories(id, title, (if (countries.isEmpty) Seq("Category:Green icons") else Seq(root)) ++
      countries.map(c => s"$root in $c"))

  private def withCategories(id: Long, title: String, categories: Seq[String]) =
    FakeFile(Image(id, s"File:$title", Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$id"), None, 640, 480),
      categories = categories)

  /** The page's files, in page id order: the icons and the logo are the oldest. */
  private val files = Seq(
    file(1, "1 green.svg"), file(2, "2 green.svg"), file(3, "Logo.svg"),
    file(11, "Lake.jpg", "Armenia"), file(12, "Eagle flight.webm", "Armenia"),
    file(13, "Egret.jpg", "Bangladesh", "Bangladesh under assessment"), file(14, "Savè.jpg", "Benin")
  )

  /** The contest's files' countries, as its files page has them. */
  private def countries(c: ContestJury): Map[Long, String] = {
    val stored = contestDao.findById(c.getId).get
    ContestCountries.fileCountries(stored,
      ImageJdbc.categoryCountryLinks(stored.categoryId.get, ContestCountries.prefixes(stored)))
  }

  private def contest(): ContestJury =
    contestDao.create(Some(1), "Wiki Loves Earth", 2026, "International", images = Some(winners))

  /** The contest's files: page id -> its country category's country. */
  private def members(c: ContestJury): Map[Long, Option[String]] = {
    val categoryId = contestDao.findById(c.getId).get.categoryId.get
    DB.readOnly { implicit s =>
      sql"""SELECT m.page_id, c.title FROM category_members m
              LEFT JOIN (category_members cc JOIN category c ON c.id = cc.category_id AND c.title LIKE ${s"$root in %"})
                ON cc.page_id = m.page_id
            WHERE m.category_id = $categoryId"""
        .map(rs => rs.long(1) -> rs.stringOpt(2).map(_.stripPrefix(s"$root in "))).list().toMap
    }
  }

  "a winners page" should {

    "import files when the first-upload lookup fails, leaving them unchecked and counted" in {
      val c = contest()
      val at = java.time.Instant.parse("2020-05-01T12:00:00Z")
      val commons = new FakeCommonsSource(files.take(1).map(_.copy(firstUpload = Some(CommonsSource.FirstUpload(Some(at), None)))))
      commons.failFirstUploadBatches = Set(1)
      val job = new TestImportServices(commons).imageService.importFiles(c, winners, "").toOption.flatMap(j => JobJdbc.findById(j.id))
      (job.map(_.status) must beSome(JobStatus.Done)) and
        (members(c).keySet === Set(1L)) and (db.scalikejdbc.FirstUploadJdbc.find(Seq(1L)) must beEmpty) and
        (job.map(ImageImportHandler.stateOf(_).firstUploadsUnchecked) must beSome(1L))
    }

    "import files when the first-upload lookup throws, leaving them unchecked" in {
      val c = contest()
      val commons = new FakeCommonsSource(files.take(1)) {
        override def firstUploads(ids: Seq[Long]): CommonsSource.FirstUploads =
          throw new RuntimeException("simulated metadata lookup failure")
      }
      val result = new TestImportServices(commons).imageService.importFiles(c, winners, "")
      (JobJdbc.findById(result.toOption.get.id).map(_.status) must beSome(JobStatus.Done)) and
        (members(c).keySet === Set(1L)) and (db.scalikejdbc.FirstUploadJdbc.find(Seq(1L)) must beEmpty)
    }

    "store the first uploads Commons answered, and leave a file it answered no history for unchecked" in {
      val c = contest()
      val at = java.time.Instant.parse("2020-05-01T12:00:00Z")
      val commons = new FakeCommonsSource(Seq(files.head.copy(firstUpload = Some(CommonsSource.FirstUpload(Some(at), Some("Uploader")))),
        files(1)))
      val job = new TestImportServices(commons).imageService.importFiles(c, winners, "").toOption.flatMap(j => JobJdbc.findById(j.id))
      (db.scalikejdbc.FirstUploadJdbc.find(Seq(1L, 2L)) ===
        Map(1L -> db.scalikejdbc.FirstUploadJdbc.Checked(Some(at), Some("Uploader")))) and
        (members(c).keySet === Set(1L, 2L)) and
        (job.map(ImageImportHandler.stateOf(_).firstUploadsUnchecked) must beSome(1L))
    }

    "record a stored file's first upload without locking the rounds it is in, another contest's too" in {
      import scala.concurrent.{Await, Future}
      import scala.concurrent.ExecutionContext.Implicits.global
      import scala.concurrent.duration._
      val c = contest()
      val other = contestDao.create(Some(2), "Wiki Loves Earth", 2025, "Nepal")
      // file 1 stored as Commons has it (an import changes nothing of it), in a round of the other contest
      imageDao.batchInsert(Seq(files.head.image))
      val round = roundDao.create(db.scalikejdbc.Round(None, 1, Some("R"), other.getId, active = true))
      DB.autoCommit(implicit s => sql"INSERT INTO round_image (round_id, page_id, status) VALUES (${round.getId}, 1, 'in')".update())
      val at = java.time.Instant.parse("2020-05-01T12:00:00Z")
      val commons = new FakeCommonsSource(Seq(files.head.copy(firstUpload = Some(CommonsSource.FirstUpload(Some(at), Some("Uploader"))))))
      // another transaction holds that round for update while the import runs
      val locked = new java.util.concurrent.CountDownLatch(1)
      val release = new java.util.concurrent.CountDownLatch(1)
      val holder = Future(DB.localTx { implicit s =>
        sql"SELECT id FROM round WHERE id = ${round.getId} FOR UPDATE".map(_.long(1)).single()
        locked.countDown()
        release.await(60, java.util.concurrent.TimeUnit.SECONDS)
      })
      locked.await(20, java.util.concurrent.TimeUnit.SECONDS)
      val imported =
        try scala.util.Try(Await.result(Future(new TestImportServices(commons).imageService.importFiles(c, winners, "")), 25.seconds))
        finally release.countDown()
      Await.result(holder, 30.seconds)
      (imported.toOption.flatMap(_.toOption).flatMap(j => JobJdbc.findById(j.id)).map(_.status) must beSome(JobStatus.Done)) and
        (db.scalikejdbc.FirstUploadJdbc.find(Seq(1L)).get(1L) must
          beSome(db.scalikejdbc.FirstUploadJdbc.Checked(Some(at), Some("Uploader"))))
    }

    "import the files of the contest's countries, with them, page by page" in {
      val c = contest()
      // two files a step: the first has only icons
      new TestImportServices(new FakeCommonsSource(files), pageSize = Some(2)).imageService.importFiles(c, winners, "")

      members(c) === Map(11L -> Some("Armenia"), 12L -> Some("Armenia"), 13L -> Some("Bangladesh"), 14L -> Some("Benin"))
      countries(c) === Map(11L -> "Armenia", 12L -> "Armenia", 13L -> "Bangladesh", 14L -> "Benin")
      val categoryId = contestDao.findById(c.getId).get.categoryId.get
      val armenia = FileList.Category(categoryId, deletedOnly = false, Some(ImageJdbc.CountryFilter(Seq(11L, 12L))))
      ImageJdbc.listFiles(armenia, None, 10, 0).map(_.image.pageId) === Seq(11L, 12L)
      ImageJdbc.fileRank(armenia, None, 12L) === 1
    }

    "give a part's files its country by the parent categories, and take the other prefix" in {
      val c = contest()
      val uk = s"$root in the United Kingdom"
      val parts = Seq(
        withCategories(21, "Mosedale.jpg", Seq(root, s"$root in England", uk)),
        withCategories(22, "Mountain Hare.jpg", Seq(root, s"$root in Scotland", uk)),
        withCategories(23, "Serengeti.jpg", Seq("Category:Wiki Loves Earth 2026 in Tanzania")),
        file(24, "Kinabalu.jpg", "Malaysia")
      )
      val commons = new FakeCommonsSource(parts, parents = Map(
        s"$root in England" -> Seq(root, uk), s"$root in Scotland" -> Seq(root, uk)))
      new TestImportServices(commons).imageService.importFiles(c, winners, "")

      countries(c) === Map(21L -> "the United Kingdom", 22L -> "the United Kingdom", 23L -> "Tanzania",
        24L -> "Malaysia")
    }

    "import all its files for a contest without country categories" in {
      val c = contest()
      // the root category has files (the fake's default count): no reason to leave any out
      val commons = new FakeCommonsSource(files.take(3) :+ withCategories(11, "Lake.jpg", Seq("Category:Lakes")))
      val services = new TestImportServices(commons, pageSize = Some(2))
      val job = services.imageService.importFiles(c, winners, "")

      members(c) === Map(1L -> None, 2L -> None, 3L -> None, 11L -> None)
      val done = JobJdbc.findById(job.toOption.get.id).get
      ImageImportHandler.stateOf(done).byCountry === Some(false)
      ImageImportHandler.stateOf(done).notInCountries === 0L
      // shown on the job: no file in a country category, so none left out
      (services.imageImport.details(done) \ "byCountry").as[Boolean] === false
    }

    "keep only its countries' files when the root category holds only their categories" in {
      val c = contest()
      // the first step has only icons: the next files are looked at for a country
      val commons = new FakeCommonsSource(files, categoryCounts = Map(root -> 0L))
      val job = new TestImportServices(commons, pageSize = Some(2)).imageService.importFiles(c, winners, "")

      members(c) === Map(11L -> Some("Armenia"), 12L -> Some("Armenia"), 13L -> Some("Bangladesh"), 14L -> Some("Benin"))
      val done = JobJdbc.findById(job.toOption.get.id).get
      done.status === JobStatus.Done
      ImageImportHandler.stateOf(done).byCountry === Some(true)
      ImageImportHandler.stateOf(done).notInCountries === 3L
    }

    "decide again on a Retry when Commons fails while looking ahead for a country" in {
      val c = contest()
      val commons = new FakeCommonsSource(files, categoryCounts = Map(root -> 0L))
      commons.failListCall = 2 // the first step's look ahead, after its own listing
      val services = new TestImportServices(commons, pageSize = Some(2))
      val id = services.imageService.importFiles(c, winners, "").toOption.get.id

      val failed = JobJdbc.findById(id).get
      failed.status === JobStatus.Failed
      ImageImportHandler.stateOf(failed).byCountry must beNone
      members(c) must beEmpty

      services.scheduler.retry(id) must beRight
      val done = JobJdbc.findById(id).get
      done.status === JobStatus.Done
      ImageImportHandler.stateOf(done).byCountry === Some(true)
      members(c) === Map(11L -> Some("Armenia"), 12L -> Some("Armenia"), 13L -> Some("Bangladesh"), 14L -> Some("Benin"))
    }

    /** `icons` icons, then a file in Armenia; a file a step and a request, so the first step
      * looks ahead one file a listing.
      */
    def iconsThenCountry(icons: Int) = {
      val c = contest()
      val page = (1 to icons).map(i => file(i.toLong, s"$i green.svg")) :+ file(icons + 1L, "Lake.jpg", "Armenia")
      val services = new TestImportServices(new FakeCommonsSource(page, maxIdsPerRequest = 1), pageSize = Some(1))
      val job = JobJdbc.findById(services.imageService.importFiles(c, winners, "").toOption.get.id).get
      (members(c), ImageImportHandler.stateOf(job))
    }

    "look ahead for a country up to the listing limit" in {
      // the first step's icon, then CountryProbeRequests listings: up to file 1 + 20
      val (members, state) = iconsThenCountry(ImageImportHandler.CountryProbeRequests)
      members === Map((ImageImportHandler.CountryProbeRequests + 1L) -> Some("Armenia"))
      state.byCountry === Some(true)
      state.notInCountries === ImageImportHandler.CountryProbeRequests.toLong
    }

    "import all the files when the first country file is beyond the listing limit" in {
      val (members, state) = iconsThenCountry(ImageImportHandler.CountryProbeRequests + 1)
      members.size === ImageImportHandler.CountryProbeRequests + 2
      members(ImageImportHandler.CountryProbeRequests + 2L) === Some("Armenia") // still given its country
      members.count(_._2.isEmpty) === ImageImportHandler.CountryProbeRequests + 1
      state.byCountry === Some(false)
      state.notInCountries === 0L
    }

    "keep only a national contest's files in a country category, as when its root category has files" in {
      // a national contest is named as its kind (ContestKind), so its root category is the
      // international one, which has files of its own on Commons: it was filtered so before
      val c = contestDao.create(Some(2), "Wiki Loves Earth", 2026, "Ukraine", images = Some(winners))
      ContestCountries.root(c) === root
      ContestCountries.ofManyCountries(c) must beFalse
      new TestImportServices(new FakeCommonsSource(files)).imageService.importFiles(c, winners, "")

      members(c) === Map(11L -> Some("Armenia"), 12L -> Some("Armenia"), 13L -> Some("Bangladesh"), 14L -> Some("Benin"))
    }

    "keep leaving out the files in no country after a step without any in one" in {
      val c = contest()
      val iconsLast = Seq(file(1, "Lake.jpg", "Armenia"), file(2, "Savè.jpg", "Benin"), file(3, "1 green.svg"),
        file(4, "Logo.svg"))
      new TestImportServices(new FakeCommonsSource(iconsLast), pageSize = Some(2)).imageService.importFiles(c, winners, "")

      members(c) === Map(1L -> Some("Armenia"), 2L -> Some("Benin"))
    }

    "import its other files with their countries when Commons sends one without its image info" in {
      val c = contest()
      val commons = new FakeCommonsSource(files.drop(3)) // 11 to 14, two a step
      commons.noInfo = Set(12L)
      commons.failListCall = 2 // the second step fails, after the first wrote its files
      val services = new TestImportServices(commons, pageSize = Some(2))
      val id = services.imageService.importFiles(c, winners, "").toOption.get.id

      JobJdbc.findById(id).get.status === JobStatus.Failed
      members(c) === Map(11L -> Some("Armenia"))
      imageDao.findById(12L) must beNone

      services.scheduler.retry(id) must beRight
      JobJdbc.findById(id).get.status === JobStatus.Done
      members(c) === Map(11L -> Some("Armenia"), 13L -> Some("Bangladesh"), 14L -> Some("Benin"))
      countryCategories(12L) must beEmpty
    }
  }

  "a category or a template" should {

    def importedWithCountries(source: String) = {
      val c = contestDao.create(Some(1), "Wiki Loves Earth", 2026, "International", images = Some(source))
      new TestImportServices(new FakeCommonsSource(files), pageSize = Some(2)).imageService.importFiles(c, source, "")

      // all their files: their source is no page with icons
      members(c) === Map(1L -> None, 2L -> None, 3L -> None, 11L -> Some("Armenia"), 12L -> Some("Armenia"),
        13L -> Some("Bangladesh"), 14L -> Some("Benin"))
    }

    "give a contest of many countries' files their countries, of a category" in importedWithCountries(root)

    "give a contest of many countries' files their countries, of a template" in
      importedWithCountries("Template:Wiki Loves Earth 2026")

    "leave a national contest's files as they were, without asking for their categories" in {
      val c = contestDao.create(Some(2), "Wiki Loves Earth", 2026, "Ukraine", images = Some("Category:X"))
      val commons = new FakeCommonsSource(files)
      new TestImportServices(commons).imageService.importFiles(c, "Category:X", "")

      members(c).values.toSet === Set(None)
      members(c).size === files.size
      commons.categoryCalls.get === 0
    }
  }

  "a pasted list" should {

    "give its files their countries, keeping those in none" in {
      val c = contest()
      val commons = new FakeCommonsSource(files)
      new TestImportServices(commons).imageService.importFiles(c, winners, "File:Lake.jpg\nFile:Logo.svg")

      members(c) === Map(11L -> Some("Armenia"), 3L -> None)
    }

    "leave a national contest's files as they were, without asking for their categories" in {
      val c = contestDao.create(Some(2), "Wiki Loves Earth", 2026, "Ukraine", images = Some("Category:X"))
      val commons = new FakeCommonsSource(files)
      new TestImportServices(commons).imageService.importFiles(c, "Category:X", "File:Lake.jpg\nFile:Logo.svg")

      members(c) === Map(11L -> None, 3L -> None)
      commons.categoryCalls.get === 0
    }

    "keep a shared file's monument id and description, which its national contest set, when imported again" in {
      val c = contest()
      // stored by the Ukrainian contest, with its monument id and description
      val lake = files.find(_.image.pageId == 11L).get
      imageDao.batchInsert(Seq(lake.image.copy(monumentId = Some("05-101-0001"), description = Some("Озеро"))))
      val commons = new FakeCommonsSource(files)
      new TestImportServices(commons).imageService.importFiles(c, winners, "File:Lake.jpg")
      new TestImportServices(commons).imageService.importFiles(c, winners, "File:Lake.jpg") // now the contest's

      val stored = imageDao.findById(11L).get
      stored.monumentId === Some("05-101-0001")
      stored.description === Some("Озеро")
    }

    "add a file's new country when imported again, never taking it out of a category" in {
      val c = contest()
      new TestImportServices(new FakeCommonsSource(files)).imageService.importFiles(c, winners, "File:Lake.jpg")
      val moved = files.map(f => if (f.image.pageId == 11L) f.copy(categories = Seq(s"$root in Georgia")) else f)
      new TestImportServices(new FakeCommonsSource(moved)).imageService.importFiles(c, winners, "File:Lake.jpg")

      countryCategories(11L).toSet === Set(s"$root in Armenia", s"$root in Georgia")
    }

    "give a file Commons sends without its image info its country only if it is stored" in {
      val c = contest()
      imageDao.batchInsert(Seq(files.find(_.image.pageId == 12L).get.image)) // another contest's
      val commons = new FakeCommonsSource(files)
      commons.noInfo = Set(11L, 12L)
      val job = new TestImportServices(commons).imageService
        .importFiles(c, winners, "File:Lake.jpg\nFile:Eagle flight.webm\nFile:Egret.jpg")

      JobJdbc.findById(job.toOption.get.id).get.status === JobStatus.Done
      members(c) === Map(13L -> Some("Bangladesh"))
      imageDao.findById(11L) must beNone
      countryCategories(11L) must beEmpty
      countryCategories(12L) === Seq(s"$root in Armenia")
    }
  }

  /** The file's contest country categories. */
  private def countryCategories(pageId: Long): Seq[String] = DB.readOnly { implicit s =>
    sql"""SELECT c.title FROM category_members cc JOIN category c ON c.id = cc.category_id
          WHERE cc.page_id = $pageId AND c.title LIKE ${s"$root in %"}""".map(_.string(1)).list()
  }
}
