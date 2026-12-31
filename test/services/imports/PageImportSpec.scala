package services.imports

import db.scalikejdbc.ImageJdbc
import db.scalikejdbc.ImageJdbc.FileList
import db.scalikejdbc.{FirstUploadJdbc, HeldRoundLock, Round}
import scalikejdbc._
import services.TestImportServices
import services.jobs.{JobJdbc, JobStatus}
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

import java.time.Instant

/** Importing the files of a WLx contest's winners page ([[ImportSource.PageFiles]]) or a
  * list: each with its country, of the contest's country category it is in
  * ([[ContestCountries]]); of a page, only those in one, not the icons and logo it shows.
  */
class PageImportSpec extends ScopedDbSpec {

  /** The example's winners page and its contest's category of every country's files, of the example's year. */
  private def winners(implicit p: Pages) = s"Commons:Wiki Loves Earth ${p.year}/Winners"
  private def root(implicit p: Pages) = s"Category:Images from Wiki Loves Earth ${p.year}"

  /** The example's page ids, a block of [[Unique.pageIds]]: file `n` (the numbers the examples name, from 1) has
    * page id `p(n)`, so that each example's files are its own and the examples still name them by number.
    *
    * And its contest's year, which the titles of the contest's country categories have
    * ([[ContestCountries.prefixes]]): a year of the example's own ([[Unique.year]]), so that no other example's or
    * spec's country category is its, in any spelling.
    */
  private final class Pages {
    private val Size = 64
    private val first = Unique.pageIds(Size).head
    val year: Int = Unique.year()

    def apply(n: Long): Long = {
      require(n >= 1 && n <= Size, s"file $n")
      first + n - 1
    }

    /** The number of the file of this page id. */
    def number(pageId: Long): Long = pageId - first + 1
  }

  private def file(id: Long, title: String, countries: String*)(implicit p: Pages) =
    withCategories(id, title,
      (if (countries.isEmpty) Seq("Category:Green icons") else Seq(root)) ++
        countries.map(c => s"$root in $c"))

  /** File `n`, of page id `p(n)`. */
  private def withCategories(n: Long, title: String, categories: Seq[String])(implicit p: Pages) = {
    val id = p(n)
    FakeFile(Image(id, s"File:$title", Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$id"), None, 640, 480),
      categories = categories)
  }

  /** The page's files, in page id order: the icons and the logo are the oldest. */
  private def files(implicit p: Pages) = Seq(
    file(1, "1 green.svg"), file(2, "2 green.svg"), file(3, "Logo.svg"),
    file(11, "Lake.jpg", "Armenia"), file(12, "Eagle flight.webm", "Armenia"),
    file(13, "Egret.jpg", "Bangladesh", "Bangladesh under assessment"), file(14, "Savè.jpg", "Benin")
  )

  /** The contest's files' countries, as its files page has them, by file number. */
  private def countries(c: ContestJury)(implicit p: Pages): Map[Long, String] = {
    val stored = contestDao.findById(c.getId).get
    ContestCountries.fileCountries(stored,
      ImageJdbc.categoryCountryLinks(stored.categoryId.get, ContestCountries.prefixes(stored)))
      .map { case (id, country) => p.number(id) -> country }
  }

  private def contest()(implicit p: Pages): ContestJury =
    TestData.insertContest("Wiki Loves Earth", p.year, "International", images = Some(winners))

  /** The files' first uploads as stored, by file number. */
  private def firstUploads(ns: Long*)(implicit p: Pages): Map[Long, FirstUploadJdbc.Checked] =
    FirstUploadJdbc.find(ns.map(p(_))).map { case (id, checked) => p.number(id) -> checked }

  /** The contest's files: file number -> its country category's country. */
  private def members(c: ContestJury)(implicit p: Pages): Map[Long, Option[String]] = {
    val categoryId = contestDao.findById(c.getId).get.categoryId.get
    sql"""SELECT m.page_id, c.title FROM category_members m
              LEFT JOIN (category_members cc JOIN category c ON c.id = cc.category_id AND c.title LIKE ${s"$root in %"})
                ON cc.page_id = m.page_id
            WHERE m.category_id = $categoryId"""
      .map(rs => p.number(rs.long(1)) -> rs.stringOpt(2).map(_.stripPrefix(s"$root in "))).list().toMap
  }

  "a winners page" should {

    "import files when the first-upload lookup fails, leaving them unchecked and counted" in {
      implicit val p: Pages = new Pages
      val c = contest()
      val at = Instant.parse("2020-05-01T12:00:00Z")
      val commons =
        new FakeCommonsSource(files.take(1).map(_.copy(firstUpload = Some(CommonsSource.FirstUpload(Some(at), None)))))
      commons.failFirstUploadBatches = Set(1)
      val job = new TestImportServices(commons).imageService.importFiles(c, winners, "").toOption.flatMap(j =>
        JobJdbc.findById(j.id))
      (job.map(_.status) must beSome(JobStatus.Done)) and
        (members(c).keySet === Set(1L)) and (firstUploads(1L) must beEmpty) and
        (job.map(ImageImportHandler.stateOf(_).firstUploadsUnchecked) must beSome(1L))
    }

    "import files when the first-upload lookup throws, leaving them unchecked" in {
      implicit val p: Pages = new Pages
      val c = contest()
      val commons = new FakeCommonsSource(files.take(1)) {
        override def firstUploads(ids: Seq[Long]): CommonsSource.FirstUploads =
          throw new RuntimeException("simulated metadata lookup failure")
      }
      val result = new TestImportServices(commons).imageService.importFiles(c, winners, "")
      (JobJdbc.findById(result.toOption.get.id).map(_.status) must beSome(JobStatus.Done)) and
        (members(c).keySet === Set(1L)) and (firstUploads(1L) must beEmpty)
    }

    "store the first uploads Commons answered, and leave a file it answered no history for unchecked" in {
      implicit val p: Pages = new Pages
      val c = contest()
      val at = Instant.parse("2020-05-01T12:00:00Z")
      val commons =
        new FakeCommonsSource(Seq(files.head.copy(firstUpload = Some(CommonsSource.FirstUpload(Some(at), Some("Uploader")))),
          files.apply(1)))
      val job = new TestImportServices(commons).imageService.importFiles(c, winners, "").toOption.flatMap(j =>
        JobJdbc.findById(j.id))
      (firstUploads(1L, 2L) ===
        Map(1L -> FirstUploadJdbc.Checked(Some(at), Some("Uploader")))) and
        (members(c).keySet === Set(1L, 2L)) and
        (job.map(ImageImportHandler.stateOf(_).firstUploadsUnchecked) must beSome(1L))
    }

    "record a stored file's first upload without locking the rounds it is in, another contest's too" in {
      implicit val p: Pages = new Pages
      val c = contest()
      val other = TestData.insertContest("Wiki Loves Earth", 2025, "Nepal")
      // file 1 stored as Commons has it (an import changes nothing of it), in a round of the other contest
      TestData.insertImages(Seq(files.head.image))
      val round = TestData.insertRound(Round(None, 1, Some("R"), other.getId, active = true))
      sql"INSERT INTO round_image (round_id, page_id, status) VALUES (${round.getId}, ${p(1)}, 'in')".update()
      val at = Instant.parse("2020-05-01T12:00:00Z")
      val commons =
        new FakeCommonsSource(Seq(files.head.copy(firstUpload = Some(CommonsSource.FirstUpload(Some(at), Some("Uploader"))))))
      // another transaction holds that round for update while the import runs
      val imported = HeldRoundLock.whileHeld(round.getId) {
        new TestImportServices(commons).imageService.importFiles(c, winners, "")
      }
      (imported.toOption.flatMap(_.toOption).flatMap(j => JobJdbc.findById(j.id)).map(_.status) must beSome(
        JobStatus.Done)) and
        (firstUploads(1L).get(1L) must
          beSome(FirstUploadJdbc.Checked(Some(at), Some("Uploader"))))
    }

    "import the files of the contest's countries, with them, page by page" in {
      implicit val p: Pages = new Pages
      val c = contest()
      // two files a step: the first has only icons
      new TestImportServices(new FakeCommonsSource(files), pageSize = Some(2)).imageService.importFiles(c, winners, "")

      members(c) === Map(11L -> Some("Armenia"), 12L -> Some("Armenia"), 13L -> Some("Bangladesh"), 14L -> Some("Benin"))
      countries(c) === Map(11L -> "Armenia", 12L -> "Armenia", 13L -> "Bangladesh", 14L -> "Benin")
      val categoryId = contestDao.findById(c.getId).get.categoryId.get
      val armenia = FileList.Category(categoryId, deletedOnly = false, Some(ImageJdbc.CountryFilter(Seq(p(11), p(12)))))
      ImageJdbc.listFiles(armenia, None, 10, 0).map(_.image.pageId) === Seq(p(11), p(12))
      ImageJdbc.fileRank(armenia, None, p(12)) === 1
    }

    "give a part's files its country by the parent categories, and take the other prefix" in {
      implicit val p: Pages = new Pages
      val c = contest()
      val uk = s"$root in the United Kingdom"
      val parts = Seq(
        withCategories(21, "Mosedale.jpg", Seq(root, s"$root in England", uk)),
        withCategories(22, "Mountain Hare.jpg", Seq(root, s"$root in Scotland", uk)),
        withCategories(23, "Serengeti.jpg", Seq(s"Category:Wiki Loves Earth ${p.year} in Tanzania")),
        file(24, "Kinabalu.jpg", "Malaysia")
      )
      val commons = new FakeCommonsSource(parts,
        parents = Map(
          s"$root in England" -> Seq(root, uk), s"$root in Scotland" -> Seq(root, uk)))
      new TestImportServices(commons).imageService.importFiles(c, winners, "")

      countries(c) === Map(21L -> "the United Kingdom", 22L -> "the United Kingdom", 23L -> "Tanzania",
        24L -> "Malaysia")
    }

    "import all its files for a contest without country categories" in {
      implicit val p: Pages = new Pages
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
      implicit val p: Pages = new Pages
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
      implicit val p: Pages = new Pages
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
    def iconsThenCountry(icons: Int): (Map[Long, Option[String]], ImportState) = {
      implicit val p: Pages = new Pages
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
      implicit val p: Pages = new Pages
      // a national contest is named as its kind (ContestKind), so its root category is the
      // international one, which has files of its own on Commons: it was filtered so before
      val c = TestData.insertContest("Wiki Loves Earth", p.year, "Ukraine", images = Some(winners))
      ContestCountries.root(c) === root
      ContestCountries.ofManyCountries(c) must beFalse
      new TestImportServices(new FakeCommonsSource(files)).imageService.importFiles(c, winners, "")

      members(c) === Map(11L -> Some("Armenia"), 12L -> Some("Armenia"), 13L -> Some("Bangladesh"), 14L -> Some("Benin"))
    }

    "keep leaving out the files in no country after a step without any in one" in {
      implicit val p: Pages = new Pages
      val c = contest()
      val iconsLast = Seq(file(1, "Lake.jpg", "Armenia"), file(2, "Savè.jpg", "Benin"), file(3, "1 green.svg"),
        file(4, "Logo.svg"))
      new TestImportServices(new FakeCommonsSource(iconsLast), pageSize = Some(2)).imageService.importFiles(c, winners,
        "")

      members(c) === Map(1L -> Some("Armenia"), 2L -> Some("Benin"))
    }

    "import its other files with their countries when Commons sends one without its image info" in {
      implicit val p: Pages = new Pages
      val c = contest()
      val commons = new FakeCommonsSource(files.drop(3)) // 11 to 14, two a step
      commons.noInfo = Set(p(12))
      commons.failListCall = 2 // the second step fails, after the first wrote its files
      val services = new TestImportServices(commons, pageSize = Some(2))
      val id = services.imageService.importFiles(c, winners, "").toOption.get.id

      JobJdbc.findById(id).get.status === JobStatus.Failed
      members(c) === Map(11L -> Some("Armenia"))
      imageDao.findById(p(12)) must beNone

      services.scheduler.retry(id) must beRight
      JobJdbc.findById(id).get.status === JobStatus.Done
      members(c) === Map(11L -> Some("Armenia"), 13L -> Some("Bangladesh"), 14L -> Some("Benin"))
      countryCategories(12L) must beEmpty
    }
  }

  "a category or a template" should {

    def importedWithCountries(sourceOf: Pages => String) = {
      implicit val p: Pages = new Pages
      val source = sourceOf(p)
      val c = TestData.insertContest("Wiki Loves Earth", p.year, "International", images = Some(source))
      new TestImportServices(new FakeCommonsSource(files), pageSize = Some(2)).imageService.importFiles(c, source, "")

      // all their files: their source is no page with icons
      members(c) === Map(1L -> None, 2L -> None, 3L -> None, 11L -> Some("Armenia"), 12L -> Some("Armenia"),
        13L -> Some("Bangladesh"), 14L -> Some("Benin"))
    }

    "give a contest of many countries' files their countries, of a category" in importedWithCountries(root(_))

    "give a contest of many countries' files their countries, of a template" in
      importedWithCountries(p => s"Template:Wiki Loves Earth ${p.year}")

    "leave a national contest's files as they were, without asking for their categories" in {
      implicit val p: Pages = new Pages
      val c = TestData.insertContest("Wiki Loves Earth", p.year, "Ukraine", images = Some("Category:X"))
      val commons = new FakeCommonsSource(files)
      new TestImportServices(commons).imageService.importFiles(c, "Category:X", "")

      members(c).values.toSet === Set(None)
      members(c).size === files.size
      commons.categoryCalls.get === 0
    }
  }

  "a pasted list" should {

    "give its files their countries, keeping those in none" in {
      implicit val p: Pages = new Pages
      val c = contest()
      val commons = new FakeCommonsSource(files)
      new TestImportServices(commons).imageService.importFiles(c, winners, "File:Lake.jpg\nFile:Logo.svg")

      members(c) === Map(11L -> Some("Armenia"), 3L -> None)
    }

    "leave a national contest's files as they were, without asking for their categories" in {
      implicit val p: Pages = new Pages
      val c = TestData.insertContest("Wiki Loves Earth", p.year, "Ukraine", images = Some("Category:X"))
      val commons = new FakeCommonsSource(files)
      new TestImportServices(commons).imageService.importFiles(c, "Category:X", "File:Lake.jpg\nFile:Logo.svg")

      members(c) === Map(11L -> None, 3L -> None)
      commons.categoryCalls.get === 0
    }

    "keep a shared file's monument id and description, which its national contest set, when imported again" in {
      implicit val p: Pages = new Pages
      val c = contest()
      // stored by the Ukrainian contest, with its monument id and description
      val lake = files.find(_.image.pageId == p(11)).get
      TestData.insertImages(Seq(lake.image.copy(monumentId = Some("05-101-0001"), description = Some("Озеро"))))
      val commons = new FakeCommonsSource(files)
      new TestImportServices(commons).imageService.importFiles(c, winners, "File:Lake.jpg")
      new TestImportServices(commons).imageService.importFiles(c, winners, "File:Lake.jpg") // now the contest's

      val stored = imageDao.findById(p(11)).get
      stored.monumentId === Some("05-101-0001")
      stored.description === Some("Озеро")
    }

    "add a file's new country when imported again, never taking it out of a category" in {
      implicit val p: Pages = new Pages
      val c = contest()
      new TestImportServices(new FakeCommonsSource(files)).imageService.importFiles(c, winners, "File:Lake.jpg")
      val moved = files.map(f => if (f.image.pageId == p(11)) f.copy(categories = Seq(s"$root in Georgia")) else f)
      new TestImportServices(new FakeCommonsSource(moved)).imageService.importFiles(c, winners, "File:Lake.jpg")

      countryCategories(11L).toSet === Set(s"$root in Armenia", s"$root in Georgia")
    }

    "give a file Commons sends without its image info its country only if it is stored" in {
      implicit val p: Pages = new Pages
      val c = contest()
      TestData.insertImages(Seq(files.find(_.image.pageId == p(12)).get.image)) // another contest's
      val commons = new FakeCommonsSource(files)
      commons.noInfo = Set(p(11), p(12))
      val job = new TestImportServices(commons).imageService
        .importFiles(c, winners, "File:Lake.jpg\nFile:Eagle flight.webm\nFile:Egret.jpg")

      JobJdbc.findById(job.toOption.get.id).get.status === JobStatus.Done
      members(c) === Map(13L -> Some("Bangladesh"))
      imageDao.findById(p(11)) must beNone
      countryCategories(11L) must beEmpty
      countryCategories(12L) === Seq(s"$root in Armenia")
    }
  }

  /** File `n`'s contest country categories. */
  private def countryCategories(n: Long)(implicit p: Pages): Seq[String] =
    sql"""SELECT c.title FROM category_members cc JOIN category c ON c.id = cc.category_id
          WHERE cc.page_id = ${p(n)} AND c.title LIKE ${s"$root in %"}""".map(_.string(1)).list()
}
