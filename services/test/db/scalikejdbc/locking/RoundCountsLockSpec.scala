package db.scalikejdbc
package locking

import db.scalikejdbc.RoundCounts.{Counts, RecountStep}
import scalikejdbc._
import services.counts.RoundCountsRecompute
import services.distribution.RoundDistributionHandler
import testkit.TestData
import testkit.Unique
import testkit.{DbSpec, SerialGroup}
import ua.org.wikimedia.wlx.jury.{ContestJury, CriteriaRate, Image, Vote}

import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.jdk.CollectionConverters._
import scala.util.Random
import scala.util.Try

/** The recompute against juror votes (P2a, V89; docs/plans/2026-11-02-round-images-two-step.md
  * §16): a window waits for a vote that has marked its file, then reads it; a vote waits for a
  * window holding its file's entry, and leaves its mark for the next pass; and 20 jurors voting
  * on one file while the recompute runs lose no vote (invariant 5 afterwards), with no failure
  * beyond the deadlocks the vote's retry absorbs. Waits observed in INNODB_TRX (no sleeps).
  */
class RoundCountsLockSpec extends DbSpec with SerialGroup {
  override protected def serialReason: String =
    "runs DDL or locks tables, swaps the JVM's default pool, waits on another transaction's locks, seen as root, opens a connection outside the pools and runs its work on threads of its own"

  /** The rating a vote's page showed, which every vote names: its round's, a yes/no round here (`Round`'s default). */
  private val PageRates = Round.binaryRound.id

  private val recompute = new RoundCountsRecompute(RoundCountsRecompute.Settings(background = false, window = 2))

  private def withPool[A](threads: Int = 2)(body: ExecutionContext => A): A = {
    val pool = Executors.newFixedThreadPool(threads)
    try body(ExecutionContext.fromExecutor(pool))
    finally pool.shutdownNow(): Unit
  }

  /** Files of the page ids given, the n-th of monument `07-101-000<n>`, from 1. */
  private def images(ids: Long*): Seq[Image] = {
    val imgs = ids.zipWithIndex.map { case (id, i) =>
      Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some(s"07-101-000${i + 1}"))
    }
    TestData.insertImages(imgs)
    imgs
  }

  private def entries(roundId: Long): Seq[Long] =
    sql"SELECT page_id FROM round_image_dirty WHERE round_id = $roundId ORDER BY page_id"
      .map(_.long(1)).list()

  /** A binary round of files 1 and 2, each with an unrated vote of each juror, its counts clean: the round, the
    * jurors and the files' page ids ([[Unique.pageIds]], ascending).
    */
  private def setUp(jurorCount: Int)(implicit contest: ContestJury): (Long, Seq[User], Seq[Long]) = {
    val jurors = createUsers("jury", (1 to jurorCount): _*)
    val r = TestData.insertRound(Round(None, 1, None, contest.getId, active = true)).getId
    val files = Unique.pageIds(2)
    images(files: _*)
    TestData.insertVotes(files.flatMap(p => jurors.map(j => Vote(p, j.getId, r, 0))))
    recompute.untilClean()
    (r, jurors, files)
  }

  "a recompute window" should {
    "wait for a vote that has marked its file, and read it once it commits" in withPool() { implicit ec =>
      implicit val contest: ContestJury = newContest()
      val (r, Seq(j1, j2), f) = setUp(2)
      TestData.rateVote(f(0), j2.getId, r, -1) // the file's entry, committed
      val held = new CountDownLatch(1)
      val go = new CountDownLatch(1)
      // juror 1's vote as the gallery's (VoteJdbc.rateIfOpen: the round shared first, the airtight pause), its file's
      // entry (there already) locked exclusively by the upsert, not committed
      val vote = Future(DB.localTx { implicit s =>
        Round.voteGate(r, PageRates) must_=== Round.VoteGate.Open
        val n = TestData.rateVote(f(0), j1.getId, r, 1)
        held.countDown()
        go.await(30, TimeUnit.SECONDS)
        n
      })
      held.await(30, TimeUnit.SECONDS) must beTrue
      val window = Future(WriteTx.write(implicit s => RoundCounts.fileWindow(r)))
      (LockWaits.lockWait(window) === "LOCK WAIT") and {
        go.countDown()
        (Await.result(vote, 30.seconds) === 1) and (Await.result(window, 30.seconds).cleared === 1) and
          (RoundCounts.of(r, f(0)) === Some(Counts(2, 2, 1, 1, 0))) and (entries(r) must beEmpty) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }
    }

    "of a full recount find the round busy while a vote is in progress (shared by its gate), then read it" in
      withPool() { implicit ec =>
        implicit val contest: ContestJury = newContest()
        val (r, Seq(j1), f) = setUp(1)
        DB.localTx { implicit s => RoundWrites.lock(Seq(r)); RoundCounts.markRounds(Seq(r)) }
        val held = new CountDownLatch(1)
        val go = new CountDownLatch(1)
        // a vote as the gallery's: the round shared first (the airtight pause), then the vote, not committed
        val vote = Future(DB.localTx { implicit s =>
          Round.voteGate(r, PageRates) must_=== Round.VoteGate.Open
          val n = TestData.rateVote(f(1), j1.getId, r, 1)
          held.countDown()
          go.await(30, TimeUnit.SECONDS)
          n
        })
        held.await(30, TimeUnit.SECONDS) must beTrue
        // the full recount takes the round for update without waiting (NOWAIT): busy now, it runs at a later tick
        val busy =
          WriteTx.write(implicit s => RoundCounts.roundWindow(r, None, None, RoundDistributionHandler.dedupeKey(r)))
        go.countDown()
        val voted = Await.result(vote, 30.seconds)
        val later =
          WriteTx.write(implicit s => RoundCounts.roundWindow(r, None, None, RoundDistributionHandler.dedupeKey(r)))
        (busy === RecountStep.Busy) and (voted === 1) and
          (later must beLike { case RecountStep.Ran(w, _) => w.cleared === 1 }) and
          (RoundCounts.of(r, f(1)) === Some(Counts(1, 1, 1, 0, 1))) and (RoundCounts.isClean(r) must beTrue) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }
  }

  "a juror's vote" should {
    "wait for a window holding its file's entry, and leave its mark for the next pass" in withPool() { implicit ec =>
      implicit val contest: ContestJury = newContest()
      val (r, Seq(j1, j2), f) = setUp(2)
      TestData.rateVote(f(0), j2.getId, r, 1)
      val held = new CountDownLatch(1)
      val go = new CountDownLatch(1)
      // a window that has locked the entry, counted juror 2's vote and deleted the entry, not committed
      val window = Future(DB.localTx { implicit s =>
        val w = RoundCounts.fileWindow(r)
        held.countDown()
        go.await(30, TimeUnit.SECONDS)
        w
      })
      held.await(30, TimeUnit.SECONDS) must beTrue
      // the gallery's vote (rateIfOpen): the round shared with the window, the vote's own row, then the entry
      val vote = Future(VoteJdbc.rateIfOpen(f(0), j1.getId, r, -1, PageRates))
      (LockWaits.lockWait(vote) === "LOCK WAIT") and {
        go.countDown()
        val w = Await.result(window, 30.seconds)
        (Await.result(vote, 30.seconds) === Right(1)) and (w.cleared === 1) and
          // the window read the votes before juror 1's: its file is marked again
          (RoundCounts.of(r, f(0)) === Some(Counts(2, 1, 1, 0, 1))) and (entries(r) === Seq(f(0))) and {
            recompute.untilClean()
            (RoundCounts.of(r, f(0)) === Some(Counts(2, 2, 1, 1, 0))) and (RoundImageInvariants.violations(
              r) must beEmpty)
          }
      }
    }
  }

  /** Holds the round's row FOR UPDATE in a transaction of its own until `release`. */
  private def holdRound(r: Long)(implicit ec: ExecutionContext): (Future[Unit], CountDownLatch) = {
    val held = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val holder = Future(DB.localTx { implicit s =>
      sql"SELECT id FROM round WHERE id = $r FOR UPDATE".map(_.long(1)).single()
      held.countDown()
      release.await(30, TimeUnit.SECONDS)
      ()
    })
    held.await(30, TimeUnit.SECONDS) must beTrue
    (holder, release)
  }

  "the recompute, meeting a round another transaction holds," should {
    "skip it at once, keeping its marks, and count them once it is free" in withPool() { implicit ec =>
      implicit val contest: ContestJury = newContest()
      val (r, Seq(j1), f) = setUp(1)
      TestData.rateVote(f(0), j1.getId, r, 1) // the file's entry, committed
      val (holder, release) = holdRound(r)
      val started = System.nanoTime()
      val busy = recompute.untilClean()
      val tookMs = (System.nanoTime() - started) / 1000000
      val kept = (entries(r), RoundCounts.of(r, f(0)))
      release.countDown()
      Await.result(holder, 30.seconds)
      val free = recompute.untilClean()
      (tookMs must beLessThan(5000L)) and (busy.busy === 1) and (busy.windows === 0) and
        (kept === ((Seq(f(0)), Some(Counts(1, 0, 0, 0, 0))))) and
        (free.busy === 0) and (entries(r) must beEmpty) and (RoundCounts.of(r, f(0)) === Some(
          Counts(1, 1, 1, 0, 1))) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "skip its full recount, which goes on once the round is free" in withPool() { implicit ec =>
      implicit val contest: ContestJury = newContest()
      val (r, Seq(_), f) = setUp(1)
      DB.localTx { implicit s => RoundWrites.lock(Seq(r)); RoundCounts.markRounds(Seq(r)) }
      val (holder, release) = holdRound(r)
      val started = System.nanoTime()
      val busy = recompute.untilClean()
      val tookMs = (System.nanoTime() - started) / 1000000
      val dirtyWhileHeld = !RoundCounts.isClean(r)
      release.countDown()
      Await.result(holder, 30.seconds)
      val free = recompute.untilClean()
      (tookMs must beLessThan(5000L)) and (busy.busy === 1) and (busy.roundsRecounted === 0) and dirtyWhileHeld and
        (free.roundsRecounted === 1) and (RoundCounts.isClean(r) must beTrue)
    }
  }

  "a full recount left part-way by a busy round" should {
    "end at the generation it started from: a bulk write since leaves the round not clean, with stale counts, until " +
      "the next pass recounts it from its first window" in withPool(3) { implicit ec =>
        implicit val contest: ContestJury = newContest()
        val (r, Seq(_), f) = setUp(1) // files 1 and 2: a recount of two windows (the two rows, then none)
        DB.localTx { implicit s => RoundWrites.lock(Seq(r)); RoundCounts.markRounds(Seq(r)) }
        val genAtStart = RoundCounts.state(r).map(_.gen)
        // file 1's row held: the recount's first window takes the round, then waits for the row
        val rowHeld = new CountDownLatch(1)
        val releaseRow = new CountDownLatch(1)
        val rowHolder = Future(DB.localTx { implicit s =>
          sql"SELECT page_id FROM round_image WHERE round_id = $r AND page_id = ${f(0)} FOR UPDATE".map(
            _.long(1)).single()
          rowHeld.countDown()
          releaseRow.await(60, TimeUnit.SECONDS)
          ()
        })
        rowHeld.await(30, TimeUnit.SECONDS) must beTrue
        // without a budget: how long the row is held decides nothing (a tick's 2 s would end it after its first window)
        val tick = Future(recompute.runOnce(budget = None))
        val firstWindowWaits = LockWaits.lockWait(tick)
        // a bulk writer of the round (a file's votes removed, the round's generation bumped) queues on the round behind
        // that window, and keeps the round until the tick has ended: the recount's second window finds it busy
        val tickEnded = new CountDownLatch(1)
        val writer = Future(DB.localTx { implicit s =>
          RoundWrites.lock(Seq(r))
          val removed = VoteJdbc.deleteVotes(sqls"v.round_id = $r AND v.page_id = ${f(0)}", byRoundAndFile = true)
          tickEnded.await(60, TimeUnit.SECONDS)
          removed
        })
        val writerWaits = LockWaits.lockWaits(2, writer)
        releaseRow.countDown()
        Await.result(rowHolder, 30.seconds)
        val partWay = Await.result(tick, 30.seconds)
        tickEnded.countDown()
        val removed = Await.result(writer, 30.seconds)
        // the same recompute's next pass ends the recount it had begun, at its old generation
        val ended = recompute.untilClean()
        val afterEnd = (RoundCounts.state(r).map(st => st.genDone -> st.gen), RoundCounts.isClean(r),
          RoundCounts.cleanGeneration(r), RoundCounts.drift(r).map(d => (d.pageId, d.stored.assigned, d.actual.assigned)))
        // the pass after it starts anew
        val again = recompute.untilClean()
        (firstWindowWaits === "LOCK WAIT") and (writerWaits === "LOCK WAIT") and (removed === 1) and
          (partWay.windows === 1) and (partWay.busy === 1) and (partWay.roundsRecounted === 0) and
          (ended.roundsRecounted === 1) and
          // not clean, so the lists read the votes (no clean generation) and invariant 5 doesn't apply yet
          (afterEnd === ((genAtStart.map(g => g -> (g + 1)), false, None, Seq((f(0), 1, 0))))) and
          (again.roundsRecounted === 1) and (RoundCounts.isClean(r) must beTrue) and
          (RoundCounts.drift(r) must beEmpty) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }
  }

  "a file window" should {
    "skip a round being created, keeping its marks, and count them once it is live" in {
      implicit val contest: ContestJury = newContest()
      val (r, Seq(j1), f) = setUp(1)
      TestData.rateVote(f(0), j1.getId, r, 1)
      def window() = WriteTx.write(implicit s => RoundCounts.fileWindow(r, 10))
      sql"UPDATE round SET distributing = 1 WHERE id = $r".update()
      val creating = window()
      sql"UPDATE round SET distributing = 0 WHERE id = $r".update()
      val live = window()
      (creating.skipped === Some(RoundCounts.InDistribution)) and
        (live.skipped must beNone) and (live.cleared === 1) and
        (RoundCounts.of(r, f(0)) === Some(Counts(1, 1, 1, 0, 1)))
    }
  }

  "the recompute, while a dump holds LOCK TABLES round READ," should {
    "never wait on it: the file window shares the round and counts the marks (it writes round_image only)" in
      withPool() { implicit ec =>
        implicit val contest: ContestJury = newContest()
        val (r, Seq(j1), f) = setUp(1)
        TestData.rateVote(f(0), j1.getId, r, 1)
        val url = DB.readOnly(implicit s => s.connection.getMetaData.getURL).takeWhile(_ != '?')
        val dump = DriverManager.getConnection(url, "root", SharedTestDb.password)
        try {
          dump.createStatement().execute("LOCK TABLES round READ")
          val started = System.nanoTime()
          // in a Future: a statement that did not give up would hang here, not the run
          val held = Await.result(Future(recompute.untilClean()), 60.seconds)
          val tookMs = (System.nanoTime() - started) / 1000000
          val kept = entries(r)
          dump.createStatement().execute("UNLOCK TABLES")
          val free = recompute.untilClean()
          println(s"[RoundCountsLockSpec] LOCK TABLES round READ: tick took $tookMs ms, busy=${held.busy}")
          // since the airtight pause the file window takes the round LOCK IN SHARE MODE NOWAIT, which a table READ
          // lock allows: it counts the marks at once instead of finding the round busy
          (tookMs must beLessThan(5000L)) and (held.busy === 0) and (kept must beEmpty) and
            (free.busy === 0) and (entries(r) must beEmpty) and (RoundCounts.of(r, f(0)) === Some(Counts(1, 1, 1, 0, 1)))
        } finally { Try(dump.createStatement().execute("UNLOCK TABLES")); dump.close() }
      }
  }

  /** Server deadlocks so far (the status counter, global). */
  private def deadlocks(): Long =
    sql"SHOW GLOBAL STATUS LIKE 'Innodb_deadlocks'".map(_.long(2)).single().getOrElse(0L)

  "20 jurors voting on one file while the recompute runs" should {
    "lose no vote: the counts equal the votes afterwards, with no failure but retried deadlocks" in {
      implicit val contest: ContestJury = newContest()
      // 24 connections, enough for 20 voters, the recompute and the checks at once
      ConnectionPool.singleton(HikariTestPool(SharedTestDb.jdbcUrl, SharedTestDb.username, SharedTestDb.password,
        name = "counts-concurrency", minimumIdle = 2, maximumPoolSize = 24, refuseNested = true))
      try withPool(22) { implicit ec =>
          val (binary, jurors, f) = setUp(20)
          val criteriaRound = TestData.insertRound(Round(None, 2, None, contest.getId, rates = Round.ratesById(10),
            criterionIds = Seq(1L, 2L), active = true))
            .getId
          TestData.insertVotes(jurors.map(j => Vote(f(0), j.getId, criteriaRound, 0)))
          recompute.untilClean()
          val criteriaVotes = jurors.map(j => VoteJdbc.findBy(f(0), j.getId, criteriaRound).get.getId)
          val before = deadlocks()
          val failures = new ConcurrentLinkedQueue[String]()
          val votesCast = new AtomicInteger()
          val stop = new AtomicBoolean(false)
          val ticks = new AtomicInteger()
          // the recompute's progress beside the votes: windows run, and rounds found busy (the file window shares the
          // round with the votes since the airtight pause, so it isn't starved)
          val windows = new AtomicInteger()
          val busyRounds = new AtomicInteger()
          val background = Future {
            while (!stop.get()) {
              val summary = recompute.runOnce()
              windows.addAndGet(summary.windows); busyRounds.addAndGet(summary.busy); ticks.incrementAndGet()
            }
          }
          // each vote's time, cast as the gallery casts it (rateIfOpen / rateCriterionIfOpen: the round shared first)
          val slowest = new AtomicLong()
          val attempts = new AtomicInteger()
          val giveUp = System.nanoTime() + 30.seconds.toNanos
          val voters = jurors.zip(criteriaVotes).zipWithIndex.map { case ((j, criteriaVote), i) =>
            Future {
              val rnd = new Random(1000 + i)
              // 40 votes each, and on until the recompute has run a window beside them: on a busy computer its first
              // turn can come after them all
              Iterator.from(1).takeWhile(n => n <= 40 || (windows.get == 0 && System.nanoTime() < giveUp)).foreach {
                _ =>
                  attempts.incrementAndGet()
                  try {
                    val t0 = System.nanoTime()
                    val written =
                      if (rnd.nextBoolean())
                        VoteJdbc.rateIfOpen(f(0), j.getId, binary, rnd.nextInt(3) - 1, PageRates).isRight
                      else CriteriaRate.rateCriterionIfOpen(criteriaRound, criteriaVote, 1L + rnd.nextInt(2),
                        rnd.nextInt(11), Round.ratesById(10).id).isRight
                    val ms = (System.nanoTime() - t0) / 1000000L
                    slowest.accumulateAndGet(ms, (a: Long, b: Long) => math.max(a, b))
                    if (written) votesCast.incrementAndGet() else failures.add("refused by the gate")
                  } catch { case e: Throwable => failures.add(s"${e.getClass.getSimpleName}: ${e.getMessage}") }
              }
            }
          }
          Await.result(Future.sequence(voters), 2.minutes)
          stop.set(true)
          Await.result(background, 1.minute)
          val during = ticks.get()
          recompute.untilClean()
          val serverDeadlocks = deadlocks() - before
          // shown in the spec's output for the plan's results (§16)
          println(s"[RoundCountsLockSpec] votes ${votesCast.get}, recompute ticks during them $during, windows " +
            s"${windows.get}, rounds busy ${busyRounds.get}, slowest vote ${slowest.get} ms, server deadlocks " +
            s"$serverDeadlocks, failures ${failures.size}")
          (failures.asScala.toList must beEmpty) and (votesCast.get === attempts.get) and (during must be_>(0)) and
            // the recompute made progress while the jurors voted, and no vote waited long for it: less than
            // production's gate wait (the tests' gate refuses one that waits its 1 s, a failure above)
            (windows.get must be_>(0)) and (slowest.get must beLessThan(Round.VoteGateWait.DefaultSeconds * 1000L)) and
            forall(Seq(binary, criteriaRound)) { r =>
              (RoundCounts.isClean(r) must beTrue) and (RoundCounts.drift(r) must beEmpty) and
                (RoundImageInvariants.violations(r) must beEmpty)
            } and
            (RoundCounts.of(binary, f(0)).map(_.assigned) === Some(20)) and
            (RoundCounts.of(criteriaRound, f(0)).map(_.assigned) === Some(20))
        }
      finally SharedTestDb.reregisterDefault()
    }
  }
}
