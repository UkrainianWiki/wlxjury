package services.distribution

import db.scalikejdbc._
import org.intracer.wmua.cmd.DistributeImages
import org.intracer.wmua.{ContestJury, Image}
import org.specs2.matcher.MatchResult
import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAll, BeforeEach}
import scalikejdbc._
import services.jobs.{Job, JobJdbc, JobScheduler, JobStatus}
import services.{RoundService, TestRoundServices}

/** The source preview of a round (R2b, docs/plans/2026-11-30-round-source-preview.md §8): parity with a
  * re-apply as the oracle (its three stated differences each asserted), legacy rows judged by today's
  * rules (decision 1), the round untouched by a preview, the fingerprint (matches and the stale
  * signals), the gate and the Retry. Jobs run inline; truncation, not AutoRollback.
  */
class SourcePreviewSpec extends Specification with TestDb with BeforeAll with BeforeEach {

  sequential

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()

  import SourcePreview.Category

  /** Files 1-4 small (0.8 Mpx), 5 and up large (6 Mpx); file 12 by the contest's board member. */
  private def images(ids: Seq[Long]): Seq[Image] =
    ids.map(i => Image(i, s"File:Image$i.jpg", None, None, if (i <= 4) 1000 else 3000, if (i <= 4) 800 else 2000,
      Some(s"14-101-$i"), author = Option.when(i == 12)("Board member")))

  /** Images 1..n in the contest's category, three jurors, a board member (a conflict of interest). */
  private def setUp(n: Int = 12): (ContestJury, Seq[User]) = {
    implicit val contest: ContestJury = createContests(10).head
    addImages(contest, (1 to n).map(_.toLong))
    User.create(User("Board", "board@example.com", None, Set(User.BOARD_ROLE), Some("h"), contest.id,
      wikiAccount = Some("Board_member")))
    (contest, createUsers("jury", 1, 2, 3).sortBy(_.getId))
  }

  private def addImages(contest: ContestJury, ids: Seq[Long]): Unit = {
    val imgs = images(ids)
    imageDao.batchInsert(imgs)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, imgs)
  }

  private def newRound(contest: ContestJury, name: String) =
    Round(None, 0, Some(name), contest.getId, active = true)

  private def round(id: Long): Round = roundDao.findById(id).get
  private def rows(roundId: Long): Seq[(Long, String, String)] =
    RoundImageJdbc.byRound(roundId).map(r => (r.pageId, r.status, r.addedHow))
  private def sql1(statement: SQL[Nothing, NoExtractor]): Unit = DB.autoCommit(implicit s => statement.update(): Unit)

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
    * and a round `x` holding file 10, which the edit leaves out.
    */
  private def decorate(r: Long, contest: ContestJury): Long = {
    sql1(sql"UPDATE round_image SET added_how = 'list' WHERE round_id = $r AND page_id = 1")
    sql1(sql"UPDATE round_image SET added_how = 'manual' WHERE round_id = $r AND page_id = 5")
    sql1(sql"UPDATE round_image SET status = 'dq', dq_code = 'manual', dq_at = NOW(3) WHERE round_id = $r AND page_id = 6")
    sql1(sql"UPDATE round_image SET added_how = 'legacy', added_by_job_id = NULL WHERE round_id = $r AND page_id = 7")
    sql1(sql"UPDATE round_image SET status = 'deleted' WHERE round_id = $r AND page_id = 8")
    sql1(sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id = 9")
    DB.localTx(implicit s => Round.writeExcludeCoi(r, excludeCoi = true))
    val x = roundDao.create(Round(None, 99, Some("X"), contest.getId, active = false)).getId
    DB.localTx { implicit s =>
      RoundWrites.lock(Seq(x))
      RoundImageJdbc.addFilled(x, Seq(10L), RoundImageJdbc.Origin(RoundImageJdbc.AddedHow.Manual, None))
    }
    x
  }

  /** The preview of `edit` on round `r` against a re-apply of it (the oracle): the files the re-apply
    * adds are the preview's added ones; those it prunes are the unvoted removals without the legacy
    * and repair rows (decision 1), plus the prunable rows the preview counts as deleted on Commons or
    * as conflicts of interest.
    */
  private def parity(r: Long, edit: Round => Round): (SourcePreview.State, MatchResult[Any]) = {
    val stored = round(r)
    val before = rows(r)
    val st = preview.computeAll(stored, proposed(stored, edit))
    val started = service.reapplyFilters(edit(stored), Some(1L))
    val after = rows(r)
    val added = after.map(_._1).toSet -- before.map(_._1)
    val pruned = before.map(_._1).toSet -- after.map(_._1)
    val prunable = before.filter(r => r._2 == "in" && RoundImageJdbc.Prunable.contains(r._3)).map(_._1).toSet
    val older = before.filter(r => SourcePreview.olderRow(r._3)).map(_._1).toSet
    val expected = (st.diff.ids(Category.Unvoted).toSet -- older) ++
      (st.diff.ids(Category.Deleted).toSet & prunable) ++ (st.diff.ids(Category.Coi).toSet & prunable)
    (st, (started must beAnInstanceOf[RoundService.ReviewDistribution.Started]) and
      (added aka "added by the re-apply" must_== st.diff.ids(Category.Added).toSet) and
      (pruned aka "pruned by the re-apply" must_== expected))
  }

  private def ids(st: SourcePreview.State, c: String): Seq[Long] = st.diff.ids(c)

  "a preview, with re-apply as the oracle" should {

    "match it on all contest files, with each stated difference (deleted image, conflict of interest)" in {
      val (contest, jurors) = setUp()
      val r = service.submit(newRound(contest, "R"), jurors.map(_.getId), None, review = true).round.getId
      val x = decorate(r, contest)
      addImages(contest, Seq(13L))
      val (st, matched) = parity(r, _.copy(minMpx = Some(1), excludeRounds = Seq(x)))
      matched and
        (ids(st, Category.Added) === Seq(13L)) and
        (ids(st, Category.Unvoted) === Seq(2L, 3L, 4L, 10L)) and (ids(st, Category.Voted) must beEmpty) and
        (ids(st, Category.Exceptions) === Seq(1L, 5L)) and (ids(st, Category.ExceptionsNotMatching) === Seq(1L)) and
        (ids(st, Category.Dq) === Seq(6L)) and (ids(st, Category.DqPassing) === Seq(6L)) and
        (ids(st, Category.Deleted) === Seq(8L, 9L)) and (ids(st, Category.Coi) === Seq(12L)) and
        (st.diff.count(Category.Unchanged) === 2L) and (ids(st, Category.Unchanged) must beEmpty) and
        // the image marked deleted and the conflict of interest: pruned by the re-apply, none of the preview's removals
        (rows(r).map(_._1) must not(contain(9L))) and (rows(r).map(_._1) must not(contain(12L))) and
        (st.before === 10L) and (st.afterKept === 10L - 4 + 1) and (st.afterDisqualified === st.afterKept)
    }

    "match it on previous rounds, without and with a vote filter" in {
      val (contest, jurors) = setUp()
      val prev = service.createNewRound(newRound(contest, "Prev").copy(rates = Round.binaryRound), jurors.map(_.getId)).getId
      // files 7-12: one yes; 1-6: all no
      for (p <- 1L to 12L; (j, k) <- jurors.zipWithIndex) VoteJdbc.rate(p, j.getId, prev, if (p >= 7 && k == 0) 1 else -1)
      val r = service.submit(newRound(contest, "R").copy(previous = Some(prev.toString)), jurors.map(_.getId), None,
        review = true).round.getId
      val x = decorate(r, contest)
      val (plain, plainMatched) = parity(r, _.copy(minMpx = Some(1), excludeRounds = Seq(x)))
      val (filtered, filteredMatched) = parity(r, _.copy(prevSelectedBy = Some(1)))
      plainMatched and filteredMatched and
        (ids(plain, Category.Unvoted) === Seq(2L, 3L, 4L, 10L)) and (ids(plain, Category.Coi) === Seq(12L)) and
        // selected by at least one: 5 and 6's rows (by hand, disqualified) no longer match; 1 is a list's
        (ids(filtered, Category.ExceptionsNotMatching) === Seq(1L, 5L)) and (ids(filtered, Category.DqPassing) must beEmpty)
    }

    "match it on a yes/no top-N, the disqualified file's place refilled (D17), as its own sub-count" in {
      val (contest, jurors) = setUp(6)
      val prev = service.createNewRound(newRound(contest, "Prev").copy(rates = Round.binaryRound), jurors.map(_.getId)).getId
      val yes = Map(6L -> 3, 5L -> 2, 4L -> 1)
      for (p <- 1L to 6L; (j, k) <- jurors.zipWithIndex) VoteJdbc.rate(p, j.getId, prev, if (k < yes.getOrElse(p, 0)) 1 else -1)
      val r = service.submit(newRound(contest, "Top").copy(previous = Some(prev.toString), topImages = Some(2)),
        jurors.map(_.getId), None, review = true).round.getId
      sql1(sql"UPDATE round_image SET status = 'dq', dq_code = 'manual', dq_at = NOW(3) WHERE round_id = $r AND page_id = 6")
      val noOp = preview.computeAll(round(r), proposed(round(r), identity))
      val countNew = distribution.countNew(r)
      val (st, matched) = parity(r, identity)
      matched and (ids(st, Category.Added) === Seq(4L)) and (ids(st, Category.AddedReplacing) === Seq(4L)) and
        (countNew === 0L) and (noOp.diff.count(Category.Added) === countNew + noOp.diff.count(Category.AddedReplacing)) and
        (ids(st, Category.Dq) === Seq(6L)) and (ids(st, Category.DqPassing) must beEmpty) and
        (ids(st, Category.Unvoted) must beEmpty)
    }

    "match it on a rated top-N" in {
      val (contest, jurors) = setUp(6)
      val prev = service.createNewRound(newRound(contest, "Prev").copy(rates = Round.ratesById(5)), jurors.map(_.getId)).getId
      for (p <- 1L to 6L; j <- jurors) VoteJdbc.rate(p, j.getId, prev, p.toInt % 5 + 1)
      val r = service.submit(newRound(contest, "Top").copy(previous = Some(prev.toString), topImages = Some(3)),
        jurors.map(_.getId), None, review = true).round.getId
      val (st, matched) = parity(r, _.copy(topImages = Some(2)))
      matched and (st.diff.count(Category.Unvoted) === 1L) and (st.diff.count(Category.Added) === 0L)
    }

    "match it on a category source" in {
      implicit val contest: ContestJury = createContests(10).head
      addImages(contest, (1L to 8L))
      val jurors = createUsers("jury", 1, 2).sortBy(_.getId)
      val categories = new DistributeImages(ImageJdbc) {
        override def categoryFileIds(category: Option[String]): Iterable[Long] = category match {
          case Some("Category:A") => Seq(1L, 2L, 5L, 6L, 7L)
          case Some("Category:B") => Seq(5L, 6L, 7L, 8L)
          case _                  => Nil
        }
      }
      val handler = TestRoundServices.handler(chunkRows = 2, distributeImages = categories)
      val own = TestRoundServices.roundService(handler)
      val handlerPreview = new RoundSourcePreviewHandler(handler)
      val r = own.submit(newRound(contest, "Cat").copy(category = Some("Category:A")), jurors.map(_.getId), None,
        review = true).round.getId
      val stored = round(r)
      val edit = (x: Round) => x.copy(category = Some("Category:B"))
      val st = handlerPreview.computeAll(stored, proposed(stored, edit))
      own.reapplyFilters(edit(stored), Some(1L))
      (ids(st, Category.Added) === Seq(8L)) and (ids(st, Category.Unvoted) === Seq(1L, 2L)) and
        (rows(r).map(_._1) === Seq(5L, 6L, 7L, 8L))
    }
  }

  "an older row (decision 1)" should {

    "be an unvoted removal when it fails today's rules, even in a no-op preview; a re-apply keeps it" in {
      val (contest, jurors) = setUp(6)
      val r = service.submit(newRound(contest, "R").copy(minMpx = Some(1)), jurors.map(_.getId), None, review = true).round.getId
      // file 2 (small) in the round from before V84: it never passed the round's filter
      DB.localTx { implicit s =>
        RoundWrites.lock(Seq(r))
        RoundImageJdbc.addFilled(r, Seq(2L), RoundImageJdbc.Origin(RoundImageJdbc.AddedHow.Legacy, None))
      }
      val (st, matched) = parity(r, identity)
      matched and (ids(st, Category.Unvoted) === Seq(2L)) and (ids(st, Category.Added) must beEmpty) and
        (rows(r).map(_._1) must contain(2L))
    }
  }

  "a preview of a distributed round" should {

    def distributed(): (ContestJury, Seq[User], Long) = {
      val (contest, jurors) = setUp(8)
      val r = service.createNewRound(newRound(contest, "Open"), jurors.map(_.getId)).getId
      (contest, jurors, r)
    }

    def snapshot(r: Long, prev: Seq[Long]) = DB.readOnly { implicit s =>
      (rows(r), VoteJdbc.byRound(r).map(v => (v.pageId, v.juryId, v.rate)).sortBy(identity),
        sql"SELECT COUNT(*) FROM vote_aside WHERE round_id = $r".map(_.long(1)).single(),
        round(r), prev.map(p => round(p).freezeCount), DistributionSource.currentSource(r),
        sql"SELECT COUNT(*) FROM contest_change".map(_.long(1)).single(),
        JobJdbc.latestBySubjects(RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType, Seq(r)).get(r).map(_.id))
    }

    "classify voted and unvoted removals, and leave everything untouched" in {
      val (_, jurors, r) = distributed()
      // 1: a vote; the other files: open tasks only (rate 0)
      VoteJdbc.rate(1L, jurors.head.getId, r, 1)
      val before = snapshot(r, Nil)
      val started = previews.start(proposed(round(r), _.copy(minMpx = Some(1))), "all", Some(1L))
      val job = started.asInstanceOf[SourcePreviewService.Started].job
      val done = JobJdbc.findById(job.id).get
      val st = SourcePreview.stateOf(done)
      (done.status === JobStatus.Done) and (snapshot(r, Nil) === before) and
        (ids(st, Category.Voted) === Seq(1L)) and (ids(st, Category.Unvoted) === Seq(2L, 3L, 4L)) and
        (st.afterKept === 8L - 3) and (st.afterDisqualified === 8L - 4) and
        (st.fingerprint.map(_.jobId) === Some(Some(job.id))) and
        (SourcePreview.staleness(done, round(r)) must beEmpty) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "be refused while a round-key job is active, show the running preview, and cancel an earlier failed one" in {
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
      val (contest, jurors) = setUp(4)
      val inReview = service.submit(newRound(contest, "Review"), jurors.map(_.getId), None, review = true).round.getId
      val open = service.createNewRound(newRound(contest, "Open"), jurors.map(_.getId)).getId
      val p = proposed(round(open), identity)
      val refusedReview = previews.start(proposed(round(inReview), identity), "all", Some(1L))
      DB.localTx(implicit s => Round.setStatus(open, Round.Status.Cancelled, None))
      val refusedCancelled = previews.start(p, "all", Some(1L))
      (refusedReview === SourcePreviewService.NotEditable) and (refusedCancelled === SourcePreviewService.NotEditable) and
        (JobJdbc.latestBySubjects(SourcePreview.Kind, SourcePreview.SubjectType, Seq(inReview, open)) must beEmpty)
    }
  }

  "the fingerprint" should {

    "match only with the same removals: a vote on an unvoted removal breaks it, a vote on an unchanged file or a new file does not" in {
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
      VoteJdbc.rate(6L, jurors.head.getId, r, 1)
      val afterUnchangedVote = SourcePreview.matches(fp, now())
      addImages(contest, Seq(9L))
      val afterNewFile = SourcePreview.matches(fp, now())
      VoteJdbc.rate(2L, jurors.head.getId, r, 1)
      val afterRemovalVote = SourcePreview.matches(fp, now())
      (afterUnchangedVote must beTrue) and (afterNewFile must beTrue) and (afterRemovalVote must beFalse) and
        (SourcePreview.matches(fp, fp.copy(baseSettings = "other")) must beFalse)
    }

    "keep digests order- and window-independent" in {
      val ids = Seq(5L, 1L, 99L, 7L)
      (SourcePreview.Digest.of(ids) === SourcePreview.Digest.of(ids.reverse)) and
        (SourcePreview.Diff().add(Category.Added, ids.take(2)).add(Category.Added, ids.drop(2)).digest(Category.Added) ===
          SourcePreview.Digest.of(ids)) and
        (SourcePreview.Digest.of(Seq(1L, 2L)) !== SourcePreview.Digest.of(Seq(3L)))
    }

    "mark the page out of date for a fill, a newer preview, a settings change or a round no longer distributed; " +
      "not for a distribute or a move between active and paused" in {
      val (contest, jurors) = setUp(8)
      val r = service.createNewRound(newRound(contest, "Open"), jurors.map(_.getId)).getId
      val p = proposed(round(r), _.copy(minMpx = Some(1)))
      def started(): Job = JobJdbc.findById(previews.start(p, "all", Some(1L)).asInstanceOf[SourcePreviewService.Started].job.id).get
      val job = started()
      def stale(j: Job) = SourcePreview.staleness(j, round(r))
      val fresh = stale(job)
      DB.localTx(implicit s => sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key, status, params, state)
        VALUES (${RoundDistributionHandler.Kind}, ${contest.getId}, 'round', $r, NULL, 'done', '{"mode": "distribute"}', '{}')""".update())
      val afterDistribute = stale(job)
      DB.localTx(implicit s => Round.setStatus(r, Round.Status.Paused, None))
      val afterPause = stale(job)
      DB.localTx(implicit s => sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key, status, params, state)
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
        (stale(newer) must contain(SourcePreview.Stale.NotDistributed)) and (stale(newer) must not(contain(SourcePreview.Stale.Newer)))
    }
  }

  "a Retry" should {

    "be refused once a newer preview exists, and start again from the start otherwise" in {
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
      (retried.map(_.status) must beRight(JobStatus.Done)) and (second must beAnInstanceOf[SourcePreviewService.Started]) and
        (refused.left.map(_.messageKey) must beLeft(SourcePreview.SupersededKey))
    }
  }
}
