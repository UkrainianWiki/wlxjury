package controllers
package contest.imports

import db.scalikejdbc.{CategoryJdbc, ImageJdbc, Round}
import org.intracer.wmua.{ContestJury, Image, JuryTestHelpers}
import org.specs2.specification.core.Fragment
import play.api.Configuration
import scalikejdbc.{DB, scalikejdbcSQLInterpolationImplicitDef}
import services.imports.{
  CommonsLogin,
  DeletedFiles,
  FakeCommonsSource,
  FakeFile,
  ImageImportHandler,
  ImportState,
  MwCommonsSource
}
import services.jobs.{Job, JobJdbc, JobStatus}
import services.{ImageService, TestImportServices}
import testkit.DbSpec
import testkit.{TestData, Unique}

/** "Import files" and the files' half of "Update monuments", as background jobs run
  * inline, over a fake Commons (and once over the real one, with -Dintegration=true).
  */
class AppendImagesSpec extends DbSpec with JuryTestHelpers {

  stopOnFail

  private val category = "Category:Category Name"
  private val idTemplate = "MonumentId"

  private def createContest(
      monumentIdTemplate: Option[String] = None,
      images: Option[String] = Some(category)
  ): ContestJury =
    TestData.insertContest(
      name = "WLE",
      year = 2015,
      country = "Ukraine",
      images = images,
      categoryId = None,
      monumentIdTemplate = monumentIdTemplate
    )

  /** The contest's files, as stored. */
  private def stored(contest: ContestJury): Seq[Image] =
    imageDao.findByContest(contestDao.findById(contest.getId).get).sortBy(_.pageId)

  /** Imports `images` as Commons has them (the file page's text has their description):
    * the job afterwards.
    */
  private def importFiles(images: Seq[Image], contest: ContestJury, source: String = category, titles: String = "",
      pageSize: Option[Int] = Some(50)): Job =
    importFrom(new FakeCommonsSource(images.map(file)), contest, source, titles, pageSize)

  private def importFrom(commons: FakeCommonsSource, contest: ContestJury, source: String = category,
      titles: String = "",
      pageSize: Option[Int]): Job = {
    val services = new TestImportServices(commons, pageSize)
    val job = services.imageService.importFiles(contest, source, titles).toOption.get
    JobJdbc.findById(job.id).get
  }

  /** Imports `images` from a pasted list: what became of the contest's previous list. */
  private def importListed(images: Seq[Image], contest: ContestJury, source: String): ImageService.ListCopy =
    new TestImportServices(new FakeCommonsSource(images.map(file)), Some(50)).imageService
      .importFilesWithList(contest, source, images.map(_.title).mkString(System.lineSeparator))._2

  "importFiles" should {

    "import nothing from an empty source" in {
      val contest = createContest()
      importFiles(Nil, contest).status === JobStatus.Done
      stored(contest) === Nil
    }

    "get one image with text" in {
      implicit val pages: Pages = Pages()
      val images = Seq(image(11).copy(description = Some("descr"), monumentId = None))
      val contest = createContest(Some("NaturalMonument"))
      importFiles(images, contest)
      stored(contest) === images
    }

    "get one image with descr and monumentId" in {
      implicit val pages: Pages = Pages()
      val descr = s"descr. {{$idTemplate|12-345-11}}"
      val images = Seq(image(11).copy(description = Some(descr)))
      val contest = createContest(Some(idTemplate))
      importFiles(images, contest)
      stored(contest) === images
    }

    "get several images in pages, with descr and monumentId" in {
      implicit val pages: Pages = Pages()
      val images = (11 to 15).map(id => image(id).copy(description = Some(s"{{$idTemplate|12-345-$id}}")))
      val contest = createContest(Some(idTemplate))
      val job = importFiles(images, contest, pageSize = Some(2))
      stored(contest) === images
      val done = JobJdbc.findById(job.id).get
      done.status === JobStatus.Done
      done.progressDone === Some(5L)
      done.progressTotal === Some(5L)
      ImageImportHandler.stateOf(done).inserted === 5L
    }

    "get images from list, and report the missing ones" in {
      implicit val pages: Pages = Pages()
      val images = (11 to 15).map(id => image(id).copy(monumentId = None))
      val contest = createContest()
      val list = (images.map(_.title) :+ "File:Missing.jpg").mkString(System.lineSeparator)
      val job = importFiles(images, contest, source = "", titles = list, pageSize = Some(2))
      stored(contest) === images
      val done = JobJdbc.findById(job.id).get
      ImageImportHandler.stateOf(done).missingTitles === Seq("File:Missing.jpg")
      ImageImportHandler.stateOf(done).missing === 1L
      ImageImportHandler.paramsOf(done).titleCount === 6
      ImageImportHandler.paramsOf(done).titles must beEmpty // not read back
      ImageImportHandler.titlesOf(done, 4, 10) === Seq(images(4).title, "File:Missing.jpg")
    }

    "add a source's and lists' files to the contest's own category, removing none" in {
      implicit val pages: Pages = Pages()
      val inSource = (11 to 13).map(id => image(id).copy(monumentId = None))
      val listed = (21 to 22).map(id => image(id).copy(monumentId = None))
      val contest = createContest()
      importFiles(inSource, contest)
      stored(contest) === inSource

      importFiles(listed.take(1), contest, titles = listed(0).title)
      importFiles(listed.drop(1), contest, titles = listed(1).title)
      stored(contest) === inSource ++ listed // the lists join the source's files, and each other

      // the source again: its new files are added, the listed ones stay
      val more = inSource :+ image(14).copy(monumentId = None)
      importFiles(more, contest)
      stored(contest) === (more ++ listed).sortBy(_.pageId)

      val updated = contestDao.findById(contest.getId).get
      updated.images === Some(category) // a list doesn't change the source
      updated.categoryId === Some(TestData.findOrInsertCategory(ImageService.ownCategory(contest.getId)))
    }

    "not add to another contest with the same source" in {
      implicit val pages: Pages = Pages()
      val inSource = (11 to 13).map(id => image(id).copy(monumentId = None))
      val listed = image(21).copy(monumentId = None)
      val contest = createContest()
      val other = createContest()
      importFiles(inSource, contest)
      importFiles(inSource, other)
      importFiles(Seq(listed), contest, source = "", titles = listed.title)
      stored(contest) === inSource :+ listed
      stored(other) === inSource
    }

    "start a contest's own category with the files of its shared one" in {
      implicit val pages: Pages = Pages()
      val images = (11 to 13).map(id => image(id).copy(monumentId = None))
      val listed = image(21).copy(monumentId = None)
      // the example's own source: a category row of the shared title that other examples' contests
      // have too is "of several contests", which is never copied
      val source = Unique.name(category)
      val contest = createContest(images = Some(source))
      // as before own categories: the contest's category is its source's, by title
      val shared = TestData.findOrInsertCategory(source)
      TestData.setContestCategory(contest.getId, shared)
      TestData.insertImages(images)
      TestData.addToCategory(shared, images)
      stored(contest) === images

      importListed(Seq(listed), contest, source) === ImageService.ListCopy.Copied(
        TestData.findOrInsertCategory(ImageService.ownCategory(contest.getId)))
      stored(contest) === images :+ listed
      imageDao.findByCategory(shared).map(_.pageId).sorted === images.map(_.pageId) // left as it was
    }

    "not start a contest's own category from a blank-titled one, nor from one of several contests" in {
      implicit val pages: Pages = Pages()
      val images = (11 to 13).map(id => image(id).copy(monumentId = None))
      val listed = image(21).copy(monumentId = None)
      TestData.insertImages(images)
      // the row every unnamed import once shared (production's category 248), and a category two
      // contests have as theirs (a source set by title)
      val blank = categoryTitled("")
      val source = Unique.name(category) // the example's own: its rows are compared below
      val shared = TestData.findOrInsertCategory(source)
      Seq(blank, shared).foreach(TestData.addToCategory(_, images))
      val (a, b, c) = (createContest(images = Some(source)), createContest(images = Some(source)),
        createContest(images = Some(source)))
      TestData.setContestCategory(a.getId, blank)
      TestData.setContestCategory(b.getId, shared)
      TestData.setContestCategory(c.getId, shared)

      forall(Seq(a, b)) { contest =>
        importListed(Seq(listed), contest, source) === ImageService.ListCopy.NotCopied
        stored(contest) === Seq(listed) // only what it imports: the old list is not copied
        contestDao.findById(contest.getId).get.categoryId === Some(
          TestData.findOrInsertCategory(ImageService.ownCategory(contest.getId)))
        importListed(Seq(listed), contest, source) === ImageService.ListCopy.Own // its own list now
      }
      // the old rows are left as they were, and so is the contest still on the shared one
      Seq(blank, shared).map(inCategory) === Seq.fill(2)(images.map(_.pageId))
      stored(c) === images
    }

    "fetch a step's files in one request when the account has apihighlimits" in {
      implicit val pages: Pages = Pages()
      val images = (1 to 120).map(id => image(id).copy(monumentId = None))
      val contest = createContest()
      val commons = new FakeCommonsSource(images.map(file), maxIdsPerRequest = 500)
      importFrom(commons, contest, pageSize = None).status === JobStatus.Done
      stored(contest) === images
      commons.listCalls.get === 1
      commons.detailCalls.get === 1
    }

    "fetch 50 files per request without apihighlimits" in {
      implicit val pages: Pages = Pages()
      val images = (1 to 120).map(id => image(id).copy(monumentId = None))
      val contest = createContest()
      val commons = new FakeCommonsSource(images.map(file))
      importFrom(commons, contest, pageSize = None).status === JobStatus.Done
      stored(contest) === images
      commons.listCalls.get === 3
      commons.detailCalls.get === 3
    }

    "split a configured step larger than the account allows into requests it allows" in {
      implicit val pages: Pages = Pages()
      val images = (1 to 120).map(id => image(id).copy(monumentId = None))
      val contest = createContest()
      val commons = new FakeCommonsSource(images.map(file))
      importFrom(commons, contest, pageSize = Some(200)).status === JobStatus.Done
      stored(contest) === images
      commons.listCalls.get === 1
      commons.detailCalls.get === 3
    }

    "refuse a page size that isn't positive" in {
      new ImageImportHandler(new FakeCommonsSource(Nil),
        Configuration("jobs.commonsImport.pageSize" -> 0)) must
        throwA[IllegalArgumentException]
    }

    "update images" in {
      implicit val pages: Pages = Pages()
      def withId(region: String) = (11 to 15).map(id =>
        image(id).copy(description = Some(s"{{$idTemplate|$region-345-$id}}"), monumentId = Some(s"$region-345-$id")))
      val contest = createContest(Some(idTemplate))
      importFiles(withId("12"), contest)
      stored(contest) === withId("12")
      val job = importFiles(withId("22"), contest)
      stored(contest) === withId("22")
      ImageImportHandler.stateOf(JobJdbc.findById(job.id).get) must beLike { case st: ImportState =>
        (st.inserted, st.linked, st.updated) === ((0L, 0L, 5L))
      }
    }

    "restore a file deleted on Commons and undeleted since, with its votes" in {
      implicit val pages: Pages = Pages()
      implicit val contest: ContestJury = createContest()
      val images = (11 to 13).map(image(_))
      importFiles(images, contest)
      val round = TestData.insertRound(Round(None, 1, None, contest.getId, createdAt = now, active = true)).getId
      val juror = createUsers("jury", 1).head.getId
      TestData.insertVote(pages(11), rate = 1, juryId = juror, roundId = round)
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(pages(11))))
      stored(contest).map(_.pageId) === Seq(pages(12), pages(13))

      importFiles(images, contest)

      stored(contest).map(_.pageId) === Seq(pages(11), pages(12), pages(13))
      selectionDao.byRound(round).map(_.pageId) === Seq(pages(11))
      sql"SELECT COUNT(*) FROM vote_aside WHERE round_id = $round".map(_.int(1)).single() === Some(0)
    }

    "remember the former title of a file renamed on Commons" in {
      implicit val pages: Pages = Pages()
      val contest = createContest()
      importFiles(Seq(image(11)), contest)
      val renamed = s"File:Renamed${pages(11)}.jpg"
      importFiles(Seq(image(11).copy(title = renamed)), contest)

      val former = image(11).title.stripPrefix("File:")
      ImageJdbc.findByFilename(former) must beNone
      ImageJdbc.findRenamed(former).map(_.title) must beSome(renamed)
    }

    "link another contest's files, and update those that changed" in {
      implicit val pages: Pages = Pages()
      val images = (11 to 15).map(id => image(id).copy(description = Some(s"{{$idTemplate|12-345-$id}}")))
      val changed = images.map(i => i.copy(description = Some(s"{{$idTemplate|22-345-${i.pageId}}}")))
      val contest1 =
        createContest(images = Some(category + 1), monumentIdTemplate = Some(idTemplate))
      val contest2 =
        createContest(images = Some(category + 2), monumentIdTemplate = Some(idTemplate))

      importFiles(images, contest1, source = category + 1)
      val job = importFiles(changed, contest2, source = category + 2)

      // one row per file: what Commons has now, for both contests (e.g. an author resolved
      // since the other contest's import)
      val updated = changed.map(i => i.copy(monumentId = Some(s"22-345-${i.pageId}")))
      stored(contest1) === updated
      stored(contest2) === updated
      ImageImportHandler.stateOf(JobJdbc.findById(job.id).get) must beLike { case st: ImportState =>
        (st.inserted, st.linked, st.updated) === ((0L, 5L, 5L))
      }
    }

    "resume a failed import from its page, without duplicates" in {
      implicit val pages: Pages = Pages()
      val images = (11 to 17).map(id => image(id).copy(monumentId = None))
      val contest = createContest()
      val commons = new FakeCommonsSource(images.map(file))
      commons.failListCall = 3
      val services = new TestImportServices(commons, pageSize = Some(2))
      val job = services.imageService.importFiles(contest, category, "").toOption.get

      val failed = JobJdbc.findById(job.id).get
      failed.status === JobStatus.Failed
      (failed.failure.map(_.key) must beSome(_root_.services.jobs.JobError.CrashedKey)) and
        (failed.failure.flatMap(_.reference) must beSome) and (failed.error must not(beSome(contain("Commons is down"))))
      ImageImportHandler.stateOf(failed).seen === 4L
      stored(contest).size === 4

      services.scheduler.retry(job.id) must beRight
      JobJdbc.findById(job.id).get.status === JobStatus.Done
      stored(contest) === images
      // no duplicates: the rows of the example's page ids are its files'
      sql"SELECT COUNT(*) FROM images WHERE page_id BETWEEN ${pages(0)} AND ${pages(Pages.Size - 1)}"
        .map(_.int(1)).single() === Some(images.size)
    }

    "set the contest's source" in {
      implicit val pages: Pages = Pages()
      val contest = createContest(images = None)
      importFiles(Seq(image(11).copy(monumentId = None)), contest)
      contestDao.findById(contest.getId).get.images === Some(category)
    }
  }

  "updateMonuments" should {

    "set the stored files' valid monument ids from their text, where they differ" in {
      implicit val pages: Pages = Pages()
      // ids as in the lists: dd-ddd-dddd
      val images = (11 to 14).map(id => image(id).copy(description = Some(s"{{$idTemplate|12-345-00$id}}")))
      val contest = createContest(Some(idTemplate))
      importFiles(images, contest)

      val texts = Map(
        pages(11) -> s"{{$idTemplate|22-345-0011}}", // changed
        pages(12) -> s"{{$idTemplate|12-345-0012}}", // the same
        pages(13) -> s"{{$idTemplate|22-345-13}}", // not valid: kept
        pages(14) -> "no template" // kept
      )
      val notStored = image(99).copy(description = Some(s"{{$idTemplate|22-345-0099}}"))
      val commons = new FakeCommonsSource(
        images.map(i => FakeFile(i, Some(texts(i.pageId)))) :+ file(notStored))
      val job = new TestImportServices(commons).imageService.updateMonuments(contest, category).last.toOption.get

      val done = JobJdbc.findById(job.id).get
      done.status === JobStatus.Done
      ImageImportHandler.stateOf(done).monumentIdsChanged === 1L
      stored(contest).map(i => i.pageId -> i.monumentId) === Seq(
        pages(11) -> Some("22-345-0011"), pages(12) -> Some("12-345-0012"), pages(13) -> Some("12-345-0013"),
        pages(14) -> Some("12-345-0014"))
      ImageJdbc.findById(pages(99)) must beNone
    }

    "do nothing for a contest without a monument id template" in {
      val contest = createContest()
      new TestImportServices(new FakeCommonsSource(Nil)).imageService.updateMonuments(contest, category) must beEmpty
    }
  }

  "importFiles over Commons" should {
    "get international images" in {
      if (!sys.props.get("integration").contains("true"))
        skipped("reads the live Wikimedia Commons: run with -Dintegration=true")
      val page = "Commons:Wiki Loves Earth 2019/Winners"
      val contest = createContest()
      val commons = new MwCommonsSource(Global.commons, CommonsLogin.anonymous(Global.commons))
      new TestImportServices(commons).imageService.importFiles(contest, page, "")
      stored(contest).size must be_>=(350)
    }
  }

  // Contests once shared one category: every import with no source the row of the empty title
  // (production's category 248), a source set by title or V24's "Images from <name> <year> in
  // <country>" its category. Each contest's import now gives it its own, and copies nothing from a
  // row another contest has too.
  "imports into two contests" should {
    val wle = ("WLE", 2017, "Ukraine")
    val wlm = ("WLM", 2018, "Armenia")
    // (case, the category both contests had before, if any, the import's source, the contests)
    val cases = Seq(
      ("with no source name, from the blank-titled row", Some(""), "", Seq(wle, wlm)),
      ("of the same Commons source, from its category", Some(category), category, Seq(wle, wlm)),
      ("of the same name, year and country, from its V24 category", Some("Images from WLE 2017 in Ukraine"), category,
        Seq(wle, wle)),
      ("of the same Commons source, with no category before", None, category, Seq(wle, wlm))
    )
    Fragment.foreach(cases) { case (name, before, source, identities) =>
      s"give each its own category, $name" in {
        implicit val pages: Pages = Pages()
        val old = (1 to 3).map(id => image(id).copy(monumentId = None))
        TestData.insertImages(old)
        val shared = before.map { title =>
          val id = categoryTitled(title)
          TestData.addToCategory(id, old)
          id
        }
        val contests = identities.zipWithIndex.map { case ((n, y, c), i) =>
          TestData.insertContest(n, y, c, images = Some(source))
        }
        shared.foreach(id => contests.foreach(c => TestData.setContestCategory(c.getId, id)))

        val imported = contests.zipWithIndex.map { case (contest, i) =>
          val added = image(21 + i).copy(monumentId = None)
          importFiles(Seq(added), contest, source = source, titles = if (source.isEmpty) added.title else "")
          added
        }
        val categories = contests.map(c => contestDao.findById(c.getId).get.categoryId)
        categories === contests.map(c => Some(TestData.findOrInsertCategory(ImageService.ownCategory(c.getId))))
        categories.distinct must haveSize(2)
        contests.map(stored) === imported.map(Seq(_)) // nothing copied from the row they had
        shared.map(inCategory) === shared.map(_ => old.map(_.pageId))
      }
    }
  }

  /** The category of `title`, found or added: titles are unique, so the examples that use one share its row (the
    * empty title's too: production's category 248, every unnamed import's once).
    */
  private def categoryTitled(title: String): Long =
    sql"SELECT id FROM category WHERE title = $title".map(_.long(1)).single.apply()
      .getOrElse(sql"INSERT INTO category (title) VALUES ($title)".updateAndReturnGeneratedKey.apply())

  /** The example's files in the category, by page id: other examples' files in a shared one are theirs. */
  private def inCategory(id: Long)(implicit pages: Pages): Seq[Long] =
    imageDao.findByCategory(id).map(_.pageId).filter(pages.contains).sorted

  /** The example's page ids: `pages(n)` is its file number `n`'s, from a block of its own (`Unique.pageIds`). */
  private final case class Pages(first: Long = Unique.pageIds(Pages.Size).head) {
    def apply(n: Int): Long = {
      require(n >= 0 && n < Pages.Size, s"file number $n")
      first + n
    }

    def contains(pageId: Long): Boolean = pageId >= first && pageId < first + Pages.Size
  }

  private object Pages {
    val Size = 200
  }

  /** The example's file number `n`: its page id is `pages(n)`, its title names that page id (titles are unique per
    * example too), its monument id names `n`.
    */
  private def image(n: Int)(implicit pages: Pages) = {
    val id = pages(n)
    Image(
      pageId = id,
      title = s"File:Image$id.jpg",
      url = Some(s"url$id"),
      pageUrl = None,
      width = 640,
      height = 480,
      monumentId = Some(s"12-345-$n"),
      // every contest's files are fetched with their text (for their authors): its description
      description = Some(""),
      size = Some(1234)
    )
  }

  private def file(i: Image) =
    FakeFile(i.copy(pageUrl = Some(s"pageUrl${i.pageId}")),
      Some(s"{{Information|description=${i.description.getOrElse("")}}}"))
}
