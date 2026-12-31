package services
package distribution
package source

import db.scalikejdbc._
import org.scalawiki.dto.Page
import play.api.libs.json.{JsObject, Json}
import scalikejdbc._
import services.imports.WikiTitle
import services.imports.{CommonsSource, FakeCommonsSource, FakeFile, FileTitlePage, ImportSource}
import services.jobs.{Job, JobJdbc, JobScheduler, JobStatus}
import services.jobs.{JobError, StepContext}
import services.{RoundService, TestRoundServices}
import testkit.LogCapture
import testkit.ScopedDbSpec
import testkit.TestData.addContestFiles
import ua.org.wikimedia.wlx.jury.cmd.DistributeImages
import ua.org.wikimedia.wlx.jury.{ContestJury, Image, UploadWindow}

import java.time.{Instant, LocalDate, ZoneId}
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** A round's source taken directly from a Commons category (R6b, V122; docs/plans/2026-11-28-round-editing-parity.md,
  * decision 1 "Category intake" and the maintainer's decision of 2026-11-30): the fill lists the category's files on
  * Commons as the version's lines and looks them up with the list's resolve; the same evaluator decides each file
  * (filters, marked deleted, the upload-date rule); a file outside the contest stays the round's unless "Also add
  * these files to the contest's files" is ticked; "Distribute new files" reads the category again; at most
  * [[RoundSourceSnapshot.MaxLines]] files.
  * Jobs run inline; committed, not rolled back, each example on rows of its own (its examples at once).
  */
class CommonsCategoryIntakeSpec extends ScopedDbSpec {

  private val Intake = "Category:Intake"
  private val InMay = Instant.parse("2026-05-10T12:00:00Z")
  private val InApril = Instant.parse("2026-04-10T12:00:00Z")

  /** Files 1-6 the contest's, 100-102 on Commons only; 102 small (0.8 Mpx), the others 6 Mpx. */
  private def image(i: Long)(implicit pages: ExamplePages): Image =
    Image(pages(i), pages.title(i), None, None, if (i == 102) 1000 else 3000, if (i == 102) 800 else 2000, None)

  /** The files Commons has, by the spec's numbers. */
  private val Known: Set[Long] = ((1L to 6L) ++ Seq(100L, 101L, 102L)).toSet

  /** Commons: files 1-6 and 100-102; the category's files as `members` has them now, by the spec's numbers (999 one
    * Commons has no file of, as a category page may still list), and its file count as `count` (else the members'
    * number). First uploads: 1 and 100 in May, 2 in April, 101 none answered.
    */
  private class Commons(implicit pages: ExamplePages) extends FakeCommonsSource(Known.toSeq.sorted.map(i =>
        FakeFile(image(i),
          firstUpload = (if (i == 1 || i == 100) Some(InMay) else if (i == 2) Some(InApril) else None)
            .map(at => CommonsSource.FirstUpload(Some(at), Some("Uploader")))))) {
    @volatile var members: Map[String, Seq[Long]] = Map.empty

    /** The page id of a member: the example's for a file Commons has, the number itself for one it hasn't. */
    def pageOf(i: Long): Long = if (Known(i)) pages(i) else i
    @volatile var count: Option[Long] = None

    /** Requests of the category listing, and the next ones to fail: counts, listings, the files' lookups. */
    val listings = new AtomicInteger()
    @volatile var failCounts = 0
    @volatile var failListings = 0
    @volatile var failLookups = 0
    override def listFileTitles(source: ImportSource, cursor: JsObject, limit: Int)
        : FileTitlePage = {
      listings.incrementAndGet()
      if (failListings > 0) { failListings -= 1; throw new TimeoutException("Commons timed out") }
      val ids = members.getOrElse(source.title, Nil)
      val from = (cursor \ "offset").asOpt[Int].getOrElse(0)
      FileTitlePage(
        ids.slice(from, from + limit).map(i => pageOf(i) -> (if (Known(i)) image(i).title else s"File:Gone $i.jpg")),
        Option.when(from + limit < ids.size)(Json.obj("offset" -> (from + limit))))
    }
    override def categoryFileCount(category: String): Option[Long] = {
      if (failCounts > 0) { failCounts -= 1; throw new RuntimeException("Commons API error") }
      count.orElse(Some(members.getOrElse(category, Nil).size.toLong))
    }
    override def filesByTitles(titles: Seq[String], info: Boolean, text: Boolean): Seq[Page] = {
      if (failLookups > 0) { failLookups -= 1; throw new RuntimeException("Commons API error") }
      super.filesByTitles(titles, info, text)
    }
  }

  private val Second = "Category:Second"

  /** An example's files ([[ExamplePages]]), its Commons and the services that read it. */
  private final class World {
    implicit val pages: ExamplePages = new ExamplePages
    val commons = new Commons

    /** The category filter's files, read from the same Commons; the categories it was asked for, in order. */
    private val filterReads = new ConcurrentLinkedQueue[String]()
    val distributeImages: DistributeImages = new DistributeImages(ImageJdbc) {
      override def categoryFileIds(category: Option[String]): Iterable[Long] = {
        category.foreach(filterReads.add)
        category.flatMap(commons.members.get).getOrElse(Nil).map(commons.pageOf)
      }
    }
    def filtered: Seq[String] = filterReads.toArray.toSeq.map(_.toString)

    val distribution: RoundDistributionHandler =
      TestRoundServices.handler(chunkRows = 3, commons = commons, distributeImages = distributeImages)
    val preview = new RoundSourcePreviewHandler(distribution)
    val scheduler: JobScheduler = TestRoundServices.inlineScheduler(distribution, preview)
    val previews = new SourcePreviewService(scheduler)
    def service = new RoundService(Round, scheduler, distribution, PoolTxRunner)
  }

  /** Files 1-6 in the contest's category, file 3 marked deleted on Commons, and two jurors. */
  private def setUp()(implicit w: World): (ContestJury, Seq[User]) = {
    import w.pages
    w.commons.members = Map(Intake -> Seq(1L, 2L, 3L, 100L, 101L, 102L, 999L))
    implicit val contest: ContestJury = newContest()
    val images = (1L to 6L).map(image)
    addContestFiles(contest.getId, images)
    sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id = ${pages(3)}".update()
    (contest, createUsers("jury", 1, 2).sortBy(_.getId))
  }

  /** A round of the category's files, 102 left out by size (1 Mpx). */
  private def categoryRound(contest: ContestJury, name: String = "C") =
    Round(None, 0, Some(name), contest.getId, active = true, category = Some(Intake), minMpx = Some(1))

  private def submit(round: Round, jurors: Seq[User], toContest: Boolean = false)(implicit w: World): Round =
    w.service.submit(round, jurors.map(_.getId), createdBy = Some(jurors.head.getId), review = true,
      explicitSource = Some(RoundSourceSnapshot.CommonsCategory),
      toContest = RoundService.ToContest(list = toContest)).round

  /** The round's files, by the spec's numbers (as the helpers below read them). */
  private def inRound(roundId: Long)(implicit pages: ExamplePages): Set[Long] =
    RoundImageJdbc.byRound(roundId).map(r => pages.index(r.pageId)).toSet

  /** The title of the spec's file `i`. */
  private def title(i: Long)(implicit pages: ExamplePages): String = pages.title(i)

  private def lines(sourceId: Long)(implicit pages: ExamplePages): Seq[(String, String, Option[Long])] =
    sql"SELECT submitted, outcome, page_id FROM round_source_input WHERE source_id = $sourceId ORDER BY line_number"
      .map(rs => (rs.string(1), rs.string(2), rs.longOpt(3).map(pages.index))).list()

  private def dispositions(sourceId: Long)(implicit pages: ExamplePages): Map[Long, String] =
    sql"SELECT page_id, disposition FROM round_source_file WHERE source_id = $sourceId"
      .map(rs => pages.index(rs.long(1)) -> rs.string(2)).list().toMap

  private def reasons(sourceId: Long)(implicit pages: ExamplePages): Map[Long, String] =
    sql"SELECT page_id, reason FROM round_source_file WHERE source_id = $sourceId AND reason IS NOT NULL"
      .map(rs => pages.index(rs.long(1)) -> rs.string(2)).list().toMap

  private def contestFiles(contest: ContestJury, ids: Seq[Long])(implicit pages: ExamplePages): Set[Long] = {
    val category = contestDao.findById(contest.getId).get.categoryId.get
    linkedIn(category, pages(ids)).map(pages.index)
  }

  /** The round's change log entries of what its searches added to the contest's files (path `to_contest`), in order;
    * read among the entries of its round only: other examples' entries stay (testing practices §2.1a), some without a
    * detail.
    */
  private def toContestAdded(r: Long): Seq[Long] =
    sql"SELECT detail FROM contest_change WHERE JSON_EXTRACT(detail, '$$.round') = $r ORDER BY id".map(_.string(1)).list()
      .map(Json.parse)
      .filter(d => (d \ "round").asOpt[Long].contains(r) && (d \ "path").asOpt[String].contains("to_contest"))
      .flatMap(d => (d \ "changed" \ "toContestAdded" \ "to").asOpt[Long])

  private def fills(r: Long): Seq[Job] =
    sql"SELECT id FROM job WHERE kind = ${RoundDistributionHandler.Kind} AND subject_id = $r ORDER BY id DESC"
      .map(_.long(1)).list().flatMap(JobJdbc.findById(_)).filterNot(RoundDistributionHandler.distributeMode)

  "a Commons category source" should {

    "take the category's files from Commons, outside the contest too, by the list's lookup and the round's rules" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      val round = submit(categoryRound(contest), jurors)
      val sourceId = DistributionSource.currentList(round.getId).get
      val summary = RoundSourceSnapshot.summaries(Seq(round.getId))(round.getId)
      (fills(round.getId).head.status === JobStatus.Done) and
        (DistributionSource.currentSource(round.getId).map(_._2) must beSome(RoundSourceSnapshot.CommonsCategory)) and
        // its files listed in Commons' order as the version's lines, each looked up
        (lines(sourceId) === Seq((title(1), "found", Some(1L)), (title(2), "found", Some(2L)),
          (title(3), "found", Some(3L)), (title(100), "found", Some(100L)),
          (title(101), "found", Some(101L)), (title(102), "found", Some(102L)),
          ("File:Gone 999.jpg", "missing", None))) and
        (dispositions(sourceId) === Map(1L -> "eligible", 2L -> "eligible", 3L -> "deleted", 100L -> "eligible",
          101L -> "eligible", 102L -> "ineligible")) and
        // why the small one is not eligible (V124), the only reason recorded
        (reasons(sourceId) === Map(102L -> "mpx")) and
        // never the contest's other files (4-6), never a deleted or small one
        (inRound(round.getId) === Set(1L, 2L, 100L, 101L)) and
        (summary.mode must beSome(RoundSourceSnapshot.CommonsCategory)) and (summary.eligible === 4) and
        (summary.ineligible === 2) and (summary.notFound === 1) and (summary.pending === 0) and
        // unticked: the outside files stay the round's only
        (contestFiles(contest, Seq(100L, 101L)) must beEmpty) and
        // count and fill agree: nothing more to take from the version
        (distribution.countNew(round.getId) === 0L)
    }

    "link the files it takes from outside the contest into the contest's files when ticked" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      val round = submit(categoryRound(contest), jurors, toContest = true)
      val job = fills(round.getId).head
      // the round's stored setting (V123), which the fill reads: its job's params carry nothing
      (inRound(round.getId) === Set(1L, 2L, 100L, 101L)) and
        (Round.findById(round.getId).map(_.alsoToContest) must beSome(true)) and
        (job.params \ RoundDistributionHandler.ListToContestParam).asOpt[Boolean].must(beNone) and
        (contestFiles(contest, Seq(100L, 101L, 102L)) === Set(100L, 101L))
    }

    "apply the round's upload-date rule as to a list: early, unknown and in-window files" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      val may =
        UploadWindow.of(UploadWindow.Custom, LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31),
          ZoneId.of("Europe/Kyiv"))
      val round = submit(categoryRound(contest).copy(uploadWindow = Some(may)), jurors)
      val sourceId = DistributionSource.currentList(round.getId).get
      val summary = RoundSourceSnapshot.summaries(Seq(round.getId))(round.getId)
      (dispositions(sourceId) === Map(1L -> "eligible", 2L -> "early", 3L -> "deleted", 100L -> "eligible",
        101L -> "unknown", 102L -> "ineligible")) and
        (inRound(round.getId) === Set(1L, 100L)) and (summary.early === 1) and (summary.unknown === 1)
    }

    "read the category again on Distribute new files, as a new version, adding only its new files" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      val round = submit(categoryRound(contest), jurors)
      val first = DistributionSource.currentList(round.getId).get
      // a file added to the category on Commons since (a contest file), and one left it (2: stays in the round)
      commons.members = Map(Intake -> Seq(1L, 3L, 4L, 100L, 101L, 102L, 999L))
      val counted = distribution.countNew(round.getId)
      service.distributeNewFiles(round.getId, createdBy = Some(jurors.head.getId))
      val second = DistributionSource.currentList(round.getId).get
      (counted === 0L) and (second must be_>(first)) and
        (dispositions(second).get(4L) must beSome("eligible")) and (dispositions(second).get(2L) must beNone) and
        (inRound(round.getId) === Set(1L, 2L, 4L, 100L, 101L)) and (fills(round.getId).head.status === JobStatus.Done)
    }

    "be refused by its fill when the category has no file, or more than the limit, writing no line" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      commons.members = Map(Intake -> Nil)
      val empty = submit(categoryRound(contest, "Empty"), jurors)
      val emptyJob = fills(empty.getId).head
      // Commons counts more files than a version takes: not listed at all
      commons.members = Map(Intake -> Seq(1L))
      commons.count = Some(RoundSourceSnapshot.MaxLines + 1L)
      val counted = submit(categoryRound(contest, "Counted"), jurors)
      val countedJob = fills(counted.getId).head
      // a count under it, but more files listed (the category grew): the listing stops past the limit
      commons.count = Some(1L)
      commons.members = Map(Intake -> (1L to RoundSourceSnapshot.MaxLines + 1L))
      val listed = submit(categoryRound(contest, "Listed"), jurors)
      val listedJob = fills(listed.getId).head
      def noLines(r: Round) = lines(DistributionSource.currentList(r.getId).get) must beEmpty
      (emptyJob.status === JobStatus.Failed) and
        (emptyJob.failure.map(_.key) must beSome(RoundDistributionHandler.CategoryEmptyKey)) and
        (countedJob.status === JobStatus.Failed) and
        (countedJob.failure.map(_.key) must beSome(RoundDistributionHandler.CategoryTooLargeKey)) and
        (listedJob.status === JobStatus.Failed) and
        (listedJob.failure.map(_.key) must beSome(RoundDistributionHandler.CategoryTooLargeKey)) and
        noLines(empty) and noLines(counted) and noLines(listed) and
        (inRound(empty.getId) ++ inRound(counted.getId) ++ inRound(listed.getId) must beEmpty)
    }

    "be refused without a category the round takes files from, and name one typed without its namespace" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      val plain = submit(categoryRound(contest).copy(category = Some("Intake")), jurors)
      (submit(categoryRound(contest).copy(category = None), jurors) must throwA[RoundService.SourceRefused]) and
        (submit(categoryRound(contest).copy(category = Some(Intake), categoryClause = Some("exclude")), jurors)
          must throwA[RoundService.SourceRefused]) and
        (roundDao.findById(plain.getId).flatMap(_.category) must beSome(Intake)) and
        (inRound(plain.getId) === Set(1L, 2L, 100L, 101L))
    }

    "be refused by its file count before anything lists a category, the filter's second one included" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      commons.members = Map(Intake -> Seq(1L, 100L), Second -> Seq(1L))
      commons.count = Some(RoundSourceSnapshot.MaxLines + 1L)
      val round =
        submit(categoryRound(contest).copy(excludeCategory = Some(Second), categoryClause = Some("and")), jurors)
      val job = fills(round.getId).head
      (job.status === JobStatus.Failed) and
        (job.failure.map(_.key) must beSome(RoundDistributionHandler.CategoryTooLargeKey)) and
        // neither the category listed nor the filter's categories read
        (commons.listings.get === 0) and (filtered must beEmpty) and
        (lines(DistributionSource.currentList(round.getId).get) must beEmpty)
    }

    "filter by \"in both\" with its second category alone, never reading the first one whole" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      commons.members = Map(Intake -> Seq(1L, 2L, 100L, 101L), Second -> Seq(1L, 100L, 5L))
      val both =
        submit(categoryRound(contest, "Both").copy(excludeCategory = Some(Second), categoryClause = Some("and")), jurors)
      val minus =
        submit(categoryRound(contest, "Minus").copy(excludeCategory = Some(Second), categoryClause = Some("minus")),
          jurors)
      (inRound(both.getId) === Set(1L, 100L)) and (inRound(minus.getId) === Set(2L, 101L)) and
        (filtered.toSet === Set(Second))
    }

    "take a file of both categories once with \"either category\", reading neither as a filter" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      commons.members = Map(Intake -> Seq(1L, 100L), Second -> Seq(100L, 2L, 101L))
      val round =
        submit(categoryRound(contest).copy(excludeCategory = Some(Second), categoryClause = Some("or")), jurors)
      val sourceId = DistributionSource.currentList(round.getId).get
      (lines(sourceId).map(_._3) === Seq(Some(1L), Some(100L), Some(2L), Some(101L))) and
        (inRound(round.getId) === Set(1L, 2L, 100L, 101L)) and (filtered must beEmpty)
    }

    "fail with its key, no exception text, while Commons fails to count or list it, and list it again on Retry" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      commons.failCounts = 1
      val (round, logged) = LogCapture.onThread(classOf[RoundDistributionHandler].getName)(
        submit(categoryRound(contest), jurors))
      val counting = fills(round.getId).head
      val reference = counting.failure.flatMap(_.reference)
      // the reference the job's message shows is the one logged with the exception
      val loggedRefs = logged(classOf[RoundDistributionHandler].getName).filter(_.startsWith("commons_category_unread"))
      commons.failListings = 1
      val listing = scheduler.retry(counting.id).map(_ => JobJdbc.findById(counting.id).get)
      val listed = scheduler.retry(counting.id).map(_ => JobJdbc.findById(counting.id).get)
      // the key, the category and a logged reference (review G3), never the exception's text
      def unavailable(j: Job) = (j.status === JobStatus.Failed) and
        (j.failure.map(_.key) must beSome(RoundDistributionHandler.CategoryUnavailableKey)) and
        (j.failure.map(_.args) must beSome(Seq(Intake))) and (j.failure.flatMap(_.reference) must beSome)
      unavailable(counting) and (reference must beSome) and
        (loggedRefs === Seq(s"commons_category_unread roundId=${round.getId} " +
          s"sourceId=${DistributionSource.currentList(round.getId).get} ref=${reference.get}")) and
        (listing must beRight) and unavailable(listing.toOption.get) and
        (listed.map(_.status) must beRight(JobStatus.Done)) and
        (inRound(round.getId) === Set(1L, 2L, 100L, 101L)) and (commons.listings.get === 2)
    }

    "be refused by its own key for a name that is no title, before asking Commons" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      val round = submit(categoryRound(contest).copy(category = Some("Category:Bad[name]")), jurors)
      val job = fills(round.getId).head
      (job.failure.map(_.key) must beSome(RoundDistributionHandler.CategoryInvalidKey)) and
        (job.failure.map(_.args) must beSome(Seq("Category:Bad[name]"))) and (commons.listings.get === 0)
    }

    "say in its summary how its reading stands, never 0 files: failed, under way, not read, cancelled (F51, G3)" in {
      import RoundSourceSnapshot.Reading
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      commons.members = Map(Intake -> Nil)
      val failed = submit(categoryRound(contest, "Empty"), jurors)
      val fill = fills(failed.getId).head
      def summary = RoundSourceSnapshot.summaries(Seq(failed.getId))(failed.getId)
      val failure = summary
      // its fill queued or running again (a Retry): under way; cancelled: not read
      def setStatus(status: String) =
        sql"UPDATE job SET status = $status WHERE id = ${fill.id}".update()
      setStatus(JobStatus.Running)
      val underway = summary
      setStatus(JobStatus.Cancelled)
      val cancelled = summary
      // a version saved with no fill of it at all: not read (not "being read")
      val other = submit(categoryRound(contest, "Other"), jurors)
      DB.localTx { implicit s =>
        RoundWrites.lock(Seq(other.getId))
        RoundSourceSnapshot.write(other.getId, contest.getId, jurors.head.getId, RoundSourceSnapshot.CommonsCategory,
          None)
      }
      val noJob = RoundSourceSnapshot.summaries(Seq(other.getId))(other.getId)
      (failure.reading must beSome(Reading.Failed(
        JobError(RoundDistributionHandler.CategoryEmptyKey, Seq(Intake, "1")), fill.id))) and
        (failure.shownId must beNone) and (failure.eligible === 0) and
        (underway.reading === Some(Reading.Underway: Reading)) and
        (cancelled.reading === Some(Reading.NotRead: Reading)) and
        (noJob.reading === Some(Reading.NotRead: Reading))
    }

    "keep showing the last version read, and keep it past retain's limit, while a newer reading fails (decided 2026-11-30)" in {
      import RoundSourceSnapshot.Reading
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      val round = submit(categoryRound(contest), jurors)
      val read = DistributionSource.currentList(round.getId).get
      val before = RoundSourceSnapshot.summaries(Seq(round.getId))(round.getId)
      // a newer reading fails: the category empty on Commons now
      commons.members = Map(Intake -> Nil)
      service.distributeNewFiles(round.getId, createdBy = Some(jurors.head.getId))
      val newest = DistributionSource.currentList(round.getId).get
      val after = RoundSourceSnapshot.summaries(Seq(round.getId))(round.getId)
      // more readings than retain keeps versions, none read (each failed one cancelled, then the category read again):
      // the last one read is kept
      (1 to RoundSourceSnapshot.KeptVersions + 1).foreach { _ =>
        val failed = fills(round.getId).head
        sql"UPDATE job SET status = ${JobStatus.Cancelled} WHERE id = ${failed.id}".update()
        service.distributeNewFiles(round.getId, createdBy = Some(jurors.head.getId))
      }
      val kept =
        sql"SELECT COUNT(*) FROM round_source WHERE id = $read".map(_.int(1)).single().get
      (newest must be_>(read)) and (after.id must beSome(newest)) and (after.shownId must beSome(read)) and
        (after.eligible === before.eligible) and (after.notFound === before.notFound) and
        (after.reading.collect { case Reading.Failed(e, _) => e.key } must beSome(
          RoundDistributionHandler.CategoryEmptyKey)) and
        (kept === 1) and (inRound(round.getId) === Set(1L, 2L, 100L, 101L))
    }

    "fill on Retry after an empty category's refusal, once the category has files" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      commons.members = Map(Intake -> Nil)
      val round = submit(categoryRound(contest), jurors)
      val empty = fills(round.getId).head
      commons.members = Map(Intake -> Seq(1L, 100L))
      val retried = scheduler.retry(empty.id).map(_ => JobJdbc.findById(empty.id).get)
      (empty.failure.map(_.key) must beSome(RoundDistributionHandler.CategoryEmptyKey)) and
        (retried.map(_.status) must beRight(JobStatus.Done)) and (inRound(round.getId) === Set(1L, 100L))
    }

    "link the round's files one bounded chunk a step, logging once with the total (review of #275)" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      val small =
        TestRoundServices.handler(chunkRows = 3, commons = commons, distributeImages = distributeImages, linkChunk = 1)
      val chunked =
        new RoundService(Round, TestRoundServices.inlineScheduler(small, new RoundSourcePreviewHandler(small)), small,
          PoolTxRunner)
      val round = chunked.submit(categoryRound(contest), jurors.map(_.getId), createdBy = Some(jurors.head.getId),
        review = true,
        explicitSource = Some(RoundSourceSnapshot.CommonsCategory),
        toContest = RoundService.ToContest(list = true)).round
      (fills(round.getId).head.status === JobStatus.Done) and
        (contestFiles(contest, Seq(100L, 101L)) === Set(100L, 101L)) and
        (toContestAdded(round.getId) === Seq(2L))
    }

    "log on failure what its committed link chunks added and no entry logged yet, once (CodeRabbit on #275)" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      commons.members = Map(Intake -> Seq(1L, 100L))
      val round = submit(categoryRound(contest), jurors, toContest = true)
      // as a job that failed after a committed `link` chunk: its files linked, no entry written yet
      sql"DELETE FROM contest_change WHERE detail LIKE '%to_contest%' AND JSON_EXTRACT(detail, '$$.round') = ${round.getId}"
        .update()
      sql"""UPDATE job SET state = JSON_SET(state, '$$.passes.toContestLogged', 0) WHERE id = ${fills(round.getId).head.id}""".update()
      val job = fills(round.getId).head
      val state = DB.localTx(implicit s => distribution.onFailed(job, new StepContext(s)))
      val again =
        DB.localTx(implicit s => distribution.onFailed(job.copy(state = state), new StepContext(s)))
      (toContestAdded(round.getId) === Seq(1L)) and
        ((state \ "passes" \ "toContestLogged").asOpt[Long] must beSome(1L)) and
        ((again \ "passes" \ "toContestLogged").asOpt[Long] must beSome(1L))
    }

    "take a link chunk below 1 as 1, never a step that links nothing and loops (review of #275)" in {
      (TestRoundServices.handler(linkChunk = 0).linkChunk === 1) and
        (TestRoundServices.handler(linkChunk = -5).linkChunk === 1) and
        (TestRoundServices.handler().linkChunk === RoundDistributionHandler.DefaultLinkChunk)
    }

    "log only what a Retry after a failed verify adds, never the same files again (review of #275)" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      val round = submit(categoryRound(contest), jurors, toContest = true)
      val job = fills(round.getId).head
      val logged = toContestAdded(round.getId)
      // its final check failed, as a count mismatch leaves it: its Retry goes over the round again, `link` included
      sql"""UPDATE job SET status = 'failed', error = '{"key": "job.error.count.mismatch", "args": []}',
                state = JSON_SET(state, '$$.verifyFailed', JSON_EXTRACT('true', '$$'), '$$.phase', 'verify')
              WHERE id = ${job.id}""".update()
      val retried = scheduler.retry(job.id)
      (logged === Seq(2L)) and (retried must beRight) and
        (JobJdbc.findById(job.id).map(_.status) must beSome(JobStatus.Done)) and
        (toContestAdded(round.getId) === Seq(2L)) and (contestFiles(contest, Seq(100L, 101L)) === Set(100L, 101L))
    }

    "keep \"Also add these files to the contest's files\" when Distribute new files reads the category again" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      commons.members = Map(Intake -> Seq(1L, 2L, 100L))
      val ticked = submit(categoryRound(contest, "Ticked"), jurors, toContest = true)
      val unticked = submit(categoryRound(contest, "Unticked"), jurors)
      // a file outside the contest added to the category on Commons since
      commons.members = Map(Intake -> Seq(1L, 2L, 100L, 101L))
      service.distributeNewFiles(unticked.getId, createdBy = Some(jurors.head.getId))
      val uncheckedLinks = contestFiles(contest, Seq(101L))
      service.distributeNewFiles(ticked.getId, createdBy = Some(jurors.head.getId))
      def toContest(r: Round) = Round.findById(r.getId).map(_.alsoToContest)
      (uncheckedLinks must beEmpty) and (toContest(unticked) must beSome(false)) and
        (inRound(ticked.getId) === Set(1L, 2L, 100L, 101L)) and (toContest(ticked) must beSome(true)) and
        (contestFiles(contest, Seq(100L, 101L)) === Set(100L, 101L))
    }
  }

  "a source preview of a Commons category on a distributed round" should {

    "list and look the category up in its proposed version, adding what a re-apply on a twin round in review takes, " +
      "the round untouched" in {
        implicit val w: World = new World
        import w._
        val (contest, jurors) = setUp()
        val a =
          service.createNewRound(Round(None, 0, Some("A"), contest.getId, active = true), jurors.map(_.getId)).getId
        val b = service.submit(Round(None, 0, Some("B"), contest.getId, active = true), jurors.map(_.getId),
          review = true).round.getId
        val before = (inRound(a), DistributionSource.currentSource(a))
        val stored = roundDao.findById(a).get
        val proposed = RoundService.withFilters(stored, categoryRound(contest).copy(id = stored.id))
          .withFixedCategories.withCanonicalCategoryRule
        val job = previews.start(proposed, RoundSourceSnapshot.CommonsCategory, Some(jurors.head.getId), None) match {
          case SourcePreviewService.Started(j) => JobJdbc.findById(j.id).get
          case other                           => throw new IllegalStateException(s"not started: $other")
        }
        val st = SourcePreview.stateOf(job)
        val version = RoundSourceSnapshot.proposedOf(job.id).get
        // the oracle: the same source re-applied on round B, in review
        service.reapplyFilters(
          RoundService.withFilters(roundDao.findById(b).get, categoryRound(contest).copy(id = Some(b))),
          Some(jurors.head.getId), explicitSource = Some(RoundSourceSnapshot.CommonsCategory))
        val unchanged = before._1 -- st.diff.ids(SourcePreview.Category.Unvoted).map(pages.index).toSet
        (job.status === JobStatus.Done) and (lines(version).size === 7) and
          (dispositions(version).filter(_._2 == "eligible").keySet === Set(1L, 2L, 100L, 101L)) and
          (st.diff.ids(SourcePreview.Category.Added).map(pages.index).toSet === Set(100L, 101L)) and
          (unchanged ++ st.diff.ids(SourcePreview.Category.Added).map(pages.index) === inRound(b)) and
          ((inRound(a), DistributionSource.currentSource(a)) === before)
      }

    "read the new categories as a new version when a re-apply posts no source and changes them (review of #263)" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      val other = "Category:Other"
      commons.members = Map(Intake -> Seq(1L, 2L, 100L), other -> Seq(4L, 5L))
      val round = submit(categoryRound(contest), jurors)
      val before = DistributionSource.currentList(round.getId).get
      val stored = roundDao.findById(round.getId).get
      // the round form without the source choice (no mode posted), another category: read as a new version
      service.reapplyFilters(stored.copy(category = Some(other)), Some(jurors.head.getId), explicitSource = None)
      val after = DistributionSource.currentList(round.getId).get
      // the same categories re-applied with no source: the version kept
      service.reapplyFilters(roundDao.findById(round.getId).get.copy(minMpx = None), Some(jurors.head.getId),
        explicitSource = None)
      (after must be_>(before)) and (DistributionSource.currentSource(round.getId).map(_._2) must
        beSome(RoundSourceSnapshot.CommonsCategory)) and
        (lines(after).flatMap(_._3) === Seq(4L, 5L)) and (DistributionSource.currentList(round.getId) must beSome(after))
    }

    "show no earlier reading after a re-apply to another category whose reading fails (review of #263)" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      val other = "Category:Other"
      commons.members = Map(Intake -> Seq(1L, 2L, 100L), other -> Nil)
      val round = submit(categoryRound(contest), jurors)
      val stored = roundDao.findById(round.getId).get
      service.reapplyFilters(stored.copy(category = Some(other)), Some(jurors.head.getId),
        explicitSource = Some(RoundSourceSnapshot.CommonsCategory))
      val summary = RoundSourceSnapshot.summaries(Seq(round.getId))(round.getId)
      (summary.unread must beTrue) and (summary.shownId must beNone) and (summary.eligible === 0) and
        (summary.reading.collect { case RoundSourceSnapshot.Reading.Failed(e, _) => e.key } must
          beSome(RoundDistributionHandler.CategoryEmptyKey))
    }

    "read normally once a Retry succeeds: no reading state, its counts (review of G3)" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      commons.members = Map(Intake -> Nil)
      val round = submit(categoryRound(contest), jurors)
      val failed = fills(round.getId).head
      commons.members = Map(Intake -> Seq(1L, 2L, 100L))
      scheduler.retry(failed.id) must beRight
      val summary = RoundSourceSnapshot.summaries(Seq(round.getId))(round.getId)
      (summary.reading must beNone) and (summary.shownId must beNone) and (summary.eligible === 3) and
        (inRound(round.getId) === Set(1L, 2L, 100L))
    }

    "not show a reading from before a change to another source, nor keep it past retain (review of G3)" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      val round = submit(categoryRound(contest), jurors)
      val c1 = DistributionSource.currentList(round.getId).get
      // a file list since, then the category again, not read
      DB.localTx { implicit s =>
        RoundWrites.lock(Seq(round.getId))
        RoundSourceSnapshot.write(round.getId, contest.getId, jurors.head.getId, "list", Some(title(1)))
        RoundSourceSnapshot.write(round.getId, contest.getId, jurors.head.getId, RoundSourceSnapshot.CommonsCategory,
          None)
        RoundSourceSnapshot.write(round.getId, contest.getId, jurors.head.getId, RoundSourceSnapshot.CommonsCategory,
          None)
      }
      val summary = RoundSourceSnapshot.summaries(Seq(round.getId))(round.getId)
      val kept =
        sql"SELECT COUNT(*) FROM round_source WHERE id = $c1".map(_.int(1)).single().get
      (RoundSourceSnapshot.lastRead(round.getId) must beNone) and
        (summary.shownId must beNone) and (summary.unread must beTrue) and (summary.eligible === 0) and (kept === 0)
    }

    "take a category whose name is about 250 bytes, counted without its prefix as the form counts it (review of G3)" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      val long = "Category:" + "x" * 250
      commons.members = Map(long -> Seq(1L, 100L))
      val round = submit(categoryRound(contest).copy(category = Some(long)), jurors)
      (fills(round.getId).head.status === JobStatus.Done) and (inRound(round.getId) === Set(1L, 100L)) and
        (WikiTitle.isLegal(long) must beFalse) and
        (WikiTitle.isLegalCategory(long) must beTrue)
    }

    "give a proposed version's reading state from its own preview job, not a fill (review of G3)" in {
      import RoundSourceSnapshot.Reading
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      val a = service.createNewRound(Round(None, 0, Some("A"), contest.getId, active = true), jurors.map(_.getId)).getId
      val stored = roundDao.findById(a).get
      val proposed = RoundService.withFilters(stored, categoryRound(contest).copy(id = stored.id))
        .withFixedCategories.withCanonicalCategoryRule
      commons.members = Map(Intake -> Nil)
      val job = previews.start(proposed, RoundSourceSnapshot.CommonsCategory, Some(jurors.head.getId), None) match {
        case SourcePreviewService.Started(j) => JobJdbc.findById(j.id).get
        case other                           => throw new IllegalStateException(s"not started: $other")
      }
      val version = RoundSourceSnapshot.proposedOf(job.id).get
      (job.status === JobStatus.Failed) and
        (RoundSourceSnapshot.summaryOf(version).flatMap(_.reading) must beSome(Reading.Failed(
          JobError(RoundDistributionHandler.CategoryEmptyKey, Seq(Intake, "1")), job.id)))
    }

    "list the category again on Retry, its earlier listing's lines deleted" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      val a = service.createNewRound(Round(None, 0, Some("A"), contest.getId, active = true), jurors.map(_.getId)).getId
      val stored = roundDao.findById(a).get
      val proposed = RoundService.withFilters(stored, categoryRound(contest).copy(id = stored.id))
        .withFixedCategories.withCanonicalCategoryRule
      // listed and written as the version's lines; then its lookup fails
      commons.failLookups = 1
      val failed = previews.start(proposed, RoundSourceSnapshot.CommonsCategory, Some(jurors.head.getId), None) match {
        case SourcePreviewService.Started(j) => JobJdbc.findById(j.id).get
        case other                           => throw new IllegalStateException(s"not started: $other")
      }
      val version = RoundSourceSnapshot.proposedOf(failed.id).get
      val listedFirst = lines(version).size
      commons.members = Map(Intake -> Seq(1L, 2L, 100L))
      val retried = scheduler.retry(failed.id).map(_ => JobJdbc.findById(failed.id).get)
      (failed.status === JobStatus.Failed) and (listedFirst === 7) and
        (retried.map(_.status) must beRight(JobStatus.Done)) and
        (lines(version) === Seq((title(1), "found", Some(1L)), (title(2), "found", Some(2L)),
          (title(100), "found", Some(100L)))) and
        (SourcePreview.stateOf(retried.toOption.get).diff.ids(SourcePreview.Category.Added).map(
          pages.index).toSet === Set(100L))
    }
  }

  /** Of `pageIds`, those in the category `categoryId` (its `category_members`): read here, as #258's specs do. */
  private def linkedIn(categoryId: Long, pageIds: Seq[Long])(implicit s: DBSession): Set[Long] =
    if (pageIds.isEmpty) Set.empty
    else sql"SELECT page_id FROM category_members WHERE category_id = $categoryId AND page_id IN ($pageIds)"
      .map(_.long(1)).list().toSet
}
