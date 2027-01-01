package services
package distribution
package source

import db.scalikejdbc._
import org.specs2.matcher.MatchResult
import scalikejdbc._
import services.jobs.{Job, JobJdbc, JobScheduler, JobStatus}
import services.{RoundService, TestRoundServices}
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.TestData.addContestFiles
import testkit.Unique
import ua.org.wikimedia.wlx.jury.UploadWindow
import ua.org.wikimedia.wlx.jury.cmd.DistributeImages
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

import java.time.{Instant, LocalDate, ZoneId}

/** The source preview of a round (R2b, docs/plans/2026-11-30-round-source-preview.md §8): parity with a
  * re-apply as the oracle (its three stated differences each asserted), legacy rows judged by today's
  * rules (decision 1), the round untouched by a preview, the fingerprint (matches and the stale
  * signals), the gate and the Retry.
  * Jobs run inline; committed, not rolled back, each example on rows of its own (its examples at once).
  */
class SourcePreviewSpec extends ScopedDbSpec {

  import SourcePreview.Category

  /** Files 1-4 small (0.8 Mpx), 5 and up large (6 Mpx); file 12 by the contest's board member. */
  private def images(ids: Seq[Long])(implicit files: ExamplePages): Seq[Image] =
    ids.map(i =>
      Image(files(i), files.title(i), None, None, if (i <= 4) 1000 else 3000, if (i <= 4) 800 else 2000,
        Some(s"14-101-$i"), author = Option.when(i == 12)(files.wikiName("Board member"))))

  /** Images 1..n in the contest's category, three jurors, a board member (a conflict of interest). */
  private def setUp(n: Int = 12)(implicit files: ExamplePages): (ContestJury, Seq[User]) = {
    implicit val contest: ContestJury = newContest()
    addImages(contest, (1 to n).map(_.toLong))
    TestData.createAccount(User("Board", Unique.email("board"), None, Set(User.BOARD_ROLE), Some("h"), contest.id,
      wikiAccount = Some(files.wikiName("Board member").replace(' ', '_'))))
    (contest, createUsers("jury", 1, 2, 3).sortBy(_.getId))
  }

  private def addImages(contest: ContestJury, ids: Seq[Long])(implicit files: ExamplePages): Unit = {
    val imgs = images(ids)
    addContestFiles(contest.getId, imgs)
  }

  private def newRound(contest: ContestJury, name: String) =
    Round(None, 0, Some(name), contest.getId, active = true)

  private def round(id: Long): Round = roundDao.findById(id).get
  private def pageRows(roundId: Long): Seq[(Long, String, String)] =
    RoundImageJdbc.byRound(roundId).map(r => (r.pageId, r.status, r.addedHow))

  /** The round's files, by the spec's numbers ([[ExamplePages]]), with their status and how they were added. */
  private def rows(roundId: Long)(implicit files: ExamplePages): Seq[(Long, String, String)] =
    pageRows(roundId).map { case (pageId, status, how) => (files.index(pageId), status, how) }
  private def sql1(statement: SQL[Nothing, NoExtractor]): Unit = statement.update(): Unit

  /** The round's jobs (`but` one) created and finished two seconds earlier: before a preview or a Retry that follows,
    * by the database's clock, whatever the milliseconds between them.
    */
  private def jobsBack(roundId: Long, but: Option[Long] = None): Unit =
    sql1(sql"""UPDATE job SET created_at = created_at - INTERVAL 2 SECOND, finished_at = finished_at - INTERVAL 2 SECOND
                WHERE subject_type = 'round' AND subject_id = $roundId AND id <> ${but.getOrElse(0L)}""")

  /** windows of a few files: every pass takes several steps */
  private val distribution = TestRoundServices.handler(chunkRows = 3)
  private val preview = new RoundSourcePreviewHandler(distribution)
  private def service = TestRoundServices.roundService(distribution)
  private val scheduler: JobScheduler = TestRoundServices.inlineScheduler(distribution, preview)
  private val previews = new SourcePreviewService(scheduler)

  private def proposed(stored: Round, edit: Round => Round): Round = {
    val canonical = RoundService.withFilters(stored, edit(stored)).withFixedCategories.withCanonicalCategoryRule
    canonical.withExplicitTopOrder(RoundDistributionHandler.previousRounds(canonical).exists(_.isBinary))
  }

  /** The §8 decorations of a round's files: 1 from a list, 5 by hand, 6 disqualified, 7 a legacy row,
    * 8 deleted (status), 9's image marked deleted, conflicts of interest left out (12 the board member's),
    * and a round `x` holding file 10, which the edit leaves out. Each of these files must be in the round.
    */
  private def decorate(r: Long, contest: ContestJury)(implicit files: ExamplePages): Long = {
    require(Seq(1L, 5L, 6L, 7L, 8L, 9L, 10L, 12L).forall(rows(r).map(_._1).contains), s"round $r lacks a decorated file")
    sql1(sql"UPDATE round_image SET added_how = 'list' WHERE round_id = $r AND page_id = ${files(1)}")
    sql1(sql"UPDATE round_image SET added_how = 'manual' WHERE round_id = $r AND page_id = ${files(5)}")
    sql1(
      sql"UPDATE round_image SET status = 'dq', dq_code = 'manual', dq_at = NOW(3) WHERE round_id = $r AND page_id = ${files(6)}")
    sql1(sql"UPDATE round_image SET added_how = 'legacy', added_by_job_id = NULL WHERE round_id = $r AND page_id = ${files(7)}")
    sql1(sql"UPDATE round_image SET status = 'deleted' WHERE round_id = $r AND page_id = ${files(8)}")
    sql1(sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id = ${files(9)}")
    DB.localTx(implicit s => Round.writeExcludeCoi(r, excludeCoi = true))
    val x = TestData.insertRound(Round(None, 99, Some("X"), contest.getId, active = false)).getId
    DB.localTx { implicit s =>
      RoundWrites.lock(Seq(x))
      RoundImageJdbc.addFilled(x, files(Seq(10L)), RoundImageJdbc.Origin(RoundImageJdbc.AddedHow.Manual, None))
    }
    x
  }

  /** The preview of `edit` on round `r` against a re-apply of it (the oracle): the files the re-apply
    * adds are the preview's added ones; those it prunes are the unvoted removals without the legacy
    * and repair rows (decision 1), plus the prunable rows the preview counts as deleted on Commons or
    * as conflicts of interest.
    */
  private def parity(r: Long, edit: Round => Round, svc: RoundService = service,
      pv: RoundSourcePreviewHandler = preview): (SourcePreview.State, MatchResult[Any]) = {
    val stored = round(r)
    val before = pageRows(r)
    val st = pv.computeAll(stored, proposed(stored, edit))
    val started = svc.reapplyFilters(edit(stored), Some(1L))
    val after = pageRows(r)
    val added = after.map(_._1).toSet -- before.map(_._1)
    val pruned = before.map(_._1).toSet -- after.map(_._1)
    val prunable = before.filter(r => r._2 == "in" && RoundImageJdbc.Prunable.contains(r._3)).map(_._1).toSet
    val older = before.filter(r => SourcePreview.olderRow(r._3)).map(_._1).toSet
    val expected = (st.diff.ids(Category.Unvoted).toSet -- older) ++
      (st.diff.ids(Category.Deleted).toSet & prunable) ++ (st.diff.ids(Category.Coi).toSet & prunable)
    (st,
      (started must beAnInstanceOf[RoundService.ReviewDistribution.Started]) and
        (added aka "added by the re-apply" must_== st.diff.ids(Category.Added).toSet) and
        (pruned aka "pruned by the re-apply" must_== expected))
  }

  /** The preview's files of the category, by the spec's numbers. */
  private def ids(st: SourcePreview.State, c: String)(implicit files: ExamplePages): Seq[Long] =
    st.diff.ids(c).map(files.index)

  "a preview, with re-apply as the oracle" should {

    "match it on all contest files, with each stated difference (deleted image, conflict of interest)" in {
      implicit val files: ExamplePages = new ExamplePages
      val (contest, jurors) = setUp()
      val r = service.submit(newRound(contest, "R"), jurors.map(_.getId), None, review = true).round.getId
      val x = decorate(r, contest)
      addImages(contest, Seq(13L))
      val (st, matched) = parity(r, _.copy(minMpx = Some(1), excludeRounds = Seq(x)))
      matched and
        (ids(st, Category.Added) === Seq(13L)) and
        (ids(st, Category.Unvoted) === Seq(2L, 3L, 4L, 10L)) and (ids(st, Category.Voted) must beEmpty) and
        (ids(st, Category.Exceptions) === Seq(1L, 5L)) and (st.diff.count(Category.ExceptionsNotMatching) === 1L) and
        (ids(st, Category.Dq) === Seq(6L)) and (st.diff.count(Category.DqPassing) === 1L) and
        // the sub-counts keep no ids (the page shows only their counts)
        (ids(st, Category.ExceptionsNotMatching) must beEmpty) and
        (ids(st, Category.Deleted) === Seq(8L, 9L)) and (ids(st, Category.Coi) === Seq(12L)) and
        (st.diff.count(Category.Unchanged) === 2L) and (ids(st, Category.Unchanged) must beEmpty) and
        // the image marked deleted and the conflict of interest: pruned by the re-apply, none of the preview's removals
        (rows(r).map(_._1) must not(contain(9L))) and (rows(r).map(_._1) must not(contain(12L))) and
        (st.before === 10L) and (st.afterKept === 10L - 4 + 1) and (st.afterDisqualified === st.afterKept)
    }

    "match it on previous rounds, without and with a vote filter" in {
      implicit val files: ExamplePages = new ExamplePages
      val (contest, jurors) = setUp()
      val prev =
        service.createNewRound(newRound(contest, "Prev").copy(rates = Round.binaryRound), jurors.map(_.getId)).getId
      // files 7-12: one yes; 1-6: all no
      for (p <- 1L to 12L; (j, k) <- jurors.zipWithIndex)
        TestData.rateVote(files(p), j.getId, prev, if (p >= 7 && k == 0) 1 else -1)
      val r = service.submit(newRound(contest, "R").copy(previous = Some(prev.toString)), jurors.map(_.getId), None,
        review = true).round.getId
      val x = decorate(r, contest)
      val (plain, plainMatched) = parity(r, _.copy(minMpx = Some(1), excludeRounds = Seq(x)))
      val (filtered, filteredMatched) = parity(r, _.copy(prevSelectedBy = Some(1)))
      plainMatched and filteredMatched and
        (ids(plain, Category.Unvoted) === Seq(2L, 3L, 4L, 10L)) and (ids(plain, Category.Coi) === Seq(12L)) and
        // selected by at least one: 5 and 6's rows (by hand, disqualified) no longer match; 1 is a list's
        (filtered.diff.count(Category.ExceptionsNotMatching) === 2L) and (filtered.diff.count(Category.DqPassing) === 0L)
    }

    "match it on a yes/no top-N, the disqualified file's place refilled (D17), as its own sub-count" in {
      implicit val files: ExamplePages = new ExamplePages
      val (contest, jurors) = setUp(6)
      val prev =
        service.createNewRound(newRound(contest, "Prev").copy(rates = Round.binaryRound), jurors.map(_.getId)).getId
      val yes = Map(6L -> 3, 5L -> 2, 4L -> 1)
      for (p <- 1L to 6L; (j, k) <- jurors.zipWithIndex)
        TestData.rateVote(files(p), j.getId, prev, if (k < yes.getOrElse(p, 0)) 1 else -1)
      val r = service.submit(newRound(contest, "Top").copy(previous = Some(prev.toString), topImages = Some(2)),
        jurors.map(_.getId), None, review = true).round.getId
      sql1(sql"UPDATE round_image SET status = 'dq', dq_code = 'manual', dq_at = NOW(3) WHERE round_id = $r AND page_id = ${files(6)}")
      val noOp = preview.computeAll(round(r), proposed(round(r), identity))
      val countNew = distribution.countNew(r)
      val (st, matched) = parity(r, identity)
      matched and (ids(st, Category.Added) === Seq(4L)) and (st.diff.count(Category.AddedReplacing) === 1L) and
        (countNew === 0L) and
        (noOp.diff.count(Category.Added) === countNew + noOp.diff.count(Category.AddedReplacing)) and
        (ids(st, Category.Dq) === Seq(6L)) and (st.diff.count(Category.DqPassing) === 0L) and
        (ids(st, Category.Unvoted) must beEmpty)
    }

    "match it on a yes/no top-N with every decoration, the conflict of interest found in the ranking without " +
      "leaving them out" in {
        implicit val files: ExamplePages = new ExamplePages
        val (contest, jurors) = setUp()
        val prev =
          service.createNewRound(newRound(contest, "Prev").copy(rates = Round.binaryRound), jurors.map(_.getId)).getId
        // 12: three yes; 4 and 11: none; the others one: the top 10 are 12, then 1-3 and 5-10 by page id
        def yes(p: Long) = if (p == 12) 3 else if (p == 4 || p == 11) 0 else 1
        for (p <- 1L to 12L; (j, k) <- jurors.zipWithIndex)
          TestData.rateVote(files(p), j.getId, prev, if (k < yes(p)) 1 else -1)
        val r = service.submit(newRound(contest, "Top").copy(previous = Some(prev.toString), topImages = Some(10)),
          jurors.map(_.getId), None, review = true).round.getId
        val x = decorate(r, contest)
        val (st, matched) = parity(r, _.copy(excludeRounds = Seq(x)))
        matched and (ids(st, Category.Coi) === Seq(12L)) and (ids(st, Category.Unvoted) === Seq(10L)) and
          (ids(st, Category.Added) === Seq(4L, 11L)) and (ids(st, Category.Deleted) === Seq(8L, 9L)) and
          (ids(st, Category.Exceptions) === Seq(1L, 5L)) and (ids(st, Category.Dq) === Seq(6L))
      }

    "match it on a rated top-N with every decoration" in {
      implicit val files: ExamplePages = new ExamplePages
      val (contest, jurors) = setUp()
      val prev =
        service.createNewRound(newRound(contest, "Prev").copy(rates = Round.ratesById(5)), jurors.map(_.getId)).getId
      def rate(p: Long) = if (p == 12) 5 else if (p == 4 || p == 11) 1 else 3
      for (p <- 1L to 12L; j <- jurors) TestData.rateVote(files(p), j.getId, prev, rate(p))
      val r = service.submit(newRound(contest, "Top").copy(previous = Some(prev.toString), topImages = Some(10)),
        jurors.map(_.getId), None, review = true).round.getId
      val x = decorate(r, contest)
      val (st, matched) = parity(r, _.copy(excludeRounds = Seq(x), topImages = Some(9)))
      matched and (ids(st, Category.Coi) === Seq(12L)) and (ids(st, Category.Deleted) === Seq(8L, 9L)) and
        (ids(st, Category.Unvoted) must contain(10L))
    }

    "match it on a category source with every decoration" in {
      implicit val files: ExamplePages = new ExamplePages
      val (contest, jurors) = setUp()
      val categories = new DistributeImages(ImageJdbc) {
        override def categoryFileIds(category: Option[String]): Iterable[Long] = category match {
          case Some("Category:A") => files(Seq(1L, 2L, 5L, 6L, 7L, 8L, 9L, 10L, 12L))
          case Some("Category:B") => files(Seq(1L, 5L, 6L, 7L, 8L, 9L, 10L, 11L, 12L))
          case _                  => Nil
        }
      }
      val handler = TestRoundServices.handler(chunkRows = 2, distributeImages = categories)
      val own = TestRoundServices.roundService(handler)
      val r = own.submit(newRound(contest, "Cat").copy(category = Some("Category:A")), jurors.map(_.getId), None,
        review = true).round.getId
      val x = decorate(r, contest)
      val (st, matched) = parity(r, _.copy(category = Some("Category:B"), excludeRounds = Seq(x)), own,
        new RoundSourcePreviewHandler(handler))
      matched and (ids(st, Category.Added) === Seq(11L)) and (ids(st, Category.Unvoted) === Seq(2L, 10L)) and
        (ids(st, Category.Coi) === Seq(12L)) and (ids(st, Category.Deleted) === Seq(8L, 9L))
    }
  }

  "an older row (decision 1)" should {

    "be an unvoted removal when it fails today's rules, even in a no-op preview; a re-apply keeps it" in {
      implicit val files: ExamplePages = new ExamplePages
      val (contest, jurors) = setUp(6)
      val r = service.submit(newRound(contest, "R").copy(minMpx = Some(1)), jurors.map(_.getId), None,
        review = true).round.getId
      // file 2 (small) in the round from before V84: it never passed the round's filter
      DB.localTx { implicit s =>
        RoundWrites.lock(Seq(r))
        RoundImageJdbc.addFilled(r, files(Seq(2L)), RoundImageJdbc.Origin(RoundImageJdbc.AddedHow.Legacy, None))
      }
      val (st, matched) = parity(r, identity)
      matched and (ids(st, Category.Unvoted) === Seq(2L)) and (ids(st, Category.Added) must beEmpty) and
        (rows(r).map(_._1) must contain(2L))
    }
  }

  "a preview of a distributed round" should {

    def distributed()(implicit files: ExamplePages): (ContestJury, Seq[User], Long) = {
      val (contest, jurors) = setUp(8)
      val r = service.createNewRound(newRound(contest, "Open"), jurors.map(_.getId)).getId
      (contest, jurors, r)
    }

    def snapshot(r: Long, prev: Seq[Long])(implicit files: ExamplePages) =
      (rows(r), VoteJdbc.byRound(r).map(v => (v.pageId, v.juryId, v.rate)).sortBy(identity),
        sql"SELECT COUNT(*) FROM vote_aside WHERE round_id = $r".map(_.long(1)).single(),
        round(r), prev.map(p => round(p).freezeCount), DistributionSource.currentSource(r),
        // the round's contest's change log: other examples' rows stay (testing practices §2.1a)
        sql"SELECT COUNT(*) FROM contest_change WHERE contest_id = ${round(r).contestId}".map(_.long(1)).single(),
        JobJdbc.latestBySubjects(RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType, Seq(r)).get(r).map(
          _.id))

    "classify voted and unvoted removals, and leave everything untouched, its previous round too" in {
      implicit val files: ExamplePages = new ExamplePages
      val (contest, jurors) = setUp(8)
      val prev =
        service.createNewRound(newRound(contest, "Prev").copy(rates = Round.binaryRound), jurors.map(_.getId)).getId
      for (p <- 1L to 8L; j <- jurors) TestData.rateVote(files(p), j.getId, prev, 1)
      val r = service.createNewRound(newRound(contest, "Open").copy(previous = Some(prev.toString)),
        jurors.map(_.getId)).getId
      // 1: a vote; the other files: open tasks only (rate 0)
      TestData.rateVote(files(1), jurors.head.getId, r, 1)
      val before = (snapshot(r, Seq(prev)), round(prev), rows(prev), VoteJdbc.byRound(prev).size)
      val started = previews.start(proposed(round(r), _.copy(minMpx = Some(1))), "previous", Some(1L))
      val job = started.asInstanceOf[SourcePreviewService.Started].job
      val done = JobJdbc.findById(job.id).get
      val st = SourcePreview.stateOf(done)
      (done.status === JobStatus.Done) and
        ((snapshot(r, Seq(prev)), round(prev), rows(prev), VoteJdbc.byRound(prev).size) === before) and
        (ids(st, Category.Voted) === Seq(1L)) and (ids(st, Category.Unvoted) === Seq(2L, 3L, 4L)) and
        (st.afterKept === 8L - 3) and (st.afterDisqualified === 8L - 4) and
        (st.fingerprint.map(_.jobId) === Some(Some(job.id))) and (st.ranked must beEmpty) and
        (SourcePreview.staleness(done, round(r)) must beEmpty) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "be refused while a round-key job is active, show the running preview, and cancel an earlier failed one" in {
      implicit val files: ExamplePages = new ExamplePages
      val (contest, _, r) = distributed()
      def insertJob(kind: String, key: String, status: String) = DB.localTx(implicit s =>
        sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key, status, params, state)
              VALUES ($kind, ${contest.getId}, 'round', $r, $key, $status, ${s"""{"roundId": $r}"""}, '{}')""".updateAndReturnGeneratedKey())
      val p = proposed(round(r), _.copy(minMpx = Some(1)))
      val fill = insertJob(RoundDistributionHandler.Kind, RoundDistributionHandler.dedupeKey(r), "queued")
      val busy = previews.start(p, "all", Some(1L))
      val previewsWhileBusy = JobJdbc.latestBySubjects(SourcePreview.Kind, SourcePreview.SubjectType, Seq(r)).get(r)
      sql1(sql"UPDATE job SET status = 'done' WHERE id = $fill")
      val running = insertJob(SourcePreview.Kind, SourcePreview.dedupeKey(r), "running")
      val second = previews.start(p, "all", Some(1L))
      sql1(sql"UPDATE job SET status = 'failed' WHERE id = $running")
      val afterFailed = previews.start(p, "all", Some(1L))
      (busy must beAnInstanceOf[SourcePreviewService.Busy]) and (previewsWhileBusy must beNone) and
        (second must beLike { case SourcePreviewService.Running(j) => j.id === running }) and
        (afterFailed must beAnInstanceOf[SourcePreviewService.Started]) and
        (JobJdbc.findById(running).map(_.status) === Some(JobStatus.Cancelled))
    }

    "be refused for a round in review, being created, finalized or cancelled" in {
      implicit val files: ExamplePages = new ExamplePages
      val (contest, jurors) = setUp(4)
      val inReview = service.submit(newRound(contest, "Review"), jurors.map(_.getId), None, review = true).round.getId
      val creating = service.submit(newRound(contest, "Creating"), jurors.map(_.getId), None, review = true).round.getId
      DB.localTx(implicit s => Round.setStatus(creating, Round.Status.Draft, None))
      val open = service.createNewRound(newRound(contest, "Open"), jurors.map(_.getId)).getId
      val p = proposed(round(open), identity)
      val refusedReview = previews.start(proposed(round(inReview), identity), "all", Some(1L))
      val refusedCreating = previews.start(proposed(round(creating), identity), "all", Some(1L))
      DB.localTx(implicit s => Round.setStatus(open, Round.Status.Finalized, None))
      val refusedFinalized = previews.start(p, "all", Some(1L))
      DB.localTx(implicit s => Round.setStatus(open, Round.Status.Cancelled, None))
      val refusedCancelled = previews.start(p, "all", Some(1L))
      (refusedReview === SourcePreviewService.NotEditable) and (refusedCreating === SourcePreviewService.NotEditable) and
        (refusedFinalized === SourcePreviewService.NotEditable) and (refusedCancelled === SourcePreviewService.NotEditable) and
        (JobJdbc.latestBySubjects(SourcePreview.Kind, SourcePreview.SubjectType,
          Seq(inReview, creating, open)) must beEmpty)
    }

    "count a criteria mark on a vote of rate 0, and a vote moved aside, as work recorded" in {
      implicit val files: ExamplePages = new ExamplePages
      val (contest, jurors) = setUp(8)
      val r = service.createNewRound(newRound(contest, "Criteria").copy(rates = Round.ratesById(5)),
        jurors.map(_.getId)).getId
      sql1(sql"UPDATE round SET has_criteria = 1 WHERE id = $r")
      val juror = jurors.head.getId
      // 2: a juror's mark of one criterion, the vote's own rate still 0 (partly rated: voted)
      val vote2 = VoteJdbc.byRound(r).find(v => v.pageId == files(2) && v.juryId == juror).get
      val criterion = CriterionJdbc.all().headOption.map(_.id).getOrElse(1L)
      sql1(sql"INSERT INTO criteria_rate (vote_id, criterion_id, rate) VALUES (${vote2.getId}, $criterion, 3)")
      // 3: a juror's cast vote moved aside, the file still in the round with the others' open tasks
      sql1(sql"DELETE FROM vote WHERE round_id = $r AND page_id = ${files(3)} AND jury_id = $juror")
      TestData.insertAside(files(3), juror, r, 4)
      val st = preview.computeAll(round(r), proposed(round(r), _.copy(minMpx = Some(1))))
      (ids(st, Category.Voted) === Seq(2L, 3L)) and (ids(st, Category.Unvoted) === Seq(1L, 4L))
    }
  }

  "the fingerprint" should {

    "match only with the same removals: a vote on an unvoted removal breaks it, a vote on an unchanged file or a new file does not" in {
      implicit val files: ExamplePages = new ExamplePages
      val (contest, jurors, r) = {
        val (c, j) = setUp(8)
        (c, j, service.createNewRound(newRound(c, "Open"), j.map(_.getId)).getId)
      }
      val p = proposed(round(r), _.copy(minMpx = Some(1)))
      val job = previews.start(p, "all", Some(1L)).asInstanceOf[SourcePreviewService.Started].job
      val fp = SourcePreview.stateOf(JobJdbc.findById(job.id).get).fingerprint.get
      def now() = {
        val st = preview.computeAll(round(r), p)
        fp.copy(jobId = None, digests = st.diff.digests)
      }
      TestData.rateVote(files(6), jurors.head.getId, r, 1)
      val afterUnchangedVote = SourcePreview.matches(fp, now())
      addImages(contest, Seq(9L))
      val afterNewFile = SourcePreview.matches(fp, now())
      TestData.rateVote(files(2), jurors.head.getId, r, 1)
      val afterRemovalVote = SourcePreview.matches(fp, now())
      (afterUnchangedVote must beTrue) and (afterNewFile must beTrue) and (afterRemovalVote must beFalse) and
        (SourcePreview.matches(fp, fp.copy(baseSettings = "other")) must beFalse)
    }

    "keep digests order- and window-independent" in {
      val ids = Seq(5L, 1L, 99L, 7L)
      (SourcePreview.Digest.of(ids) === SourcePreview.Digest.of(ids.reverse)) and
        (SourcePreview.Diff().add(Category.Added, ids.take(2)).add(Category.Added, ids.drop(2)).digest(
          Category.Added) ===
          SourcePreview.Digest.of(ids)) and
        (SourcePreview.Digest.of(Seq(1L, 2L)) !== SourcePreview.Digest.of(Seq(3L)))
    }

    "mark the page out of date for a fill, a newer preview, a settings change or a round no longer distributed; " +
      "not for a distribute or a move between active and paused" in {
        implicit val files: ExamplePages = new ExamplePages
        val (contest, jurors) = setUp(8)
        val r = service.createNewRound(newRound(contest, "Open"), jurors.map(_.getId)).getId
        val p = proposed(round(r), _.copy(minMpx = Some(1)))
        def started(): Job =
          JobJdbc.findById(previews.start(p, "all", Some(1L)).asInstanceOf[SourcePreviewService.Started].job.id).get
        val job = started()
        def stale(j: Job) = SourcePreview.staleness(j, round(r))
        val fresh = stale(job)
        DB.localTx(implicit s =>
          sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key, status, params, state)
        VALUES (${RoundDistributionHandler.Kind}, ${contest.getId}, 'round', $r, NULL, 'done', '{"mode": "distribute"}', '{}')""".update())
        val afterDistribute = stale(job)
        DB.localTx(implicit s => Round.setStatus(r, Round.Status.Paused, None))
        val afterPause = stale(job)
        DB.localTx(implicit s =>
          sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key, status, params, state)
        VALUES (${RoundDistributionHandler.Kind}, ${contest.getId}, 'round', $r, NULL, 'done', '{"mode": "fill"}', '{}')""".update())
        val afterFill = stale(job)
        sql1(sql"UPDATE round SET min_mpx = 2 WHERE id = $r")
        val afterSettings = stale(job)
        val newer = started()
        val afterNewer = stale(job)
        DB.localTx(implicit s => Round.setStatus(r, Round.Status.Cancelled, None))
        (fresh must beEmpty) and (afterDistribute must beEmpty) and (afterPause must beEmpty) and
          (afterFill === Seq(SourcePreview.Stale.Fill)) and
          (afterSettings === Seq(SourcePreview.Stale.Settings, SourcePreview.Stale.Fill)) and
          (afterNewer must contain(SourcePreview.Stale.Newer)) and
          (stale(newer) must contain(SourcePreview.Stale.NotDistributed)) and
          (stale(newer) must not(contain(beEqualTo(SourcePreview.Stale.Newer))))
      }
  }

  "the out-of-date signals" should {

    "tell a vote since on a file the preview removes as having none; not one on a voted removal or a kept file" in {
      implicit val files: ExamplePages = new ExamplePages
      val (contest, jurors) = setUp(8)
      val r = service.createNewRound(newRound(contest, "Open"), jurors.map(_.getId)).getId
      TestData.rateVote(files(2), jurors.head.getId, r, 1)
      val job = previews.start(proposed(round(r), _.copy(minMpx = Some(1))), "all", Some(1L))
        .asInstanceOf[SourcePreviewService.Started].job
      def stale() = SourcePreview.staleness(JobJdbc.findById(job.id).get, round(r))
      val fresh = stale()
      TestData.rateVote(files(2), jurors(1).getId, r, -1) // another vote on the voted removal
      TestData.rateVote(files(6), jurors.head.getId, r, 1) // a kept file
      val otherVotes = stale()
      TestData.rateVote(files(3), jurors.head.getId, r, 1) // an unvoted removal
      (SourcePreview.stateOf(JobJdbc.findById(job.id).get).diff.ids(Category.Unvoted) === files(Seq(1L, 3L, 4L))) and
        (fresh must beEmpty) and (otherVotes must beEmpty) and (stale() === Seq(SourcePreview.Stale.Votes))
    }

    "name what differs between two fingerprints: the source, the settings, votes (the removals moved between no votes " +
      "and voted) or the files" in {
        import SourcePreview.{Digest, Fingerprint, Stale}
        val fp = Fingerprint(1L, Some(2L), Some(3L), None, "base", "proposed",
          Map(Category.Unvoted -> Digest.of(Seq(1L, 3L, 4L)), Category.Voted -> Digest.of(Seq(2L))))
        val voted =
          fp.copy(digests = Map(Category.Unvoted -> Digest.of(Seq(1L, 4L)), Category.Voted -> Digest.of(Seq(2L, 3L))))
        val files =
          fp.copy(digests = Map(Category.Unvoted -> Digest.of(Seq(1L, 3L, 4L, 6L)), Category.Voted -> Digest.of(Seq(2L))))
        (SourcePreview.changes(fp, fp) must beEmpty) and
          (SourcePreview.changes(fp, fp.copy(baseSource = Some(9L))) === Seq(Stale.Source)) and
          (SourcePreview.changes(fp, fp.copy(proposedSource = Some(9L))) === Seq(Stale.Source)) and
          (SourcePreview.changes(fp, fp.copy(baseSettings = "other")) === Seq(Stale.Settings)) and
          (SourcePreview.changes(fp, fp.copy(proposedSettings = "other")) === Seq(Stale.Settings)) and
          (SourcePreview.changes(fp, voted) === Seq(Stale.Votes)) and
          (SourcePreview.matches(fp, voted) must beFalse) and
          (SourcePreview.changes(fp, files) === Seq(Stale.Files)) and
          (SourcePreview.changes(fp, files.copy(baseSettings = "other")) === Seq(Stale.Settings, Stale.Files))
      }

    "tell a source changed since" in {
      implicit val files: ExamplePages = new ExamplePages
      val (contest, jurors) = setUp(4)
      val r = service.createNewRound(newRound(contest, "Open"), jurors.map(_.getId)).getId
      val job =
        previews.start(proposed(round(r), identity), "all", Some(1L)).asInstanceOf[SourcePreviewService.Started].job
      val fresh = SourcePreview.staleness(JobJdbc.findById(job.id).get, round(r))
      DB.localTx { implicit s =>
        RoundWrites.lock(Seq(r))
        RoundSourceSnapshot.write(r, contest.getId, jurors.head.getId, "all", None)
      }
      (fresh must beEmpty) and
        // a new version of the mode the round already had ("all": what an older round with no previous rounds or
        // category counts as, RoundSourceSnapshot.legacyMode): the source changed, the settings' hash did not
        (SourcePreview.staleness(JobJdbc.findById(job.id).get, round(r)) === Seq(SourcePreview.Stale.Source))
    }

    "not count a fill finished before a Retry started the preview again; count one after" in {
      implicit val files: ExamplePages = new ExamplePages
      val (contest, jurors) = setUp(4)
      val r = service.createNewRound(newRound(contest, "Open"), jurors.map(_.getId)).getId
      val job =
        previews.start(proposed(round(r), identity), "all", Some(1L)).asInstanceOf[SourcePreviewService.Started].job
      def fill() = DB.localTx(implicit s =>
        sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key,
        status, params, state, finished_at) VALUES (${RoundDistributionHandler.Kind}, ${contest.getId}, 'round', $r, NULL, 'done',
        '{"mode": "fill"}', '{}', NOW(3))""".update())
      fill()
      val beforeRetry = SourcePreview.staleness(JobJdbc.findById(job.id).get, round(r))
      // the fill and the round's other jobs but the preview (its creation's fill) two seconds back, and the Retry's
      // start (below) one: each before the next, rather than waiting for another millisecond
      jobsBack(r, but = Some(job.id))
      sql1(sql"UPDATE job SET status = 'failed' WHERE id = ${job.id}")
      val retried = scheduler.retry(job.id)
      val afterRetry = SourcePreview.staleness(JobJdbc.findById(job.id).get, round(r))
      sql1(sql"""UPDATE job SET state = JSON_SET(state, '$$.attemptStart',
                  CAST(JSON_VALUE(state, '$$.attemptStart') AS SIGNED) - 1000)
                  WHERE id = ${job.id}""")
      fill()
      val afterNewFill = SourcePreview.staleness(JobJdbc.findById(job.id).get, round(r))
      (beforeRetry === Seq(SourcePreview.Stale.Fill)) and (retried.map(_.status) must beRight(JobStatus.Done)) and
        (afterRetry must beEmpty) and (afterNewFill === Seq(SourcePreview.Stale.Fill))
    }
  }

  "the fill signal" should {

    "count an older fill retried after the preview, whatever its id; not while it stays failed" in {
      implicit val files: ExamplePages = new ExamplePages
      val (contest, jurors) = setUp(4)
      val r = service.createNewRound(newRound(contest, "Open"), jurors.map(_.getId)).getId
      val fill = DB.localTx(implicit s =>
        sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key,
        status, params, state, finished_at) VALUES (${RoundDistributionHandler.Kind}, ${contest.getId}, 'round', $r, NULL,
        'failed', '{"mode": "fill"}', '{}', NOW(3))""".updateAndReturnGeneratedKey())
      // the fill and the round's other jobs (its creation's fill) two seconds back, before the preview
      jobsBack(r)
      val job =
        previews.start(proposed(round(r), identity), "all", Some(1L)).asInstanceOf[SourcePreviewService.Started].job
      // and the preview one second back, so that the fill's Retry finishes after it, rather than waiting for another
      // millisecond
      sql1(sql"UPDATE job SET created_at = created_at - INTERVAL 1 SECOND WHERE id = ${job.id}")
      def stale() = SourcePreview.staleness(JobJdbc.findById(job.id).get, round(r))
      val whileFailed = stale()
      // its Retry: queued again (finished_at cleared), then done
      sql1(sql"UPDATE job SET status = 'running', finished_at = NULL WHERE id = $fill")
      val whileRunning = stale()
      sql1(sql"UPDATE job SET status = 'done', finished_at = NOW(3) WHERE id = $fill")
      val whenDone = stale()
      (fill must beLessThan(job.id)) and (whileFailed must beEmpty) and
        (whileRunning === Seq(SourcePreview.Stale.Fill)) and (whenDone === Seq(SourcePreview.Stale.Fill))
    }

    "find a fill after more than a hundred later jobs of the round (no limit), not counting distributes" in {
      implicit val files: ExamplePages = new ExamplePages
      val (contest, jurors) = setUp(4)
      val r = service.createNewRound(newRound(contest, "Open"), jurors.map(_.getId)).getId
      val job =
        previews.start(proposed(round(r), identity), "all", Some(1L)).asInstanceOf[SourcePreviewService.Started].job
      def insert(mode: String) = DB.localTx(implicit s =>
        sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id,
        dedupe_key, status, params, state, finished_at) VALUES (${RoundDistributionHandler.Kind}, ${contest.getId}, 'round', $r,
        NULL, 'done', ${s"""{"mode": "$mode"}"""}, '{}', NOW(3))""".update())
      (1 to 101).foreach(_ => insert("distribute"))
      val afterDistributes = SourcePreview.staleness(JobJdbc.findById(job.id).get, round(r))
      insert("fill")
      val afterFill = SourcePreview.staleness(JobJdbc.findById(job.id).get, round(r))
      (afterDistributes must beEmpty) and (afterFill === Seq(SourcePreview.Stale.Fill))
    }
  }

  "a Retry" should {

    "be refused once a newer preview exists, and start again from the start otherwise" in {
      implicit val files: ExamplePages = new ExamplePages
      val (contest, jurors) = setUp(4)
      val r = service.createNewRound(newRound(contest, "Open"), jurors.map(_.getId)).getId
      val p = proposed(round(r), identity)
      val first = previews.start(p, "all", Some(1L)).asInstanceOf[SourcePreviewService.Started].job
      sql1(sql"UPDATE job SET status = 'failed' WHERE id = ${first.id}")
      val retried = scheduler.retry(first.id)
      sql1(sql"UPDATE job SET status = 'failed' WHERE id = ${first.id}")
      val second = previews.start(p, "all", Some(1L))
      sql1(sql"UPDATE job SET status = 'failed' WHERE id = ${first.id}")
      val refused = scheduler.retry(first.id)
      (retried.map(_.status) must beRight(JobStatus.Done)) and (second must beAnInstanceOf[
        SourcePreviewService.Started]) and
        (refused.left.map(_.messageKey) must beLeft(SourcePreview.SupersededKey))
    }
  }

  "a preview of a round with upload dates (V121)" should {
    "classify a file first uploaded outside its window as a removal, and a changed window change the settings hash [A-34]" in {
      implicit val files: ExamplePages = new ExamplePages
      val (contest, jurors) = setUp()
      val r = service.submit(newRound(contest, "R"), jurors.map(_.getId), None, review = true).round.getId
      val inside = Instant.parse("2026-05-10T12:00:00Z").toEpochMilli
      val early = Instant.parse("2026-04-10T12:00:00Z").toEpochMilli
      sql1(
        sql"UPDATE images SET first_upload_ms = $inside, first_upload_checked = TRUE WHERE page_id IN (${files(1L to 12L)})")
      sql1(sql"UPDATE images SET first_upload_ms = $early WHERE page_id = ${files(11)}")
      val kyiv = ZoneId.of("Europe/Kyiv")
      val may = UploadWindow.of(UploadWindow.Custom,
        LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31), kyiv)
      val april = UploadWindow.of(UploadWindow.Custom,
        LocalDate.of(2026, 4, 1), LocalDate.of(2026, 5, 31), kyiv)
      // the round's saved window, as a re-apply writes it
      DB.localTx(implicit s => Round.updateFilters(r, round(r).copy(uploadWindow = Some(may))))
      // a new contest file not checked yet: Added leaves it out, and the preview counts it (V121)
      addImages(contest, Seq(13L))
      val stored = round(r)
      val st = preview.computeAll(stored, proposed(stored, identity))
      def hash(w: Option[UploadWindow]) =
        SettingsHash.of(RoundService.canonicalSettings(stored.copy(uploadWindow = w), Nil, Some("all")))
      (stored.uploadWindow must beSome(may)) and (ids(st, Category.Unvoted) === Seq(11L)) and
        (ids(st, Category.Added) must not(contain(13L))) and (st.unchecked === 1L) and
        (ids(st, Category.Unchanged) must not(contain(11L))) and
        (hash(Some(may)) must not(beEqualTo(hash(Some(april))))) and
        (hash(Some(may)) must not(beEqualTo(hash(None)))) and
        (hash(Some(may)) === hash(Some(may)))
    }
  }
}
