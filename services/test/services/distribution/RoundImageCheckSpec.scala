package services.distribution

import db.scalikejdbc._
import play.api.libs.json.Json
import scalikejdbc._
import services.TestRoundServices
import services.jobs.{Job, JobJdbc, JobStatus, NewJob}
import services.jobs.{StepContext, StepResult}
import testkit.CleanTablesEachExample
import testkit.TestData
import testkit.Unique
import testkit.{DbSpec, SerialGroup}
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

import scala.collection.mutable.Buffer

/** The round_image_check job (RoundImageCheckHandler): drift injected by raw SQL, as an older
  * release or a hand edit would leave it, repaired window by window; what it can't repair
  * reported; criteria rates of no vote archived; a round being distributed left out.
  */
class RoundImageCheckSpec extends DbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "runs the round-images check of every round and asserts on every round's rows"

  override protected def cleanTablesReason: String =
    "the check of every round (one root-wide job) repairs and reports every round and archives every rate of no vote: the examples count its report whole"

  // windows of 3 rows: several per round
  private val handler = new RoundImageCheckHandler(windowRows = 3, orphanWindow = 2)
  private val distribution = TestRoundServices.handler()
  private val scheduler = TestRoundServices.inlineScheduler(handler, distribution)

  private def exec(statement: SQLSyntax): Unit = sql"$statement".update(): Unit

  private def run(job: NewJob): Job = {
    val queued = DB.localTx(implicit s => scheduler.enqueue(job)).toOption.get
    scheduler.started(queued.id)
    JobJdbc.findById(queued.id).get
  }

  private def details(job: Job) = handler.details(job)

  /** What [[setUp]] made: the contest, its two rounds, its two jurors' ids and the page ids of files 1 to 14, ascending
    * (13 and 14 inserted by [[drift]] only).
    */
  private case class Fixture(contestId: Long, r1: Long, r2: Long, j1: Long, j2: Long, pages: Seq[Long]) {

    /** File i's page id. */
    def page(i: Int): Long = pages(i - 1)
  }

  /** Images 1-12, two rounds of two jurors: round 1 all twelve, round 2 images 1-4. */
  private def setUp(): Fixture = {
    implicit val contest: ContestJury = newContest()
    val r1 = TestData.insertRound(Round(None, 1, None, contest.getId, active = true)).getId
    val r2 = TestData.insertRound(Round(None, 2, None, contest.getId, active = true)).getId
    val Seq(j1, j2) = createUsers("jury", 1, 2).map(_.getId)
    val pages = Unique.pageIds(14)
    val images = (1 to 12).map(i => Image(pages(i - 1), s"File:Image$i.jpg", None, None, 640, 480, Some(s"07-101-$i")))
    TestData.insertImages(images)
    for (p <- pages.take(12); j <- Seq(j1, j2)) TestData.insertVote(p, rate = 1, juryId = j, roundId = r1)
    for (p <- pages.take(4)) TestData.insertVote(p, rate = 1, juryId = j1, roundId = r2)
    Fixture(contest.getId, r1, r2, j1, j2, pages)
  }

  /** What an older release would leave in round 1: votes added (files 13, 14), moved aside
    * (file 5, deleted on Commons) and deleted (file 6), without round_image; a row of no votes (file 7), a
    * stale monument id (file 8), a 'deleted' row of a file restored by hand (file 9); and a
    * criteria rate of no vote (votes 99998 and 99999: none, below the ids the database assigns).
    */
  private def drift(f: Fixture): Unit = {
    import f.{j1, page, r1}
    TestData.insertImages(
      Seq(13, 14).map(i => Image(page(i), s"File:Image$i.jpg", None, None, 640, 480, Some(s"46-101-$i"))))
    exec(
      sqls"INSERT INTO vote (page_id, jury_id, round_id, rate) VALUES (${page(13)}, $j1, $r1, 0), (${page(14)}, $j1, $r1, 0)")
    exec(sqls"INSERT INTO vote_aside SELECT * FROM vote WHERE round_id = $r1 AND page_id IN (${page(5)}, ${page(9)})")
    exec(sqls"DELETE FROM vote WHERE round_id = $r1 AND page_id IN (${page(5)}, ${page(6)}, ${page(7)}, ${page(9)})")
    exec(sqls"INSERT INTO vote (page_id, jury_id, round_id, rate) VALUES (${page(7)}, $j1, $r1, 0)")
    exec(sqls"DELETE FROM vote WHERE round_id = $r1 AND page_id = ${page(7)}")
    exec(sqls"UPDATE images SET monument_id = '80-361-0008' WHERE page_id = ${page(8)}")
    exec(sqls"UPDATE images SET deleted_at = NOW(3) WHERE page_id = ${page(5)}")
    exec(sqls"UPDATE round_image SET status = 'deleted' WHERE round_id = $r1 AND page_id = ${page(9)}")
    exec(sqls"INSERT INTO criteria_rate (vote_id, criterion_id, rate) VALUES (99998, 6, 3), (99999, 7, 2)")
  }

  "the round_image_check job" should {

    "repair every round's drift, keep rows of no votes (P3-1), report a 'deleted' row of a file not marked deleted, archive rates of no vote" in {
      val root = TestData.createRoot() // who queues the job: its created_by only (the controller checks roles)
      val f = setUp()
      import f.{page, r1, r2}
      drift(f)
      val before = RoundImageInvariants.all().map(v => v.invariant -> v.pageId)
      val job = run(RoundImageCheckHandler.allJob(root))
      val d = details(job)
      val after = RoundImageInvariants.all().map(v => v.invariant -> v.pageId)
      (before must containAllOf(Seq(1 -> page(13), 1 -> page(14), 2 -> page(5), 6 -> page(8), 4 -> page(9)))) and
        (job.status === JobStatus.Done) and
        // 13, 14 added; 5 and 9 'deleted'... 9 was 'deleted' already, 5 now; 6, 7 kept (no votes:
        // a file filled and not distributed yet, P3-1); 8's monument id
        ((d \ "added").as[Long] === 2L) and ((d \ "statusFixed").as[Long] === 1L) and ((d \ "removed").as[
          Long] === 0L) and
        ((d \ "monumentFixed").as[Long] === 1L) and ((d \ "notMarkedDeleted").as[Long] === 1L) and
        ((d \ "orphansArchived").as[Long] === 2L) and ((d \ "rounds").as[Long] === 2L) and
        ((d \ "drift").as[Seq[String]].size === 1) and
        (after === Seq(4 -> page(9))) and
        (RoundImageJdbc.find(r1, page(13)).map(r => (r.status, r.addedHow, r.addedByJobId, r.region)) ===
          Some(("in", "repair", Some(job.id), Some("46")))) and
        (RoundImageJdbc.find(r1, page(5)).map(_.status) === Some("deleted")) and
        (Seq(page(6), page(7)).map(file => RoundImageJdbc.find(r1, file).map(_.status)) === Seq(Some("in"),
          Some("in"))) and
        (RoundImageJdbc.byRound(r2).size === 4) and
        (sql"SELECT vote_id, criteria, rate, reason FROM criteria_rate_orphan ORDER BY vote_id"
          .map(rs => (rs.long(1), rs.long(2), rs.int(3), rs.string(4))).list() ===
          List((99998L, 6L, 3, "orphan"), (99999L, 7L, 2, "orphan")))
    }

    "find nothing to do on a clean database, and nothing twice" in {
      val root = TestData.createRoot() // who queues the job: its created_by only (the controller checks roles)
      drift(setUp())
      run(RoundImageCheckHandler.allJob(root))
      val second = details(run(RoundImageCheckHandler.allJob(root)))
      Seq("added", "statusFixed", "removed", "monumentFixed", "orphansArchived").map(k => (second \ k).as[Long]) ===
        Seq(0L, 0L, 0L, 0L, 0L)
    }

    "check only its own round" in {
      val root = TestData.createRoot() // who queues the job: its created_by only (the controller checks roles)
      val f = setUp()
      import f.{r1, r2}
      drift(f)
      exec(sqls"DELETE FROM round_image WHERE round_id = $r2 AND page_id = ${f.page(1)}")
      val d = details(run(RoundImageCheckHandler.roundJob(r2, f.contestId, root)))
      ((d \ "added").as[Long] === 1L) and ((d \ "rounds").as[Long] === 1L) and
        (RoundImageInvariants.violations(r2) must beEmpty) and
        (RoundImageInvariants.violations(r1) must not(beEmpty)) and
        ((d \ "orphansArchived").as[Long] === 0L)
    }

    // each rate of no vote is up to five statements of its own (VoteJdbc.archiveOrphanRates), so a step takes a
    // bounded number of them (db practices §5.5): 600 rates of 600 votes that are in neither table, the windows as
    // in production
    "archive at most OrphanBatch rates of no vote a step, and all of them in the end" in {
      val root = TestData.createRoot() // who queues the job: its created_by only (the controller checks roles)
      val f = setUp()
      // votes 900001 to 900600: none, below the ids the database assigns
      exec(sqls"INSERT INTO criteria_rate (vote_id, criterion_id, rate) SELECT 900000 + seq, 6, 3 FROM seq_1_to_600")
      // a vote's own rate in the same window: left
      exec(sqls"""INSERT INTO criteria_rate (vote_id, criterion_id, rate)
                  SELECT id, 6, 3 FROM vote WHERE round_id = ${f.r1} ORDER BY id LIMIT 1""")
      val steps = Buffer.empty[(Long, Long)] // rates archived, milliseconds
      val bounded = new RoundImageCheckHandler(RoundImageCheckHandler.WindowRows, RoundImageCheckHandler.OrphanWindow) {
        override def step(job: Job, ctx: StepContext): StepResult = {
          val before = RoundImageCheckHandler.stateOf(job)
          val t0 = System.nanoTime()
          val result = super.step(job, ctx)
          val after = result match {
            case c: StepResult.Continue => c.state.validate[ImageCheckState].asOpt
            case d: StepResult.Done     => d.state.validate[ImageCheckState].asOpt
            case _                      => None
          }
          if (before.phase == RoundImageCheckHandler.Phase.Orphans)
            steps += ((after.fold(0L)(_.orphansArchived - before.orphansArchived), (System.nanoTime() - t0) / 1000000))
          result
        }
      }
      val scheduler = TestRoundServices.inlineScheduler(bounded, distribution)
      val queued = DB.localTx(implicit s => scheduler.enqueue(RoundImageCheckHandler.allJob(root))).toOption.get
      scheduler.started(queued.id)
      val job = JobJdbc.findById(queued.id).get
      // the measure of the worst step, for the record (db practices §5.5b): never asserted
      println(
        s"round_image_check: ${steps.count(_._1 > 0)} steps archived rates of no vote, at most ${steps.map(_._1).max} " +
          s"a step; the slowest took ${steps.map(_._2).max} ms"
      )
      (job.status === JobStatus.Done) and ((bounded.details(job) \ "orphansArchived").as[Long] === 600L) and
        (steps.map(_._1).max === RoundImageCheckHandler.OrphanBatch.toLong) and
        (steps.map(_._1).filter(_ > 0).toSeq === Seq(250L, 250L, 100L)) and
        (sql"SELECT COUNT(*) FROM criteria_rate".map(_.int(1)).single() must beSome(1))
    }

    "leave out a round whose distribution is queued or running" in {
      val root = TestData.createRoot() // who queues the job: its created_by only (the controller checks roles)
      val f = setUp()
      import f.{r1, r2}
      drift(f)
      DB.localTx(implicit s =>
        scheduler.enqueue(NewJob(kind = RoundDistributionHandler.Kind, contestId = Some(f.contestId),
          subjectType = Some("round"), subjectId = Some(r1), dedupeKey = Some(RoundDistributionHandler.dedupeKey(r1)),
          params = Json.obj("roundId" -> r1))))
      val d = details(run(RoundImageCheckHandler.allJob(root)))
      ((d \ "skipped").as[Seq[Long]] === Seq(r1)) and ((d \ "rounds").as[Long] === 1L) and
        (RoundImageInvariants.violations(r1) must not(beEmpty)) and (RoundImageInvariants.violations(r2) must beEmpty)
    }
  }
}
