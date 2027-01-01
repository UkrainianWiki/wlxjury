package services.distribution

import db.scalikejdbc._
import org.specs2.mutable.Specification
import play.api.libs.json.{JsObject, Json}
import scalikejdbc._
import services.jobs.{Job, JobJdbc, JobStatus, StepContext}
import services.{RoundService, TestRoundServices}
import testkit.TestData
import testkit.TestData.addContestFiles
import testkit.Unique
import ua.org.wikimedia.wlx.jury.cmd.DistributeImages
import ua.org.wikimedia.wlx.jury.cmd.InMemoryDistribution._
import ua.org.wikimedia.wlx.jury.{ContestJury, Image, Vote}

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable
import scala.util.Random

/** What [[RoundDistributionJobSpec]] and [[RoundDistributionJobLockSpec]] share: the test handler, whose chunks can
  * fail, crash, be slowed down or run a hook, and the fixture of contests, files, jurors and rounds of the example's
  * own (database-assigned ids, [[Unique.pageIds]]), read back by the round's id.
  */
trait RoundDistributionJobFixture extends TestDb { this: Specification =>

  /** The spec's session ([[testkit.DbSpecBase]]'s). */
  protected implicit val s: DBSession

  protected val di = new DistributeImages(ImageJdbc)

  /** A handler whose chunks can fail, be slowed down or "crash" (an exception the
    * scheduler doesn't catch, as if the JVM died mid-chunk), and which records whether
    * the watched rounds were active at each chunk.
    */
  protected class TestHandler(chunkRows: Int, watch: => Seq[Long] = Nil)
      extends RoundDistributionHandler(di, TestRoundServices.config(chunkRows), TestRoundServices.emptyCommons) {
    val chunks = new AtomicInteger()
    @volatile var failBeforeChunk: Option[Int] = None
    @volatile var failAfterInsertOfChunk: Option[Int] = None
    @volatile var crashAtChunk: Option[Int] = None
    @volatile var sleepMs = 0L

    /** Runs before the inserts of that chunk, in its transaction: another request's work, made on a thread of its own
      * by the spec that sets it ([[RoundDistributionJobLockSpec]]).
      */
    @volatile var atChunk: Option[(Int, () => Unit)] = None
    val watchedActive: mutable.Buffer[Boolean] = mutable.Buffer.empty

    override protected def beforeInsert(round: Round, images: Seq[Image])(implicit s: DBSession): Unit = {
      val n = chunks.incrementAndGet()
      watchedActive.synchronized(watchedActive ++= watch.flatMap(id => Round.findById(id).map(_.active)))
      if (sleepMs > 0) Thread.sleep(sleepMs)
      atChunk.filter(_._1 == n).foreach(c => c._2())
      if (crashAtChunk.contains(n)) { crashAtChunk = None; throw new InterruptedException("simulated crash") }
      if (failBeforeChunk.contains(n)) {
        failBeforeChunk = None; throw new RuntimeException(s"simulated failure in chunk $n")
      }
      atPage.filter { case (p, _) => images.exists(_.pageId == p) }.foreach { case (_, f) => atPage = None; f(s) }
      if (failBeforePage.exists(p => images.exists(_.pageId == p))) {
        failBeforePage = None; throw new RuntimeException(s"simulated failure in chunk $n")
      }
    }

    /** Fails the chunk that would add this file (once). */
    @volatile var failBeforePage: Option[Long] = None

    /** Runs, in its transaction, before the inserts of the chunk that would add this file (once). */
    @volatile var atPage: Option[(Long, DBSession => Unit)] = None

    /** Runs after a Retry's commit, before the resumed job's first step (once). */
    @volatile var afterRetry: Option[() => Unit] = None

    /** Runs before the job's preparation, after it was queued, and gives the job prepared (once). */
    @volatile var beforePrepare: Option[Job => Job] = None

    override def prepare(job: Job): Unit = {
      val prepared = beforePrepare.fold(job) { f => beforePrepare = None; f(job) }
      super.prepare(prepared)
    }

    override def onRetry(job: Job, ctx: StepContext): JsObject = {
      val state = super.onRetry(job, ctx)
      afterRetry.foreach { f => afterRetry = None; ctx.afterCommit(f()) }
      state
    }

    override protected def afterInsert(round: Round, rows: Seq[Vote])(implicit session: DBSession): Unit =
      if (failAfterInsertOfChunk.contains(chunks.get)) {
        failAfterInsertOfChunk = None
        throw new RuntimeException(s"simulated failure after the inserts of chunk ${chunks.get}")
      }
  }

  protected def inlineService(h: RoundDistributionHandler) = TestRoundServices.roundService(h)

  // ── fixture ────────────────────────────────────────────────────────────────

  /** Images `from`..`n` of their own, their page ids ascending in i ([[Unique.pageIds]]): two regions, sizes, a few
    * videos.
    */
  protected def images(n: Int, from: Int = 1): Seq[Image] = Unique.pageIds(n - from + 1).zip(from to n).map {
    case (id, i) =>
      val video = i % 7 == 0
      Image(id, if (video) s"File:Video$i.webm" else s"File:Image$i.jpg", None, None,
        width = if (i % 3 == 0) 4000 else 1000, height = if (i % 3 == 0) 3000 else 800,
        monumentId = Some(if (i % 2 == 0) s"12-345-$i" else s"14-101-$i"),
        size = Some(if (i % 5 == 0) 3 * 1024 * 1024 else 500 * 1024),
        mediaType = Some(if (video) "VIDEO" else "BITMAP"))
  }

  protected def setUp(n: Int, jurors: Int): (ContestJury, Seq[Image], Seq[User]) = {
    implicit val contest: ContestJury = newContest()
    val imgs = images(n)
    addContestFiles(contest.getId, imgs)
    (contest, imgs, createUsers("jury", (1 to jurors): _*).sortBy(_.getId))
  }

  protected def newRound(contest: ContestJury, name: String, distribution: Int = 1, rates: Rates = Round.binaryRound) =
    Round(None, 0, Some(name), contest.getId, distribution = distribution, rates = rates, active = true)

  /** A previous round with every image to every juror, and random rates; with `worst`, a rated
    * round with the worst mark, its rates from -1 (✗) up.
    */
  protected def ratedRound(contest: ContestJury, jurors: Seq[User], rates: Rates, seed: Int, name: String,
      worst: Boolean = false): Round = {
    val round =
      TestData.insertRound(Round(None, 1, Some(name), contest.getId, rates = rates, active = true, worstMark = worst))
    TestData.addRoundUsers(round, jurors.map(u => RoundUser(round.getId, u.getId, "jury", active = true)))
    di.distributeImages(round, jurors, Nil)
    val random = new Random(seed)
    val votes = VoteJdbc.byRound(round.getId).map { s =>
      val rate =
        if (rates == Round.binaryRound) random.nextInt(3) - 1
        else if (worst) random.nextInt(rates.maxRate + 2) - 1
        else random.nextInt(rates.maxRate + 1)
      Seq(rate, s.pageId, s.juryId, round.getId)
    }
    // one batch in one transaction: VoteJdbc.rate per vote was ~1400 autocommits (9 s)
    val c = VoteJdbc.column
    DB.localTx { implicit s =>
      withSQL {
        update(VoteJdbc).set(c.rate -> sqls.?)
          .where.eq(c.pageId, sqls.?).and.eq(c.juryId, sqls.?).and.eq(c.roundId, sqls.?)
      }.batch(votes: _*).apply()
    }
    round
  }

  /** The round's files `in` it (round_image): a fill adds them with no votes, its distribute gives
    * them out (P3); after both, those with votes.
    */
  protected def pageIds(roundId: Long): Set[Long] =
    RoundImageJdbc.byRound(roundId).filter(_.status == "in").map(_.pageId).toSet

  /** The round's distribution jobs, oldest first: a fill and the distribute it queued (D4), ... */
  protected def jobsOf(roundId: Long): Seq[Job] =
    sql"SELECT id FROM job WHERE subject_type = 'round' AND subject_id = $roundId ORDER BY id"
      .map(_.long(1)).list().flatMap(JobJdbc.findById(_))

  /** A file leaves the round (its votes and its round_image row, as VoteJdbc.removeImage takes them). */
  protected def removeFromRound(roundId: Long, pageId: Long): Unit = {
    sql"DELETE FROM vote WHERE round_id = $roundId AND page_id = $pageId".update()
    sql"DELETE FROM round_image WHERE round_id = $roundId AND page_id = $pageId".update()
  }

  /** A round created with 20 files, then 6 more (`more`, page ids above theirs) added to the contest's category, for
    * "Distribute new files" (3 files a chunk).
    */
  protected def newFilesRound() = {
    val (contest, imgs, jurors) = setUp(20, 3)
    val h = new TestHandler(chunkRows = 3)
    val service = inlineService(h)
    val roundId = service.createNewRound(newRound(contest, "R1"), jurors.map(_.getId)).getId
    jobOf(roundId).status === JobStatus.Done
    val more = moreFiles(6)
    addContestFiles(contest.getId, more)
    (contest, imgs, jurors, h, service, roundId, more)
  }

  /** `n` files of their own, `File:More<i>.jpg` of monument `12-345-<100 + i>` (unless `monuments` is false), their page
    * ids above those of the files made before.
    */
  protected def moreFiles(n: Int, monuments: Boolean = true): Seq[Image] = Unique.pageIds(n).zip(101 to 100 + n).map {
    case (id, i) => Image(id, s"File:More$i.jpg", None, None, 800, 600, Option.when(monuments)(s"12-345-$i"))
  }

  /** A checked list source of the round, its files eligible. */
  protected def listSource(round: Round, contest: ContestJury, by: User, files: Seq[Image]): Long = {
    val source = sql"""INSERT INTO round_source (round_id, contest_id, checked_by, mode)
          VALUES (${round.getId}, ${contest.getId}, ${by.getId}, 'list')""".updateAndReturnGeneratedKey()
    files.foreach { image =>
      val info = Json.stringify(Json.toJson(image)(RoundSourceSnapshot.imageFormat))
      sql"""INSERT INTO round_source_file (source_id, page_id, checked_title, checked_info, disposition)
            VALUES ($source, ${image.pageId}, ${image.title}, $info, 'eligible')""".update()
    }
    source
  }

  protected def jobOf(roundId: Long) = {
    val latest =
      JobJdbc.latestBySubjects(RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType, Seq(roundId))
    latest(roundId)
  }

  protected def stateOf(roundId: Long) = RoundDistributionHandler.stateOf(jobOf(roundId))

  /** For distribution x: the image at position i (by page id) has jurors (i + j) % n. */
  protected def rotationHolds(roundId: Long, jurors: Seq[User], x: Int) = {
    val rows = VoteJdbc.byRound(roundId)
    val byImage = rows.groupBy(_.pageId).toSeq.sortBy(_._1)
    byImage.zipWithIndex.forall { case ((_, sel), i) =>
      sel.map(_.juryId).toSet == (0 until x).map(j => jurors((i + j) % jurors.size).getId).toSet
    }
  }
}
