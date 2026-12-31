package services
package distribution
package source

import db.scalikejdbc._
import org.scalawiki.dto.Page
import scalikejdbc._
import services.imports.CommonsSource
import services.imports.{FakeCommonsSource, FakeFile}
import services.jobs.{Job, JobJdbc, JobScheduler, JobStatus}
import services.{RoundService, TestRoundServices}
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.TestData.addContestFiles
import testkit.Unique
import ua.org.wikimedia.wlx.jury.UploadWindow
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

import java.time.{Instant, LocalDate, ZoneId}
import java.util.concurrent.atomic.AtomicInteger

/** A changed file list previewed on a distributed round (R2b PR 2, docs/plans/2026-11-30-round-source-preview.md
  * §3 "List version, V120" and §8's list part): the preview writes a proposed version that is never the round's
  * source, looks it up with the fill's own code and classifies the round's rows as a re-apply of that list would
  * change them (the oracle: a twin round in review); retention of three applied versions and one proposed; Cancel,
  * failure and Retry.
  * Jobs run inline; committed, not rolled back, each example on rows of its own (its examples at once).
  */
class SourcePreviewListSpec extends ScopedDbSpec {

  import SourcePreview.Category

  /** A first upload inside the May 2026 window. */
  private val InMay = Instant.parse("2026-05-10T12:00:00Z")

  /** Files 1-4 small (0.8 Mpx), 5 and up large (6 Mpx); file 12 by the contest's board member. */
  private def image(i: Long)(implicit pages: ExamplePages): Image =
    Image(pages(i), pages.title(i), None, None, if (i <= 4 || i == 101) 1000 else 3000,
      if (i <= 4 || i == 101) 800 else 2000,
      Some(s"14-101-$i"), author = Option.when(i == 12)(pages.wikiName("Board member")))

  /** Commons has the contest's files 1-12, 100 (large) and 101 (small), neither stored. */
  private class Commons(maxIds: Int = 500)(implicit pages: ExamplePages)
      extends FakeCommonsSource(
        ((1L to 12L) ++ Seq(100L, 101L)).map(i =>
          FakeFile(image(i),
            // file 12 by the board member, as its page says
            text = Option.when(i == 12)(
              s"{{Information|author=[[User:${pages.wikiName("Board member").replace(' ', '_')}|B]]}}"),
            // Commons answers file 100's first upload only (V118): 101's stays not checked
            firstUpload = Option.when(i == 100)(CommonsSource.FirstUpload(Some(InMay), Some("Uploader"))))),
        maxIdsPerRequest = maxIds) {
    @volatile var down = false

    /** Run before each lookup of titles (the n-th, from 1). */
    @volatile var beforeLookup: Int => Unit = _ => ()
    private val lookups = new AtomicInteger
    override def filesByTitles(titles: Seq[String], info: Boolean, text: Boolean): Seq[Page] = {
      beforeLookup(lookups.incrementAndGet())
      if (down) throw new RuntimeException("Commons is down") else super.filesByTitles(titles, info, text)
    }
  }

  /** An example's files ([[ExamplePages]]), on Commons too, and the services that read them there. */
  private final class World {
    implicit val pages: ExamplePages = new ExamplePages
    val commons = new Commons
    val distribution: RoundDistributionHandler = TestRoundServices.handler(chunkRows = 3, commons = commons)
    val preview = new RoundSourcePreviewHandler(distribution)
    val scheduler: JobScheduler = TestRoundServices.inlineScheduler(distribution, preview)
    val previews = new SourcePreviewService(scheduler)
    def service: RoundService = TestRoundServices.roundService(distribution)
  }

  /** Images 1..12 in the contest's category, three jurors, a board member (a conflict of interest). */
  private def setUp()(implicit w: World): (ContestJury, Seq[User]) = {
    import w.pages
    w.commons.down = false
    implicit val contest: ContestJury = newContest()
    val imgs = (1L to 12L).map(image)
    addContestFiles(contest.getId, imgs)
    TestData.createAccount(User("Board", Unique.email("board"), None, Set(User.BOARD_ROLE), Some("h"), contest.id,
      wikiAccount = Some(pages.wikiName("Board member").replace(' ', '_'))))
    (contest, createUsers("jury", 1, 2, 3).sortBy(_.getId))
  }

  private def newRound(contest: ContestJury, name: String) = Round(None, 0, Some(name), contest.getId, active = true)
  private def round(id: Long): Round = roundDao.findById(id).get
  private def rows(roundId: Long): Seq[(Long, String, String)] =
    RoundImageJdbc.byRound(roundId).map(r => (r.pageId, r.status, r.addedHow))
  private def sql1(statement: SQL[Nothing, NoExtractor]): Unit = statement.update(): Unit
  private def titles(ids: Long*)(implicit pages: ExamplePages): String = ids.map(i => image(i).title).mkString("\n")

  private def proposed(stored: Round, edit: Round => Round): Round = {
    val canonical = RoundService.withFilters(stored, edit(stored)).withFixedCategories.withCanonicalCategoryRule
    canonical.withExplicitTopOrder(RoundDistributionHandler.previousRounds(canonical).exists(_.isBinary))
  }

  private def started(outcome: SourcePreviewService.Outcome): Job = outcome match {
    case SourcePreviewService.Started(job) => JobJdbc.findById(job.id).get
    case other                             => throw new IllegalStateException(s"not started: $other")
  }

  private def listPreview(r: Long, list: String, edit: Round => Round = identity)(implicit w: World): Job =
    started(w.previews.start(proposed(round(r), edit), "list", Some(1L), Some(list)))

  private def versions(r: Long): Seq[(Long, Option[Long])] =
    sql"SELECT id, preview_job_id FROM round_source WHERE round_id = $r ORDER BY id".map(rs =>
      rs.long(1) -> rs.longOpt(2)).list()

  /** The round's fills (its distribution jobs that add files), newest first. */
  private def fills(r: Long): Seq[Job] =
    sql"SELECT id FROM job WHERE kind = ${RoundDistributionHandler.Kind} AND subject_id = $r ORDER BY id DESC"
      .map(_.long(1)).list().flatMap(JobJdbc.findById(_)).filterNot(RoundDistributionHandler.distributeMode)

  private def pending(sourceId: Long): Int =
    sql"SELECT COUNT(*) FROM round_source_input WHERE source_id = $sourceId AND outcome = 'pending'".map(
      _.int(1)).single().get

  private def fileCount(sourceId: Long): Int =
    sql"SELECT COUNT(*) FROM round_source_file WHERE source_id = $sourceId".map(_.int(1)).single().get

  /** The §8 decorations of round `r`'s files: 1 from a list, 5 by hand, 6 disqualified, 7 a legacy row, 8 deleted
    * (status), 9's image marked deleted, conflicts of interest left out (12 the board member's); round `x` holds
    * file 10, which the edit leaves out.
    */
  private def decorate(r: Long, x: Long)(implicit pages: ExamplePages): Unit = {
    sql1(sql"UPDATE round_image SET added_how = 'list' WHERE round_id = $r AND page_id = ${pages(1)}")
    sql1(sql"UPDATE round_image SET added_how = 'manual' WHERE round_id = $r AND page_id = ${pages(5)}")
    sql1(
      sql"UPDATE round_image SET status = 'dq', dq_code = 'manual', dq_at = NOW(3) WHERE round_id = $r AND page_id = ${pages(6)}")
    sql1(
      sql"UPDATE round_image SET added_how = 'legacy', added_by_job_id = NULL WHERE round_id = $r AND page_id = ${pages(7)}")
    sql1(sql"UPDATE round_image SET status = 'deleted' WHERE round_id = $r AND page_id = ${pages(8)}")
    DB.localTx(implicit s => Round.writeExcludeCoi(r, excludeCoi = true))
  }

  "a list preview, with a re-apply of the list on a twin round in review as the oracle" should {

    "add and remove what the re-apply does, with each stated difference, inserting shared rows only for new " +
      "eligible files and changing nothing of the round" in {
        implicit val w: World = new World
        import w._
        val (contest, jurors) = setUp()
        val a = service.createNewRound(newRound(contest, "A"), jurors.map(_.getId)).getId
        val b = service.submit(newRound(contest, "B"), jurors.map(_.getId), None, review = true).round.getId
        val x = TestData.insertRound(Round(None, 99, Some("X"), contest.getId, active = false)).getId
        DB.localTx { implicit s =>
          RoundWrites.lock(Seq(x))
          RoundImageJdbc.addFilled(x, pages(Seq(10L)), RoundImageJdbc.Origin(RoundImageJdbc.AddedHow.Manual, None))
        }
        Seq(a, b).foreach(decorate(_, x))
        sql1(sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id = ${pages(9)}")
        // 3 and 4 small, 101 small and on Commons only, 100 large and on Commons only, a missing line
        val list = titles(3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 100, 101) + "\nFile:Missing.jpg"
        val edit: Round => Round = _.copy(minMpx = Some(1), excludeRounds = Seq(x))
        val untouched = (rows(a), VoteJdbc.byRound(a).map(v => (v.pageId, v.juryId, v.rate)).sorted, round(a),
          DistributionSource.currentSource(a))
        val job = listPreview(a, list, edit)
        val st = SourcePreview.stateOf(job)
        val source = RoundSourceSnapshot.proposedOf(job.id)
        val sharedRows = (ImageJdbc.findById(pages(100)).isDefined, ImageJdbc.findById(pages(101)).isDefined)
        val after = (rows(a), VoteJdbc.byRound(a).map(v => (v.pageId, v.juryId, v.rate)).sorted, round(a),
          DistributionSource.currentSource(a))
        // the oracle
        val before = rows(b)
        val reapplied =
          service.reapplyFilters(edit(round(b)), Some(1L), explicitSource = Some("list"), sourceList = Some(list))
        val now = rows(b)
        val added = now.map(_._1).toSet -- before.map(_._1)
        val pruned = before.map(_._1).toSet -- now.map(_._1)
        val prunable = before.filter(r => r._2 == "in" && RoundImageJdbc.Prunable.contains(r._3)).map(_._1).toSet
        val older = before.filter(r => SourcePreview.olderRow(r._3)).map(_._1).toSet
        val expected = (st.diff.ids(Category.Unvoted).toSet -- older) ++
          (st.diff.ids(Category.Deleted).toSet & prunable) ++ (st.diff.ids(Category.Coi).toSet & prunable)
        (job.status === JobStatus.Done) and (reapplied must beAnInstanceOf[RoundService.ReviewDistribution.Started]) and
          (added aka "added by the re-apply" must_== st.diff.ids(Category.Added).toSet) and
          (pruned aka "pruned by the re-apply" must_== expected) and
          (st.diff.ids(Category.Added) === pages(Seq(100L))) and
          (st.diff.ids(Category.Unvoted) must containAllOf(pages(Seq(2L, 3L, 4L, 10L)))) and
          (st.diff.ids(Category.Exceptions) === pages(Seq(1L, 5L))) and (st.diff.ids(Category.Dq) === pages(
            Seq(6L))) and
          (st.diff.ids(Category.Deleted) === pages(Seq(8L, 9L))) and
          // the proposed version: looked up, its fingerprint's, never the round's source
          (source must beSome) and (source.map(pending) must beSome(0)) and
          (st.fingerprint.flatMap(_.proposedSource) === source) and (after === untouched) and
          (sharedRows === (true -> false))
      }
  }

  "a list preview's proposed version" should {

    "never be the round's source: Distribute new files fills from the old list, the summaries, the form's list and " +
      "the latest fill ignore it; a source changed since marks it out of date" in {
        implicit val w: World = new World
        import w._
        val (contest, jurors) = setUp()
        val r = service.submit(newRound(contest, "L"), jurors.map(_.getId), createdBy = Some(1L), review = false,
          explicitSource = Some("list"), sourceList = Some(titles(5, 6))).round.getId
        val v1 = DistributionSource.currentSource(r).map(_._1)
        val fill = RoundService.latestFillJob(round(r)).map(_.id)
        val job = listPreview(r, titles(5, 6, 7, 100))
        val st = SourcePreview.stateOf(job)
        val proposedId = RoundSourceSnapshot.proposedOf(job.id)
        val fresh = SourcePreview.staleness(job, round(r))
        val readers =
          (DistributionSource.currentSource(r).map(_._1), RoundSourceSnapshot.summaries(Seq(r)).get(r).flatMap(_.id),
            RoundSourceSnapshot.inputOf(r), RoundService.latestFillJob(round(r)).map(_.id),
            SourcePreview.currentMode(round(r)))
        val distributed = service.distributeNewImages(r)
        val newFill = fills(r).filter(j => !fill.contains(j.id))
        DB.localTx { implicit s =>
          RoundWrites.lock(Seq(r))
          RoundSourceSnapshot.write(r, contest.getId, 1L, "list", Some(titles(5, 6, 7)))
        }
        (round(r).distributing must beFalse) and (v1 must beSome) and (job.status === JobStatus.Done) and
          (proposedId must beSome) and (proposedId.get must beGreaterThan(v1.get)) and
          (st.diff.ids(Category.Added) === pages(Seq(7L, 100L))) and (st.fingerprint.map(_.baseSource) === Some(v1)) and
          (fresh must beEmpty) and
          (readers === ((v1, v1, Some(titles(5, 6)), fill, Some("list")))) and
          (distributed === 0) and (rows(r).map(_._1).toSet === pages.set(Set(5L, 6L))) and
          (newFill.map(j => (j.params \ "sourceId").asOpt[Long]) === Seq(v1)) and
          (SourcePreview.staleness(job, round(r)) must contain(SourcePreview.Stale.Source))
      }

    "be kept beside three applied versions, at most one per round: a new preview deletes the earlier one" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      val r = service.submit(newRound(contest, "L"), jurors.map(_.getId), createdBy = Some(1L), review = false,
        explicitSource = Some("list"), sourceList = Some(titles(5, 6))).round.getId
      val first = listPreview(r, titles(5, 7))
      def applied() = DB.localTx { implicit s =>
        RoundWrites.lock(Seq(r))
        RoundSourceSnapshot.write(r, contest.getId, 1L, "list", Some(titles(5, 6)))
      }
      val written = Seq(applied(), applied(), applied())
      val withFirst = versions(r)
      val firstVersion = RoundSourceSnapshot.proposedOf(first.id)
      val second = listPreview(r, titles(5, 8))
      val withSecond = versions(r)
      val secondVersion = RoundSourceSnapshot.proposedOf(second.id)
      val firstAfterSecond = RoundSourceSnapshot.proposedOf(first.id)
      val third = started(previews.start(proposed(round(r), identity), "all", Some(1L)))
      (firstVersion must beSome) and (withFirst.map(_._1) === (firstVersion.toSeq ++ written).sorted) and
        (withFirst.count(_._2.isEmpty) === RoundSourceSnapshot.KeptVersions) and
        (withSecond.collect { case (id, Some(j)) => j -> id } === secondVersion.toSeq.map(second.id -> _)) and
        (withSecond.count(_._2.isEmpty) === 3) and (secondVersion must beSome) and (firstAfterSecond must beNone) and
        // a preview of another source deletes it too, writing none
        (third.status === JobStatus.Done) and (versions(r).map(_._1) === written)
    }
  }

  "a list preview's conflicts of interest" should {

    "be found by the author Commons gave the version, not a stored author that differs" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      val r = service.createNewRound(newRound(contest, "Open"), jurors.map(_.getId)).getId
      DB.localTx(implicit s => Round.writeExcludeCoi(r, excludeCoi = true))
      // the shared row's author, from before (the lookup changes no stored file's author)
      sql1(sql"UPDATE images SET author = 'Someone else' WHERE page_id = ${pages(12)}")
      val job = listPreview(r, titles(5, 12))
      val st = SourcePreview.stateOf(job)
      (job.status === JobStatus.Done) and (st.diff.ids(Category.Coi) === pages(Seq(12L))) and
        (st.diff.ids(Category.Unvoted) must not(contain(pages(12)))) and
        (ImageJdbc.findById(pages(12)).flatMap(_.author) === Some("Someone else"))
    }
  }

  "a list preview of a round with an upload-date rule (V121)" should {

    "count a listed file whose first upload Commons didn't answer as not checked yet, if the round lacks it, and " +
      "store no shared row for it" in {
        implicit val w: World = new World
        import w._
        val (contest, jurors) = setUp()
        val r = service.createNewRound(newRound(contest, "Open"), jurors.map(_.getId)).getId
        sql1(
          sql"UPDATE images SET first_upload_ms = ${InMay.toEpochMilli}, first_upload_checked = TRUE WHERE page_id IN (${pages(1L to 12L)})")
        // file 5, in the round, not checked either: not one an apply could add
        sql1(sql"UPDATE images SET first_upload_ms = NULL, first_upload_checked = FALSE WHERE page_id = ${pages(5)}")
        val may = UploadWindow.of(UploadWindow.Custom,
          LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31), ZoneId.of("Europe/Kyiv"))
        DB.localTx(implicit s => Round.updateFilters(r, round(r).copy(uploadWindow = Some(may))))
        // 100 answered, in the window; 101 not answered
        val job = listPreview(r, titles(5, 100, 101))
        val st = SourcePreview.stateOf(job)
        // the same proposal in one read (R4's check): the same count
        val all = preview.computeAll(round(r), proposed(round(r), identity), RoundSourceSnapshot.proposedOf(job.id))
        val dispositions = RoundSourceSnapshot.proposedOf(job.id).toSeq.flatMap(id =>
          sql"SELECT page_id, disposition FROM round_source_file WHERE source_id = $id ORDER BY page_id"
            .map(rs => rs.long(1) -> rs.string(2)).list())
        (job.status === JobStatus.Done) and (round(r).uploadWindow must beSome(may)) and
          (dispositions === Seq(pages(5) -> "unknown", pages(100) -> "eligible", pages(101) -> "unknown")) and
          (st.diff.ids(Category.Added) === pages(
            Seq(100L))) and (st.unchecked === 1L) and (all.unchecked === st.unchecked) and
          (all.diff.digests === st.diff.digests) and
          // a shared row only for the eligible file (a fill's lookup would also store 101's, for its uploads phase)
          (ImageJdbc.findById(pages(100)) must beSome) and (ImageJdbc.findById(pages(101)) must beNone)
      }
  }

  "a list preview whose proposed version is deleted while it runs" should {

    "fail with the version gone, never classifying the round against an empty list" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      // a line per lookup: the version is deleted (as a rollback's DELETE would) before the second
      val oneByOne = new Commons(maxIds = 1)
      val handler = TestRoundServices.handler(chunkRows = 3, commons = oneByOne)
      val own = new RoundSourcePreviewHandler(handler)
      val ownPreviews = new SourcePreviewService(TestRoundServices.inlineScheduler(handler, own))
      val r =
        TestRoundServices.roundService(handler).createNewRound(newRound(contest, "Open"), jurors.map(_.getId)).getId
      val before = rows(r)
      oneByOne.beforeLookup = n =>
        if (n == 2) sql1(sql"DELETE FROM round_source WHERE round_id = $r AND preview_job_id IS NOT NULL")
      val job = started(ownPreviews.start(proposed(round(r), identity), "list", Some(1L), Some(titles(5, 100))))
      val st = SourcePreview.stateOf(job)
      (job.status === JobStatus.Failed) and (job.failure.map(_.key) === Some(SourcePreview.ListGoneKey)) and
        (st.phase === SourcePreview.Phase.Resolve) and (st.diff.count(Category.Unvoted) === 0L) and
        (st.fingerprint must beNone) and (rows(r) === before)
    }
  }

  "a list preview's failure, Cancel and Retry" should {

    "keep the version on failure for Retry, which looks it up again; delete it on Cancel; refuse a Retry once a " +
      "newer preview exists or the version is gone" in {
        implicit val w: World = new World
        import w._
        val (contest, jurors) = setUp()
        val r = service.createNewRound(newRound(contest, "Open"), jurors.map(_.getId)).getId
        commons.down = true
        val failed = listPreview(r, titles(5, 100))
        val kept = RoundSourceSnapshot.proposedOf(failed.id)
        val pendingWhileFailed = kept.map(pending)
        commons.down = false
        val retried = scheduler.retry(failed.id)
        val lookedUp = kept.map(id => pending(id) -> fileCount(id))
        // a Retry after its lookup looks the version up again, from the start (no line resolved twice)
        sql1(sql"UPDATE job SET status = 'failed' WHERE id = ${failed.id}")
        val again = scheduler.retry(failed.id)
        val lookedUpAgain = kept.map(id => pending(id) -> fileCount(id))
        // a newer preview, failed, then cancelled
        commons.down = true
        val newer = listPreview(r, titles(6))
        val newerVersion = RoundSourceSnapshot.proposedOf(newer.id)
        val firstAfterNewer = RoundSourceSnapshot.proposedOf(failed.id)
        sql1(sql"UPDATE job SET status = 'failed' WHERE id = ${failed.id}")
        val superseded = scheduler.retry(failed.id)
        val cancelled = scheduler.cancel(newer.id)
        // a failed one whose version is gone
        val gone = listPreview(r, titles(7))
        sql1(sql"DELETE FROM round_source WHERE preview_job_id = ${gone.id}")
        commons.down = false
        val goneRetry = scheduler.retry(gone.id)
        (failed.status === JobStatus.Failed) and (kept must beSome) and (pendingWhileFailed === Some(2)) and
          (retried.map(_.status) must beRight(JobStatus.Done)) and (lookedUp === Some(0 -> 2)) and
          (again.map(_.status) must beRight(JobStatus.Done)) and (lookedUpAgain === Some(0 -> 2)) and
          (newer.status === JobStatus.Failed) and (newerVersion must beSome) and (firstAfterNewer must beNone) and
          (superseded.left.map(_.messageKey) must beLeft(SourcePreview.SupersededKey)) and
          (cancelled.map(_.status) === Some(JobStatus.Cancelled)) and
          (RoundSourceSnapshot.proposedOf(newer.id) must beNone) and
          (newerVersion.forall(id => fileCount(id) == 0 && pending(id) == 0) must beTrue) and
          (gone.status === JobStatus.Failed) and
          (goneRetry.left.map(_.messageKey) must beLeft(SourcePreview.ListGoneKey)) and
          (versions(r).collect { case (_, Some(j)) => j } must beEmpty) and (rows(r).size === 12)
      }

    "look a Retry's lines up again as on saving: a line repeating an earlier one's title stays a duplicate of no file" in {
      implicit val w: World = new World
      import w._
      val (contest, jurors) = setUp()
      val r = service.createNewRound(newRound(contest, "Open"), jurors.map(_.getId)).getId
      commons.down = true
      val failed = listPreview(r, titles(5, 5, 100))
      val kept = RoundSourceSnapshot.proposedOf(failed.id)
      commons.down = false
      val retried = scheduler.retry(failed.id)
      val lines = kept.toSeq.flatMap(id =>
        sql"SELECT line_number, outcome, page_id FROM round_source_input WHERE source_id = $id ORDER BY line_number"
          .map(rs => (rs.int(1), rs.string(2), rs.longOpt(3))).list())
      // the lookup would name file 5 on line 2 too: the reset kept its outcome on saving
      (retried.map(_.status) must beRight(JobStatus.Done)) and
        (lines === Seq((1, "found", Some(pages(5))), (2, "duplicate", None), (3, "found", Some(pages(100)))))
    }
  }
}
