package services
package distribution
package source

import db.scalikejdbc._
import scalikejdbc._
import services.imports.{FakeCommonsSource, FakeFile}
import services.jobs.{Job, JobJdbc, JobScheduler, JobStatus}
import services.{RoundService, TestRoundServices}
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.TestData.addContestFiles
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

/** Why a listed file is not eligible (fix/file-list-reasons, V124): the list step records, beside the disposition
  * `ineligible`, the first rule the file fails in `FilterReason.Order` (a conflict of interest, a round left out, then
  * the round's filters), in a fill's version and in a source preview's proposed one; the files the fill takes are the
  * eligible ones, as before.
  * Jobs run inline; committed, not rolled back, each example on rows of its own (its examples at once).
  */
class ListReasonsSpec extends ScopedDbSpec {

  private val Large = (3000, 2000) // 6 Mpx
  private val Small = (1000, 800) // 0.8 Mpx

  /** File 1 passes every rule; each other one fails the rules named (round settings in [[filtered]]):
    * 2 by the board member (a conflict of interest); 3 in round X, which the round leaves out; 4 under 2 Mpx; 5 under
    * 1 MB; 6 a video; 7 of region 80; 8 a monument the round doesn't list; 9 by the board member and under 2 Mpx;
    * 10 in round X and under 2 Mpx; 11 under 2 Mpx and under 1 MB.
    */
  private def image(i: Long)(implicit pages: ExamplePages): Image = {
    val (w, h) = if (Set(4L, 9L, 10L, 11L)(i)) Small else Large
    Image(pages(i), if (i == 6) s"File:Image${pages(i)}.webm" else pages.title(i), None, None, w, h, Some(monument(i)),
      size = Some(if (Set(5L, 11L)(i)) 100 * 1024 else 5 * 1024 * 1024))
  }

  private def monument(i: Long): String = if (i == 7) "80-101-7" else s"14-101-$i"

  private def byBoard(i: Long): Boolean = Set(2L, 9L)(i)

  private val ids = 1L to 11L

  /** The board member's wiki account, as MediaWiki writes it in a link: the example's own. */
  private def boardLink(implicit pages: ExamplePages): String = pages.wikiName("Board member").replace(' ', '_')

  private def text(i: Long)(implicit pages: ExamplePages): String = s"{{UkrainianMonument|${monument(i)}}}" +
    (if (byBoard(i)) s"{{Information|author=[[User:$boardLink|B]]}}"
     else s"{{Information|author=[[User:Author$i|Author $i]]}}")

  /** An example's files ([[ExamplePages]]), on Commons too, and the services that read them there. */
  private final class World {
    implicit val pages: ExamplePages = new ExamplePages
    private val commons = new FakeCommonsSource(ids.map(i => FakeFile(image(i), text = Some(text(i)))))
    private val distribution = TestRoundServices.handler(chunkRows = 3, commons = commons)
    private val preview = new RoundSourcePreviewHandler(distribution)
    private val scheduler: JobScheduler = TestRoundServices.inlineScheduler(distribution, preview)
    val previews = new SourcePreviewService(scheduler)
    def service: RoundService = TestRoundServices.roundService(distribution)

    def titles: String = ids.map(i => image(i).title).mkString("\n")

    /** [[ListReasonsSpec.reasons]] with the example's page ids. */
    def expected: Seq[(Long, String, Option[String])] = reasons.map { case (i, d, r) => (pages(i), d, r) }
  }

  /** The contest (monument ids by its template), its files 1-11 stored and in its category, a board member, three
    * jurors, and round X holding files 3 and 10.
    */
  private def setUp()(implicit w: World): (ContestJury, Seq[User], Long) = {
    import w.pages
    implicit val contest: ContestJury = newContest()
    sql"UPDATE contest_jury SET monument_id_template = 'UkrainianMonument' WHERE id = ${contest.getId}".update()
    val stored = ids.map(i => image(i).copy(author = Some(if (byBoard(i)) boardLink else s"Author$i")))
    addContestFiles(contest.getId, stored)
    TestData.createAccount(User("Board", Unique.email("board"), None, Set(User.BOARD_ROLE), Some("h"), contest.id,
      wikiAccount = Some(boardLink)))
    val jurors = createUsers("jury", 1, 2, 3).sortBy(_.getId)
    val x = TestData.insertRound(Round(None, 99, Some("X"), contest.getId, active = false)).getId
    DB.localTx { implicit s =>
      RoundWrites.lock(Seq(x))
      RoundImageJdbc.addFilled(x, pages(Seq(3L, 10L)), RoundImageJdbc.Origin(RoundImageJdbc.AddedHow.Manual, None))
    }
    (contest, jurors, x)
  }

  /** `r` with every filter the files above test, leaving out conflicts of interest and round `x`. */
  private def filtered(r: Round, x: Long): Round = r.copy(minMpx = Some(2), minImageSize = Some(1),
    mediaType = Some(MediaType.Image), regions = Some("14"),
    monuments = Some(ids.filter(_ != 8).map(monument).mkString(",")),
    excludeCoi = true, excludeRounds = Seq(x))

  /** The version's files: page id, disposition, reason. */
  private def files(sourceId: Long): Seq[(Long, String, Option[String])] =
    sql"SELECT page_id, disposition, reason FROM round_source_file WHERE source_id = $sourceId ORDER BY page_id"
      .map(rs => (rs.long(1), rs.string(2), rs.stringOpt(3))).list()

  /** Each file's disposition and reason, by its number. */
  private val reasons: Seq[(Long, String, Option[String])] = Seq(
    (1L, "eligible", None), (2L, "ineligible", Some("coi")), (3L, "ineligible", Some("excluded_round")),
    (4L, "ineligible", Some("mpx")), (5L, "ineligible", Some("size")), (6L, "ineligible", Some("media_type")),
    (7L, "ineligible", Some("region")), (8L, "ineligible", Some("monument")),
    // two rules each: the first in the order (conflict of interest, round left out, ..., size, megapixels)
    (9L, "ineligible", Some("coi")), (10L, "ineligible", Some("excluded_round")), (11L, "ineligible", Some("size")))

  private def started(outcome: SourcePreviewService.Outcome): Job = outcome match {
    case SourcePreviewService.Started(job) => JobJdbc.findById(job.id).get
    case other                             => throw new IllegalStateException(s"not started: $other")
  }

  "a list round's fill" should {

    "record why each listed file is not eligible, the first rule it fails, and take exactly the eligible files" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors, x) = setUp()
      val r = service.submit(filtered(Round(None, 0, Some("L"), contest.getId, active = true), x), jurors.map(_.getId),
        createdBy = Some(1L), review = true, explicitSource = Some("list"), sourceList = Some(titles)).round.getId
      val sourceId = DistributionSource.currentList(r)
      val summary = RoundSourceSnapshot.summaries(Seq(r)).get(r)
      (sourceId must beSome) and (sourceId.map(files) must beSome(expected)) and
        (RoundImageJdbc.byRound(r).map(_.pageId).sorted === Seq(pages(1))) and
        // the summary counts them by reason in the same read as its other counts
        (summary.map(s => (s.eligible, s.ineligible)) must beSome((1, 10))) and
        (summary.map(_.notEligible) must beSome(Map(("ineligible", Some("coi")) -> 2,
          ("ineligible", Some("excluded_round")) -> 2,
          ("ineligible", Some("mpx")) -> 1, ("ineligible", Some("size")) -> 2, ("ineligible", Some("media_type")) -> 1,
          ("ineligible", Some("region")) -> 1, ("ineligible", Some("monument")) -> 1)))
    }
  }

  "a source preview of a distributed round's file list" should {

    "record the same reasons in its proposed version" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors, x) = setUp()
      val r =
        service.createNewRound(Round(None, 0, Some("Open"), contest.getId, active = true), jurors.map(_.getId)).getId
      // its own conflict-of-interest choice (a preview proposes the filters, not that choice)
      DB.localTx(implicit s => Round.writeExcludeCoi(r, excludeCoi = true))
      val stored = roundDao.findById(r).get
      val proposed = {
        val canonical =
          RoundService.withFilters(stored, filtered(stored, x)).withFixedCategories.withCanonicalCategoryRule
        canonical.withExplicitTopOrder(RoundDistributionHandler.previousRounds(canonical).exists(_.isBinary))
      }
      val job = started(previews.start(proposed, "list", Some(1L), Some(titles)))
      val version = RoundSourceSnapshot.proposedOf(job.id)
      (job.status === JobStatus.Done) and (version must beSome) and (version.map(files) must beSome(expected))
    }
  }
}
