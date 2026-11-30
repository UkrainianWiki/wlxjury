package services.distribution

import db.scalikejdbc._
import org.intracer.wmua.cmd.DistributeImages
import org.intracer.wmua.{ContestJury, Image, UploadWindow}
import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAll, BeforeEach}
import scalikejdbc._
import services.imports.{CommonsSource, FakeCommonsSource, FakeFile, FileTitlePage, ImportSource}
import services.jobs.{Job, JobJdbc, JobStatus}
import services.{RoundService, TestRoundServices}

/** A round's source taken directly from a Commons category (R6b, V122; docs/plans/2026-11-28-round-editing-parity.md,
  * decision 1 "Category intake" and the maintainer's decision of 2026-11-30): the fill lists the category's files on
  * Commons as the version's lines and looks them up with the list's resolve; the same evaluator decides each file
  * (filters, marked deleted, the upload-date rule); a file outside the contest stays the round's unless "Also add
  * these files to the contest's files" is ticked; "Distribute new files" reads the category again; at most
  * [[RoundSourceSnapshot.MaxLines]] files. Jobs run inline; truncation, not AutoRollback.
  */
class CommonsCategoryIntakeSpec extends Specification with TestDb with BeforeAll with BeforeEach {

  sequential

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()

  private val Intake = "Category:Intake"
  private val InMay = java.time.Instant.parse("2026-05-10T12:00:00Z")
  private val InApril = java.time.Instant.parse("2026-04-10T12:00:00Z")

  /** Files 1-6 the contest's, 100-102 on Commons only; 102 small (0.8 Mpx), the others 6 Mpx. */
  private def image(i: Long): Image =
    Image(i, s"File:Image$i.jpg", None, None, if (i == 102) 1000 else 3000, if (i == 102) 800 else 2000, None)

  /** Commons: files 1-6 and 100-102; the category's files as `members` has them now (999 one Commons has no file of,
    * as a category page may still list), and its file count as `count` (else the members' number). First uploads: 1
    * and 100 in May, 2 in April, 101 none answered.
    */
  private class Commons extends FakeCommonsSource(((1L to 6L) ++ Seq(100L, 101L, 102L)).map(i => FakeFile(image(i),
      firstUpload = (if (i == 1 || i == 100) Some(InMay) else if (i == 2) Some(InApril) else None)
        .map(at => CommonsSource.FirstUpload(Some(at), Some("Uploader")))))) {
    @volatile var members: Map[String, Seq[Long]] = Map.empty
    @volatile var count: Option[Long] = None
    override def listFileTitles(source: ImportSource, cursor: play.api.libs.json.JsObject, limit: Int): FileTitlePage = {
      val ids = members.getOrElse(source.title, Nil)
      val from = (cursor \ "offset").asOpt[Int].getOrElse(0)
      val known = ((1L to 6L) ++ Seq(100L, 101L, 102L)).toSet
      FileTitlePage(ids.slice(from, from + limit).map(id => id -> (if (known(id)) image(id).title else s"File:Gone $id.jpg")),
        Option.when(from + limit < ids.size)(play.api.libs.json.Json.obj("offset" -> (from + limit))))
    }
    override def categoryFileCount(category: String): Option[Long] =
      count.orElse(Some(members.getOrElse(category, Nil).size.toLong))
  }

  private val commons = new Commons

  /** The category filter's files, read from the same Commons. */
  private val distributeImages = new DistributeImages(ImageJdbc) {
    override def categoryFileIds(category: Option[String]): Iterable[Long] =
      category.flatMap(commons.members.get).getOrElse(Nil)
  }

  private val distribution = TestRoundServices.handler(chunkRows = 3, commons = commons, distributeImages = distributeImages)
  private val preview = new RoundSourcePreviewHandler(distribution)
  private val scheduler = TestRoundServices.inlineScheduler(distribution, preview)
  private val previews = new SourcePreviewService(scheduler)
  private def service = new RoundService(Round, scheduler, distribution)

  /** Files 1-6 in the contest's category, file 3 marked deleted on Commons, and two jurors. */
  private def setUp(): (ContestJury, Seq[User]) = {
    commons.members = Map(Intake -> Seq(1L, 2L, 3L, 100L, 101L, 102L, 999L))
    commons.count = None
    implicit val contest: ContestJury = createContests(10).head
    val images = (1L to 6L).map(image)
    imageDao.batchInsert(images)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, images)
    DB.autoCommit(implicit s => sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id = 3".update())
    (contest, createUsers("jury", 1, 2).sortBy(_.getId))
  }

  /** A round of the category's files, 102 left out by size (1 Mpx). */
  private def categoryRound(contest: ContestJury, name: String = "C") =
    Round(None, 0, Some(name), contest.getId, active = true, category = Some(Intake), minMpx = Some(1))

  private def submit(round: Round, jurors: Seq[User], toContest: Boolean = false): Round =
    service.submit(round, jurors.map(_.getId), createdBy = Some(jurors.head.getId), review = true,
      explicitSource = Some(RoundSourceSnapshot.CommonsCategory),
      toContest = RoundService.ToContest(list = toContest)).round

  private def inRound(roundId: Long): Set[Long] = RoundImageJdbc.byRound(roundId).map(_.pageId).toSet

  private def lines(sourceId: Long): Seq[(String, String, Option[Long])] = DB.readOnly(implicit s =>
    sql"SELECT submitted, outcome, page_id FROM round_source_input WHERE source_id = $sourceId ORDER BY line_number"
      .map(rs => (rs.string(1), rs.string(2), rs.longOpt(3))).list())

  private def dispositions(sourceId: Long): Map[Long, String] = DB.readOnly(implicit s =>
    sql"SELECT page_id, disposition FROM round_source_file WHERE source_id = $sourceId"
      .map(rs => rs.long(1) -> rs.string(2)).list().toMap)

  private def contestFiles(contest: ContestJury, ids: Seq[Long]): Set[Long] = {
    val category = contestDao.findById(contest.getId).get.categoryId.get
    DB.readOnly(implicit s => ImageJdbc.linkedIn(category, ids))
  }

  private def fills(r: Long): Seq[Job] = DB.readOnly(implicit s =>
    sql"SELECT id FROM job WHERE kind = ${RoundDistributionHandler.Kind} AND subject_id = $r ORDER BY id DESC"
      .map(_.long(1)).list()).flatMap(JobJdbc.findById(_)).filterNot(RoundDistributionHandler.distributeMode)

  "a Commons category source" should {

    "take the category's files from Commons, outside the contest too, by the list's lookup and the round's rules" in {
      val (contest, jurors) = setUp()
      val round = submit(categoryRound(contest), jurors)
      val sourceId = DistributionSource.currentList(round.getId).get
      val summary = RoundSourceSnapshot.summaries(Seq(round.getId))(round.getId)
      (fills(round.getId).head.status === JobStatus.Done) and
        (DistributionSource.currentSource(round.getId).map(_._2) must beSome(RoundSourceSnapshot.CommonsCategory)) and
        // its files listed in Commons' order as the version's lines, each looked up
        (lines(sourceId) === Seq(("File:Image1.jpg", "found", Some(1L)), ("File:Image2.jpg", "found", Some(2L)),
          ("File:Image3.jpg", "found", Some(3L)), ("File:Image100.jpg", "found", Some(100L)),
          ("File:Image101.jpg", "found", Some(101L)), ("File:Image102.jpg", "found", Some(102L)),
          ("File:Gone 999.jpg", "missing", None))) and
        (dispositions(sourceId) === Map(1L -> "eligible", 2L -> "eligible", 3L -> "deleted", 100L -> "eligible",
          101L -> "eligible", 102L -> "ineligible")) and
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
      val (contest, jurors) = setUp()
      val round = submit(categoryRound(contest), jurors, toContest = true)
      val job = fills(round.getId).head
      (inRound(round.getId) === Set(1L, 2L, 100L, 101L)) and
        (job.params \ RoundDistributionHandler.ListToContestParam).asOpt[Boolean].must(beSome(true)) and
        (contestFiles(contest, Seq(100L, 101L, 102L)) === Set(100L, 101L))
    }

    "apply the round's upload-date rule as to a list: early, unknown and in-window files" in {
      val (contest, jurors) = setUp()
      val may = UploadWindow.of(UploadWindow.Custom, java.time.LocalDate.of(2026, 5, 1), java.time.LocalDate.of(2026, 5, 31),
        java.time.ZoneId.of("Europe/Kyiv"))
      val round = submit(categoryRound(contest).copy(uploadWindow = Some(may)), jurors)
      val sourceId = DistributionSource.currentList(round.getId).get
      val summary = RoundSourceSnapshot.summaries(Seq(round.getId))(round.getId)
      (dispositions(sourceId) === Map(1L -> "eligible", 2L -> "early", 3L -> "deleted", 100L -> "eligible",
        101L -> "unknown", 102L -> "ineligible")) and
        (inRound(round.getId) === Set(1L, 100L)) and (summary.early === 1) and (summary.unknown === 1)
    }

    "read the category again on Distribute new files, as a new version, adding only its new files" in {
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
      val (contest, jurors) = setUp()
      val plain = submit(categoryRound(contest).copy(category = Some("Intake")), jurors)
      (submit(categoryRound(contest).copy(category = None), jurors) must throwA[RoundService.SourceRefused]) and
        (submit(categoryRound(contest).copy(category = Some(Intake), categoryClause = Some("exclude")), jurors)
          must throwA[RoundService.SourceRefused]) and
        (roundDao.findById(plain.getId).flatMap(_.category) must beSome(Intake)) and
        (inRound(plain.getId) === Set(1L, 2L, 100L, 101L))
    }
  }

  "a source preview of a Commons category on a distributed round" should {

    "list and look the category up in its proposed version, adding what a re-apply on a twin round in review takes, " +
      "the round untouched" in {
      val (contest, jurors) = setUp()
      val a = service.createNewRound(Round(None, 0, Some("A"), contest.getId, active = true), jurors.map(_.getId)).getId
      val b = service.submit(Round(None, 0, Some("B"), contest.getId, active = true), jurors.map(_.getId), review = true).round.getId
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
      service.reapplyFilters(RoundService.withFilters(roundDao.findById(b).get, categoryRound(contest).copy(id = Some(b))),
        Some(jurors.head.getId), explicitSource = Some(RoundSourceSnapshot.CommonsCategory))
      val unchanged = before._1 -- st.diff.ids(SourcePreview.Category.Unvoted).toSet
      (job.status === JobStatus.Done) and (lines(version).size === 7) and
        (dispositions(version).filter(_._2 == "eligible").keySet === Set(1L, 2L, 100L, 101L)) and
        (st.diff.ids(SourcePreview.Category.Added).toSet === Set(100L, 101L)) and
        (unchanged ++ st.diff.ids(SourcePreview.Category.Added) === inRound(b)) and
        ((inRound(a), DistributionSource.currentSource(a)) === before)
    }
  }
}
