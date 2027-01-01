package db.stress

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import db.scalikejdbc._
import org.slf4j.Logger.ROOT_LOGGER_NAME
import org.slf4j.LoggerFactory
import play.api.Configuration
import play.api.libs.json.{JsObject, Json}
import scalikejdbc._
import services.counts.RoundCountsRecompute
import services.distribution.{DistributionState, RoundConflictsHandler}
import services.distribution.{RoundDistributionHandler, RoundImageCheckHandler}
import services.imports.CommonsSource
import services.imports.{DeletedFiles, FakeCommonsSource, FakeFile}
import services.jobs.{Job, JobError, JobJdbc}
import services.jobs.{JobScheduler, NewJob, StepContext, StepResult}
import services.{RoundService, TestRoundServices}
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.Vote
import ua.org.wikimedia.wlx.jury.cmd.DistributeImages
import ua.org.wikimedia.wlx.jury.{ContestJury, CriteriaRate, Image}

import java.io.{File, PrintWriter}
import java.lang.{Double => JDouble, Long => JLong}
import java.sql.Timestamp
import java.sql.{Connection, DriverManager}
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}
import java.util.concurrent.{ConcurrentHashMap, ConcurrentLinkedQueue}
import javax.sql.DataSource
import scala.collection.mutable
import scala.jdk.CollectionConverters._
import scala.util.Random
import scala.util.Try
import scala.util.control.NonFatal

/** The write paths of `vote`, `vote_aside`, `criteria_rate`, `round_image`, `round_criterion`
  * and the monument id copies, run at once against a few rounds of a seeded test database, for a
  * set time: docs/plans/2026-11-03-write-path-simplification.md. Not a spec: run on demand,
  * never in the suite.
  *
  * {{{
  * sbt 'set Test / javaOptions ++= Seq("-Xmx768m", "-Dfile.encoding=UTF-8", "-Dstress.seconds=120",
  *        "-Dstress.variants=baseline,rc")' 'Test/runMain db.stress.WritePathStress'
  * }}}
  *
  * Each path runs on threads of its own and connects as a MariaDB user of its own (`s_<path>`,
  * a routing pool registered as ScalikeJDBC's default), so the deadlocks MariaDB prints
  * (`innodb_print_all_deadlocks`) name the two paths. The code under test is the app's, called
  * as its controllers and job handlers call it; where the caller is private (the Commons
  * import's page write, the file check's write) the harness repeats its statements' order.
  *
  * Variants (`stress.variants`, comma separated, each on a freshly seeded database in one JVM):
  * `baseline` (the code as it is, at READ COMMITTED as the app's pools), `rr` (the server's old
  * default REPEATABLE READ, for every path: the criteria vote too, which no longer sets READ
  * COMMITTED itself since it runs in `WriteTx.write` at the pool's level), `retry` (every harness operation retried 3 times on a deadlock);
  * `+` combines them, `#n` names a repeat (`baseline,baseline#2` runs baseline twice, each with
  * its own logs; `rr#2` runs as `rr`).
  *
  * Production-like settings: `-Dstress.chunkRows=15000` (the job's default), `-Dstress.importPage=500`
  * (an import page's stored files), `-Dstress.importChanged=15` (the changed ones among them).
  *
  * Reported per variant (stdout, `stress.out`/summary.txt, results.json, deadlocks.txt):
  * operations, throughput and latency per path; deadlocks (`Innodb_deadlocks`, and per pair of
  * paths from the server's log); lock wait timeouts; failures the caller sees (exceptions out
  * of the app's code, after its own retries; failed jobs); job steps retried by the
  * scheduler; and the invariants at the end (round_image's, the criteria rates', the monument
  * id copies', the rounds' freeze state).
  *
  * A distribute's end check (`job.error.distribute.left`, in phase "complete": files of the round left without
  * votes after its second pass; `job.error.count.mismatch` with a last argument 0 in the results before that key).
  * The test-only removals (`remove_image`, `set_round`, `remove_unrated`) take a file's votes and keep its row `in`
  * beside a running distribution, which no production writer does (the jobs that may leave a file without votes
  * hold the round's dedupe key, as a distribution does): a file they leave so behind a distribute's cursor, in its
  * first pass and again in its second, fails that job's check (`services.distribution.DistributeEndCheckSpec`), also
  * through a Commons restore of a file they had left without votes. Such a failure is told from any other exactly:
  *  - each removal marks the files whose votes it took, in its own transaction (`stress_stripped`, a table of the
  *    harness; `TestVoteWrites.Witness`), and whatever gives a file votes again (a distribution's chunk, a move into
  *    the round) takes its mark off in its transaction; every one of them holds the round's lock;
  *  - the step that fails the check reads the files left and their marks in its own transaction, under the round's
  *    lock (`WatchedDistribution`): a failure whose files left are all marked is counted by job on a line of its own,
  *    not as its path's failure; one with a file no removal had stripped since it last had votes is a path's
  *    failure, printed with the files;
  *  - a window of a distribute's pass that leaves a file it went over without votes is reported on its own line
  *    (`passSkips`: a marked file skipped by a pass would otherwise look like one stripped after it).
  * What a run can and cannot show: with the removals, a distribute has files to give in almost every job, and a file
  * left for another reason than a removal fails its path; without them (`-Dstress.paths`) nothing leaves a file of a
  * round without votes, so the distributes have no file to give and the end check cannot fail whatever the code
  * does: such a run shows that the removals are needed for the failures, not that a distribution gives out every
  * file. `-Dstress.unmarked=<paths>` is the classification's own check: those removals leave no mark, so the end
  * checks they cause must show as path failures.
  *
  * Wall time: a variant runs for `stress.seconds` by `Thread.sleep`, which doesn't count time the
  * host spent asleep, while its elapsed time is measured with `System.nanoTime`, which does. A
  * variant whose elapsed time is more than `seconds + 300`, or during which HikariCP logged a
  * clock leap or a retrograde clock change (its housekeeper's warning, caught by an appender), is
  * marked INVALID in the summary and in results.json (`valid`, `invalidReason`): the host slept,
  * the clock jumped or (Hikari's warning only) the pool's threads starved, so its rates, latencies
  * and lock waits don't describe the code (`WallTimeCheck`).
  */
object WritePathStress {

  // ── parameters ─────────────────────────────────────────────────────────────

  private def prop(key: String, default: String) = sys.props.getOrElse(s"stress.$key", default)
  private val seconds = prop("seconds", "120").toInt
  private val imageCount = prop("images", "2000").toInt
  private val jurorCount = prop("jurors", "10").toInt
  private val perImage = prop("distribution", "3").toInt
  private val chunkRows = prop("chunkRows", "600").toInt
  private val importPage = prop("importPage", "15").toInt
  private val importChanged = prop("importChanged", "15").toInt
  private val voteThreads = prop("voteThreads", "2").toInt
  private val adminThinkMs = prop("adminThinkMs", "150").toInt
  private val voteThinkMs = prop("voteThinkMs", "5").toInt
  // the counts' recompute (P2a): a tick every 0-2x this (production: every 5 s after the last)
  private val recountThinkMs = prop("recountThinkMs", "250").toInt
  private val lockWaitTimeout = prop("lockWaitTimeout", "50").toInt
  private val seed = prop("seed", "42").toLong
  private val variants = prop("variants", "baseline").split(",").map(_.trim).filter(_.nonEmpty).toSeq
  private val pathFilter = prop("paths", ".*").r
  private val stamp = LocalDateTime.now.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
  private val outDir = new File(prop("out", s"target/stress/write-paths-$stamp"))
  private val password = "stress-pw"

  // ── the routing pool: one MariaDB user per path ────────────────────────────

  /** The path the current thread runs, and so the user it connects as. */
  private val tag = new ThreadLocal[String] { override def initialValue(): String = "harness" }

  private def userOf(path: String): String = s"s_$path".take(80)

  private final class RoutingPool(url: String, fallbackUser: String, fallbackPassword: String,
      settings: ConnectionPoolSettings)
      extends ConnectionPool(url, fallbackUser, fallbackPassword, settings) {
    private val pools = new ConcurrentHashMap[String, ConnectionPool]()
    // one HikariCP pool per path (HikariTestPool, as the tests'), none kept idle as the
    // commons-dbcp2 pools this used before; no isolation of its own: the variant sets the
    // server's default (SET GLOBAL) before the pool is registered. Of `settings` only maxSize
    // applies: a borrow waits Play's 30 s (HikariTestPool), not connectionTimeoutMillis (5 s)
    private def current: ConnectionPool =
      pools.computeIfAbsent(tag.get,
        t =>
          HikariTestPool(url, if (t == "harness") fallbackUser else userOf(t),
            if (t == "harness") fallbackPassword else password, name = s"stress-$t",
            minimumIdle = 0, maximumPoolSize = settings.maxSize, isolation = None))
    override def borrow(): Connection = current.borrow()
    override def dataSource: DataSource = current.dataSource
    override def close(): Unit = pools.values().asScala.foreach(p => Try(p.close()))
  }

  @volatile private var routing: Option[RoutingPool] = None

  private def registerPool(): Unit = {
    val settings = ConnectionPoolSettings(maxSize = 12)
    val factory = new ConnectionPoolFactory {
      override def apply(url: String, user: String, password: String, settings: ConnectionPoolSettings)
          : ConnectionPool = {
        val pool = new RoutingPool(url, user, password, settings); routing.foreach(_.close()); routing = Some(pool);
        pool
      }
    }
    ConnectionPool.add(ConnectionPool.DEFAULT_NAME, SharedTestDb.jdbcUrl, SharedTestDb.username, SharedTestDb.password,
      settings)(factory)
  }

  private def root[A](f: Connection => A): A = {
    val url = SharedTestDb.jdbcUrl.takeWhile(_ != '?')
    val c = DriverManager.getConnection(url, "root", SharedTestDb.password)
    try f(c)
    finally c.close()
  }

  private def exec(c: Connection, sql: String): Unit = {
    val st = c.createStatement();
    try st.execute(sql)
    finally st.close()
  }

  private def status(c: Connection, names: Seq[String]): Map[String, Long] = {
    val rs = c.createStatement().executeQuery(
      s"SHOW GLOBAL STATUS WHERE Variable_name IN (${names.map(n => s"'$n'").mkString(",")})")
    Iterator.continually(rs).takeWhile(_.next()).map(r => r.getString(1) -> r.getString(2).toLong).toMap
  }

  private val statusNames = Seq("Innodb_deadlocks", "Innodb_row_lock_waits", "Innodb_row_lock_time",
    "Innodb_row_lock_time_max", "Innodb_row_lock_current_waits")

  // ── counting the scheduler's retried steps ─────────────────────────────────

  private val retriedSteps = new ConcurrentLinkedQueue[String]()

  /** HikariCP's clock warnings during the current variant (`WallTimeCheck`). */
  private val clockWarnings = new ConcurrentLinkedQueue[String]()

  // not testkit.LogCapture: the whole run's lines, filtered as they come; a list of them all would grow for hours
  private object StepRetries extends AppenderBase[ILoggingEvent] {
    override def append(e: ILoggingEvent): Unit = {
      val m = e.getFormattedMessage
      if (m.contains("transient error, retrying the step")) retriedSteps.add(s"${tag.get}: ${m.take(300)}")
      if (WallTimeCheck.isClockWarning(m)) clockWarnings.add(m.take(300))
    }
  }

  // ── per-path accounting ────────────────────────────────────────────────────

  private final class Stats {
    val ok = new AtomicLong
    val noop = new AtomicLong
    val deadlocks = new AtomicLong
    val lockWaits = new AtomicLong
    val failures = new AtomicLong
    val retries = new AtomicLong
    val latencies = new ConcurrentLinkedQueue[JDouble]()
    val samples = new ConcurrentLinkedQueue[String]()
    def sample(s: String): Unit = if (samples.size < 5) samples.add(s.take(400))
  }

  /** `round_conflicts` jobs the conflicts path ran to Done (the report's own line: its `ok` counts pairs). */
  private val coiJobsDone = new AtomicLong

  // ── a distribute's end check ───────────────────────────────────────────────

  /** The removals that leave no mark (`stress.unmarked`, a regex of path names; none by default): the classification's
    * own check, see the object's comment.
    */
  private val unmarkedPaths = prop("unmarked", "^$").r

  /** The files whose votes a test-only removal took and that got none since: a table of the harness, written in the
    * removal's own transaction and in the transaction that gives the file votes again, each under the round's lock,
    * and rolled back with them. Read by the step that fails an end check, in its transaction.
    */
  private object Stripped extends TestVoteWrites.Witness {
    val Table = "stress_stripped"

    def create(c: Connection): Unit = {
      exec(c,
        s"CREATE TABLE IF NOT EXISTS $Table (round_id BIGINT NOT NULL, page_id BIGINT NOT NULL, " +
          "PRIMARY KEY (round_id, page_id)) ENGINE=InnoDB")
      exec(c, s"TRUNCATE TABLE $Table")
    }

    private val table = SQLSyntax.createUnsafely(Table)

    def stripped(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Unit =
      pageIds.grouped(2000).foreach { chunk =>
        sql"""INSERT INTO $table (round_id, page_id) SELECT $roundId, i.page_id FROM images i WHERE i.page_id IN ($chunk)
              ON DUPLICATE KEY UPDATE round_id = VALUES(round_id)""".update()
      }

    def `given`(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Unit =
      pageIds.grouped(2000).foreach(chunk =>
        sql"DELETE FROM $table WHERE round_id = $roundId AND page_id IN ($chunk)".update())

    /** Of the round's files `pageIds`, those with no mark. */
    def unmarked(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Seq[Long] =
      pageIds.grouped(2000).flatMap { chunk =>
        val marked =
          sql"SELECT page_id FROM $table WHERE round_id = $roundId AND page_id IN ($chunk)".map(_.long(1)).list().toSet
        chunk.filterNot(marked)
      }.toSeq

    /** The witness of the removal path `name`: none if it is to leave no mark. */
    def witnessOf(name: String): TestVoteWrites.Witness =
      if (unmarkedPaths.matches(name)) TestVoteWrites.Witness.None else this
  }

  /** A failed end check as its step saw it: the files left, and those of them with no mark. */
  private final case class EndCheck(roundId: Long, left: Int, unexplained: Seq[Long]) {
    def explained: Boolean = unexplained.isEmpty
    def describe: String =
      s"$left files left, ${unexplained.size} of them not stripped by a removal: ${unexplained.take(20).mkString(", ")}"
  }

  /** The distribution handler, watched from inside its steps' transactions (each holds its round's lock):
    *  - a chunk that gives files votes takes their marks off ([[Stripped]]);
    *  - a window of a distribute's pass ("assign") must leave no file it went over without votes: else `passSkips`;
    *  - the step that fails the end check records the files left and which of them have no mark (`endChecks`).
    */
  private final class WatchedDistribution(config: Configuration, commons: CommonsSource)
      extends RoundDistributionHandler(new DistributeImages(ImageJdbc), config, commons) {
    import RoundDistributionHandler.{Phase, stateOf}
    val endChecks = new ConcurrentHashMap[Long, EndCheck]()
    val passSkips = new ConcurrentLinkedQueue[String]()

    override protected def afterInsert(round: Round, rows: Seq[Vote])(
        implicit session: DBSession): Unit =
      Stripped.`given`(round.getId, rows.map(_.pageId).distinct)

    override def step(job: Job, ctx: StepContext): StepResult = {
      val before = stateOf(job)
      val result = super.step(job, ctx)
      implicit val session: DBSession = ctx.session
      val roundId = RoundDistributionHandler.roundIdOf(job)
      result match {
        case StepResult.Continue(state, _) if before.phase == Phase.Assign =>
          val after = state.as[DistributionState]
          if (after.phase == Phase.Assign && after.cursor > before.cursor) {
            val skipped = RoundImageJdbc.undistributedWindow(roundId, before.cursor, 50).filter(_ <= after.cursor)
            if (skipped.nonEmpty)
              passSkips.add(
                s"job ${job.id} round $roundId, pages ${before.cursor + 1}..${after.cursor}: ${skipped.mkString(", ")}")
          }
        case StepResult.Failed(error, _, _) if error.key == JobError.DistributeLeftKey =>
          val left = RoundImageJdbc.undistributedWindow(roundId, 0L, 1000000)
          endChecks.put(job.id, EndCheck(roundId, left.size, Stripped.unmarked(roundId, left)))
        case _ => ()
      }
      result
    }
  }

  /** A failed distribute whose failure is its end check: in phase "complete", files of its round were left without
    * votes after its second pass (`JobError.DistributeLeftKey`). Not a fill's count check, nor a top-up's.
    */
  private def isEndCheck(job: Job): Boolean =
    job.kind == RoundDistributionHandler.Kind && job.isFailed && RoundDistributionHandler.distributeMode(job) &&
      job.failure.exists(_.key == JobError.DistributeLeftKey) &&
      RoundDistributionHandler.stateOf(job).phase == RoundDistributionHandler.Phase.Complete

  private def mentionsEndCheck(e: Throwable): Boolean =
    Iterator.iterate(e)(_.getCause).takeWhile(_ != null).take(4)
      .exists(x => Option(x.getMessage).exists(_.contains(JobError.DistributeLeftKey)))

  /** The round's newest failed distribution, if it failed its end check. */
  private def newestFailedEndCheck(roundId: Long): Option[Job] = {
    DB.readOnly { implicit s =>
      sql"""SELECT id FROM job WHERE kind = ${RoundDistributionHandler.Kind} AND subject_id = $roundId
            AND status = 'failed' ORDER BY id DESC LIMIT 1""".map(_.long(1)).single().flatMap(JobJdbc.findById(_))
    }.filter(isEndCheck)
  }

  private def describe(job: Job): String =
    s"job ${job.id} ${job.kind} of ${job.subjectType.getOrElse("?")} ${job.subjectId.fold("?")(_.toString)}, phase " +
      s"${(job.state \ "phase").asOpt[String].getOrElse("?")}: ${job.failure.fold("?")(_.describe)}"

  /** Of them, those on the open round (part 3 of docs/plans/2026-12-06-disqualify-open-round.md: held open, reopened). */
  private val coiOpenJobsDone = new AtomicLong

  /** The gated votes on the open conflicts round answered `round_paused` (the job held it). */
  private val coiOpenVotesPaused = new AtomicLong

  /** The conflicts job with each run's hold recorded: the server's time (`NOW(3)`) in the step that froze the round and
    * in the step that released it, both before their commits. A gated vote waits for the freeze's commit and is taken
    * only after the release's (the vote's gate, `Round.voteGate`), so no row of the round should keep a `voted_at`
    * strictly between the two. What that check sees is each row's `voted_at` as it is when read, not a history of the
    * writes: it cannot see a vote cleared to 0 during the hold (`voted_at` set to NULL), the same rate given again
    * (`voted_at` kept), nor a vote in the hold whose `voted_at` a later vote overwrote before the read. The airtight
    * gate itself is `CoiDisqualifyLockSpec`'s.
    */
  private final class TimedConflicts()
      extends RoundConflictsHandler(Configuration.empty) {
    val held = new ConcurrentHashMap[Long, (Timestamp, Timestamp)]()
    override def step(job: Job, ctx: StepContext): StepResult = {
      val result = super.step(job, ctx)
      def now = { implicit val s: DBSession = ctx.session; sql"SELECT NOW(3)".map(_.timestamp(1)).single().get }
      val phase = RoundConflictsHandler.stateOf(job).phase
      result match {
        case _: StepResult.Continue if phase == RoundConflictsHandler.Phase.Pause =>
          held.put(job.id, (now, held.getOrDefault(job.id, (null, null))._2))
        case _: StepResult.Done | _: StepResult.Failed =>
          Option(held.get(job.id)).foreach { case (from, _) => held.put(job.id, (from, now)) }
        case _ => ()
      }
      result
    }
  }

  /** Thrown by an operation whose caller would see a failure without an exception. */
  private final case class Visible(what: String) extends RuntimeException(what)

  // ── the seeded contest ─────────────────────────────────────────────────────

  private final case class Fixture(
      contest: ContestJury,
      jurors: Seq[User],
      admin: User,
      binary: Long,
      rated: Long,
      criteria: Long,
      toggled: Long,
      target: Long,
      images: IndexedSeq[Image],
      service: RoundService,
      scheduler: JobScheduler,
      commonsFiles: Seq[FakeFile],
      // a stopped round of the conflicts paths: disqualify and requalify run there as jobs
      coiRound: Long,
      // an open round of the conflicts paths (part 3): the job holds it open, its jurors' gated votes answered round_paused
      coiOpen: Long,
      conflicts: TimedConflicts,
      distribution: WatchedDistribution
  ) {
    def distributed: Seq[Long] = Seq(binary, rated, criteria, toggled)
    def all: Seq[Long] = distributed :+ target
  }

  private val regions = Seq("07", "14", "26", "32", "46")
  private def monument(rnd: Random, pageId: Long) = s"${regions(rnd.nextInt(regions.size))}-101-${pageId % 1000}"

  private def seedFixture(): Fixture = {
    implicit val session: DBSession = AutoSession
    val rnd = new Random(seed)
    val contest = TestData.insertContest("Stress", 2026, "Ukraine")
    TestDb.setSource(contest.getId, Some("Images from Stress"))
    val categoryId = ContestJuryJdbc.findById(contest.getId).flatMap(_.categoryId).get
    val jurors = (1 to jurorCount).map { i =>
      TestData.createAccountIn(User(s"Juror $i", Unique.email(s"juror$i"), None, Set("jury"), Some("h"), contest.id,
        wikiAccount = Some(s"Juror $i")))
    }
    val admin = TestData.createAccountIn(User("Admin", Unique.email("admin"), None, Set("admin"), Some("h"), contest.id))
    // every 40th file is by juror 1: a conflict of interest. Page ids 1..imageCount: the harness seeds a database of
    // its own for each variant (truncated first), and a seed's monuments follow from them
    val images = (1 to imageCount).map { i =>
      Image(i.toLong, s"File:Stress $i.jpg", Some(s"https://upload.example/$i.jpg"), None, 640, 480,
        Some(monument(rnd, i.toLong)), author = if (i % 40 == 0) Some("Juror 1") else Some(s"Author ${i % 97}"))
    }
    images.grouped(1000).foreach { g => TestData.insertImages(g); TestData.addToCategory(categoryId, g) }

    // the list phase reads Commons: every file, 1 px wider than stored (a changed stored file)
    val commonsFiles = images.map(i => FakeFile(i.copy(width = 641)))
    val handler = new WatchedDistribution(TestRoundServices.config(chunkRows), new FakeCommonsSource(commonsFiles))
    val conflicts = new TimedConflicts()
    val scheduler = new JobScheduler(Seq(handler, new RoundImageCheckHandler(), conflicts),
      JobScheduler.Settings(mode = JobScheduler.Mode.Inline))
    val service = new RoundService(Round, scheduler, handler, PoolTxRunner)
    val ids = jurors.map(_.getId)
    def round(n: Long, r: Round) = service.createNewRound(r, ids).getId
    val base = Round(None, 1, Some("Binary"), contest.getId, distribution = perImage, active = true)
    val binary = round(1, base)
    val rated = round(2, base.copy(number = 2, name = Some("Rated"), rates = Round.ratesById(5)))
    val criteria = round(3,
      base.copy(number = 3, name = Some("Criteria"), rates = Round.ratesById(10),
        criterionIds = Seq(1L, 2L, 3L)))
    val toggled = round(4, base.copy(number = 4, name = Some("Toggled")))
    val target = TestData.insertRound(Round(None, 5, Some("Target"), contest.getId, active = false)).getId
    // given out, then stopped: every 40th file is a conflict of interest (juror 1's)
    val coiRound = round(6, base.copy(number = 6, name = Some("Conflicts")))
    require(Round.setActiveGuarded(coiRound, active = false), "the conflicts round stopped")
    // given out and open: its jurors vote through the gate (vote_coi_open), the conflicts path disqualifies there too
    val coiOpen = round(7, base.copy(number = 7, name = Some("Conflicts open")))
    Fixture(contest, jurors, admin, binary, rated, criteria, toggled, target, images, service, scheduler, commonsFiles,
      coiRound, coiOpen, conflicts, handler)
  }

  // ── the paths ──────────────────────────────────────────────────────────────

  private final case class Path(name: String, threads: Int, thinkMs: Int, entry: String,
      run: (Fixture, Random) => Boolean) {

    /** Retried by the caller in production: the import's steps, as JobScheduler retries a step (3 times). */
    def jobStep: Boolean = entry.startsWith("job: commons_image_import")
  }

  /** Vote rows of a round, refreshed every few seconds: (vote id, page id, juror id). */
  private final class VoteCache(roundId: Long) {
    @volatile private var rows: IndexedSeq[(Long, Long, Long)] = IndexedSeq.empty
    @volatile private var at = 0L
    def pick(rnd: Random): Option[(Long, Long, Long)] = {
      if (System.currentTimeMillis() - at > 3000 || rows.isEmpty) {
        val previous = tag.get
        tag.set("harness")
        try rows = DB.readOnly { implicit s =>
            sql"SELECT id, page_id, jury_id FROM vote WHERE round_id = $roundId".map(r =>
              (r.long(1), r.long(2), r.long(3)))
              .list().toIndexedSeq
          }
        finally tag.set(previous)
        at = System.currentTimeMillis()
      }
      if (rows.isEmpty) None else Some(rows(rnd.nextInt(rows.size)))
    }
  }

  private val deletedPool = ConcurrentHashMap.newKeySet[JLong]()

  private def paths(f: Fixture, recompute: RoundCountsRecompute): Seq[Path] = {
    val caches = (f.all :+ f.coiOpen).map(r => r -> new VoteCache(r)).toMap
    def page(rnd: Random): Long = f.images(rnd.nextInt(f.images.size)).pageId
    def pages(rnd: Random, n: Int): Seq[Long] = Seq.fill(n)(page(rnd)).distinct
    @volatile var criteriaOfRound: Seq[Long] = Seq(1L, 2L, 3L)
    def changedImage(rnd: Random, pageId: Long): Image = {
      val i = f.images((pageId - 1).toInt)
      i.copy(monumentId = Some(monument(rnd, pageId)), width = if (rnd.nextBoolean()) 640 else 641)
    }
    def runJob(newJob: NewJob): Boolean = {
      DB.localTx(implicit s => f.scheduler.enqueue(newJob)) match {
        case Right(job) =>
          f.scheduler.started(job.id)
          val done = DB.readOnly(implicit s => JobJdbc.findById(job.id)).get
          if (done.isFailed) throw Visible(s"job ${job.kind} failed: ${done.failure.map(_.describe)}")
          true
        case Left(_) => false
      }
    }
    // a distribution of the round: a no-op when it, or the one it waited for, failed its end check with every file
    // left stripped by a removal (counted by job at the end); with a file left that no removal had stripped, its
    // failure, with the files
    def distribution(roundId: Long)(run: => Boolean): Boolean =
      try run
      catch {
        case NonFatal(e) if mentionsEndCheck(e) =>
          newestFailedEndCheck(roundId).flatMap(job => Option(f.distribution.endChecks.get(job.id)).map(job -> _)) match {
            case Some((_, check)) if check.explained => false
            case Some((job, check)) => throw Visible(s"distribute ${job.id} of round $roundId: ${check.describe}")
            case None               => throw e
          }
      }
    Seq(
      // juror votes (request threads): the gallery's and large view's
      Path("vote_binary", voteThreads, voteThinkMs,
        "request: GalleryController.selectWS / LargeViewController.rateByPageId",
        (_, rnd) =>
          caches(f.binary).pick(rnd).exists { case (_, p, j) =>
            TestData.rateVote(p, j, f.binary, rnd.nextInt(3) - 1) > 0
          }),
      // the open conflicts round's votes through the gallery's gate (VoteJdbc.rateIfOpen): taken, or round_paused while
      // the conflicts job holds it (a no-op here)
      Path("vote_coi_open", 1, voteThinkMs,
        "request: GalleryController.selectWS (VoteJdbc.rateIfOpen) on the open conflicts round",
        (_, rnd) =>
          caches(f.coiOpen).pick(rnd).exists { case (_, p, j) =>
            VoteJdbc.rateIfOpen(p, j, f.coiOpen, rnd.nextInt(3) - 1, Round.binaryRound.id) match {
              case Right(n)                                          => n > 0
              case Left(Round.VoteGate.Paused | Round.VoteGate.Busy) => coiOpenVotesPaused.incrementAndGet(); false
              case Left(other) => throw Visible(s"a vote on the open conflicts round refused: $other")
            }
          }),
      Path("vote_rated", voteThreads, voteThinkMs, "request: VoteJdbc.rate on a rated round",
        (_, rnd) =>
          caches(f.rated).pick(rnd).exists { case (_, p, j) => TestData.rateVote(p, j, f.rated, rnd.nextInt(6)) > 0 }),
      Path("vote_criteria", voteThreads, voteThinkMs,
        "request: CriteriaRate.updateRate (the pool's isolation, 3 attempts on a deadlock: WriteTx)",
        (_, rnd) =>
          caches(f.criteria).pick(rnd).exists { case (id, _, _) =>
            val cs = criteriaOfRound
            CriteriaRate.updateRate(id, cs(rnd.nextInt(cs.size)), 1 + rnd.nextInt(5))
          }),
      // round edits (request threads)
      // a started round's criteria are refused: a running one under the round's lock only, a stopped
      // one with a vote also under its votes' locks, as the request does
      Path("criteria_change", 1, adminThinkMs * 4,
        "request: RoundController.saveRound -> RoundCriterion.update (retried once)",
        (_, _) => {
          val next = if (criteriaOfRound.last == 3L) Seq(1L, 2L, 4L) else Seq(1L, 2L, 3L)
          RoundCriterion.update(f.criteria, next) match {
            case Right(changed)                       => criteriaOfRound = next; changed
            case Left(RoundCriterion.Refusal.Started) => false
            case Left(refused) => throw Visible(s"criteria change refused: ${refused.messageKey}")
          }
        }),
      Path("round_edit", 1, adminThinkMs * 4, "request: Round.updateRound (autocommit)",
        (_, rnd) => {
          val r = f.distributed(rnd.nextInt(4)); TestData.updateRound(r, Round(None, 0, Some(s"R ${rnd.nextInt(99)}"), 0));
          true
        }),
      Path("activation", 1, adminThinkMs * 4, "request: RoundService.setCurrentRound -> Round.setActiveGuarded",
        (_, _) => {
          val active = Round.findById(f.toggled).exists(_.active)
          Round.setActiveGuarded(f.toggled, !active)
        }),
      Path("coi_disqualify", 1, adminThinkMs * 6,
        "request: RoundConflictsController -> RoundConflictsService.queue: a round_conflicts job (inline here) disqualifying " +
          "the round's conflicts, then one requalifying them; on the stopped round, or on the open one (part 3: held open, " +
          "its gated votes round_paused, reopened)",
        (_, rnd) => {
          import services.distribution.{RoundConflictsHandler => H, RoundConflictsService => S}
          val conflicts = new S(f.scheduler)
          // an expected refusal or nothing left to do: a no-op (not ok, not a failure); a job that fails: visible
          val expected = Set("coi.action.busy", "coi.disqualify.frozen", "coi.disqualify.stale", "coi.requalify.stale")
          val open = rnd.nextBoolean()
          val roundId = if (open) f.coiOpen else f.coiRound
          def finished(queued: Either[JobError, Job]): Option[Job] =
            queued match {
              case Right(job) =>
                val done = f.scheduler.await(job.id)
                if (!done.isDone)
                  throw Visible(s"coi job ${job.id} ended ${done.status}: ${done.failure.map(_.describe)}")
                coiJobsDone.incrementAndGet()
                if (open) {
                  coiOpenJobsDone.incrementAndGet()
                  // what holds on the open round now: released and taking votes again (active, not frozen, not being set
                  // up: no other path holds this round), and no row's voted_at inside this job's hold (TimedConflicts:
                  // what that check can and cannot see)
                  val flags = Round.findById(roundId).map(x => (x.active, x.freezeCount, x.distributing))
                  if (!flags.contains((true, 0, false)))
                    throw Visible(s"coi job ${job.id}: the open round not open after it: $flags")
                  Option(f.conflicts.held.remove(job.id)).foreach { case (from, to) =>
                    if (from == null || to == null) throw Visible(s"coi job ${job.id}: its hold not recorded")
                    implicit val s: DBSession = AutoSession
                    val written =
                      sql"""SELECT (SELECT COUNT(*) FROM vote WHERE round_id = $roundId AND voted_at > $from AND voted_at < $to) +
                                             (SELECT COUNT(*) FROM vote_aside WHERE round_id = $roundId AND voted_at > $from AND voted_at < $to)"""
                        .map(_.long(1)).single().get
                    if (written > 0)
                      throw Visible(s"coi job ${job.id}: $written votes written while it held the open round")
                  }
                }
                Some(done)
              case Left(e) if expected(e.key) => None
              case Left(e)                    => throw Visible(s"coi press refused unexpectedly: ${e.key}")
            }
          val r = Round.findById(roundId).get
          val before = DB.readOnly(implicit s => RoundImageJdbc.disqualified(r.getId)).map(_.pageId).toSet
          finished(conflicts.queue(f.admin, r, H.Action.Disqualify, S.Selection.All, None, H.Source.Tab)) match {
            case None    => false
            case Some(_) =>
              val files =
                (DB.readOnly(implicit s => RoundImageJdbc.disqualified(r.getId)).map(
                  _.pageId).toSet -- before).toSeq.sorted
              if (files.isEmpty) throw Visible("coi job done, no file disqualified")
              finished(conflicts.queue(f.admin, Round.findById(roundId).get, H.Action.Requalify, S.Selection.Pages(files),
                Some(RoundConflicts.RequalifyReason.MistakenMatch), H.Source.Tab))
                .isDefined
          }
        }),
      // distribution jobs (job steps, inline here: one step per transaction, retried 3x)
      Path("distribute_new", 1, adminThinkMs, "job: round_distribution (Distribute, Verify), \"Distribute new files\"",
        (_, rnd) => { val r = f.distributed(rnd.nextInt(4)); distribution(r)(f.service.distributeNewImages(r) >= 0) }),
      Path("distribute_list", 1, adminThinkMs * 2,
        "job: round_distribution list phase (listOnly: lockRounds, insertIgnore, updateStored, insert)",
        (_, rnd) => {
          val r = f.distributed(rnd.nextInt(4))
          val titles = pages(rnd, 30).map(p => f.images((p - 1).toInt).title)
          distribution(r) {
            val start = f.service.distributeNewFiles(r, titles = titles, newFiles = false)
            val done = f.scheduler.await(start.job.id)
            if (done.isFailed) throw Visible(s"list job failed: ${done.failure.map(_.describe)}")
            true
          }
        }),
      Path("check_job", 1, adminThinkMs * 4, "job: round_image_check of one round (sync, monument, deleted-count steps)",
        (_, rnd) => runJob(RoundImageCheckHandler.roundJob(f.all(rnd.nextInt(f.all.size)), f.contest.getId, f.admin))),
      // file removals and moves (test-only today; P3's D16a makes removeImage an admin action)
      Path("remove_image", 1, adminThinkMs, "test-only: VoteJdbc.removeImage (P3: an admin action)",
        (_, rnd) => {
          TestVoteWrites.removeImage(page(rnd), f.distributed(rnd.nextInt(4)), Stripped.witnessOf("remove_image")); true
        }),
      Path("set_round", 1, adminThinkMs, "test-only: VoteJdbc.setRound (toggled round <-> target round)",
        (_, rnd) => {
          val p = page(rnd)
          val witness = Stripped.witnessOf("set_round")
          if (rnd.nextBoolean()) TestVoteWrites.setRound(p, f.toggled, f.target, witness)
          else TestVoteWrites.setRound(p, f.target, f.toggled, witness)
          true
        }),
      Path("remove_unrated", 1, adminThinkMs * 20, "test-only: VoteJdbc.removeUnrated (the in-memory distribution)",
        (_, _) => { TestVoteWrites.removeUnrated(f.toggled, Stripped.witnessOf("remove_unrated")); true }),
      // Commons: the image import's page write (ImageImportHandler.writeImages: restore with the
      // changed files, then each changed file in the listing's order) and its monument-id mode
      // (writeMonumentIds: in page id order), and the file check (CommonsFileCheck.write)
      Path("import_images", 1, adminThinkMs,
        "job: commons_image_import writeImages (restore, then updateIn per changed file, listing order)",
        (_, rnd) => {
          val back = deletedPool.asScala.take(2).map(_.longValue()).toSeq
          // a page of the listing: `importPage` stored files, `importChanged` of them changed
          val page = (pages(rnd, importPage) ++ back).distinct
          val changed = Random.shuffle(page.filterNot(back.contains).take(importChanged)).map(changedImage(rnd, _))
          DB.localTx { implicit s =>
            // as ImageImportHandler.writeImages: the rounds of the restored and changed files
            // only, then the files in page order, then the writes
            val toRestore = ImageJdbc.deletedOrArchived(page)
            val changedIds = changed.map(_.pageId)
            RoundWrites.lockForFiles((toRestore ++ changedIds).distinct)
            DeletedFiles.restore(toRestore, alsoLock = changedIds)
            RoundWrites.lockFiles(changedIds)
            changed.foreach(ImageJdbc.updateIn)
          }
          back.foreach(p => deletedPool.remove(p))
          true
        }),
      Path("import_monuments", 1, adminThinkMs,
        "job: commons_image_import writeMonumentIds (updateMonumentIdIn, page id order)",
        (_, rnd) => {
          val changed = pages(rnd, 15).sorted.map(p => p -> monument(rnd, p))
          DB.localTx { implicit s =>
            RoundWrites.lockForFiles(changed.map(_._1)) // as writeMonumentIds
            changed.foreach { case (p, id) => ImageJdbc.updateMonumentIdIn(p, id) }
          }
          true
        }),
      // round_image's counts (P2a, V89): the background recompute, as modules.RoundCountsTask ticks
      Path("recount", 1, recountThinkMs,
        "background: RoundCountsRecompute.runOnce (RoundCountsTask's tick, windows of 2,000)",
        (_, _) => recompute.runOnce().windows > 0),
      Path("file_check", 1, adminThinkMs * 2,
        "background: CommonsFileCheck.write (markDeleted + updateFileInfo, then settle)",
        (_, rnd) => {
          val deleted = if (deletedPool.size < 20) pages(rnd, 2) else Nil
          val changed = pages(rnd, 3).filterNot(deleted.contains).map(changedImage(rnd, _))
          WriteTx.write { implicit s => // as CommonsFileCheck.write
            DeletedFiles.markDeleted(deleted, alsoLock = changed.map(_.pageId))
            changed.foreach(ImageJdbc.updateFileInfo)
          }
          DeletedFiles.settle(deleted)
          deleted.foreach(p => deletedPool.add(p))
          true
        })
    ).filter(p => pathFilter.matches(p.name))
  }

  // ── a run ──────────────────────────────────────────────────────────────────

  private final case class Outcome(variant: String, json: JsObject, text: String)

  private def runVariant(variant: String): Outcome = {
    // the settings without a repeat's `#n` (rr#2 is rr)
    val parts = variant.replaceFirst("#\\d+$", "").split("\\+").toSet
    // the app's pools run at READ COMMITTED (W1); `rr` runs the old default
    val rc = !parts.contains("rr")
    val retryAll = parts.contains("retry")
    coiJobsDone.set(0L) // per variant
    coiOpenJobsDone.set(0L)
    coiOpenVotesPaused.set(0L)

    root { c =>
      exec(c, "SET GLOBAL innodb_print_all_deadlocks = ON")
      exec(c, "SET GLOBAL max_connections = 1000")
      exec(c, s"SET GLOBAL innodb_lock_wait_timeout = $lockWaitTimeout")
      exec(c, s"SET GLOBAL TRANSACTION ISOLATION LEVEL ${if (rc) "READ COMMITTED" else "REPEATABLE READ"}")
    }
    // new connections take the global level: a fresh pool
    registerPool()
    SharedTestDb.truncateAll()
    root(Stripped.create)
    deletedPool.clear()
    retriedSteps.clear()
    clockWarnings.clear()
    val f = seedFixture()
    val recompute =
      new RoundCountsRecompute(RoundCountsRecompute.Settings(background = false))
    val ps = paths(f, recompute)
    root(c =>
      ps.foreach { p =>
        exec(c, s"CREATE USER IF NOT EXISTS '${userOf(p.name)}'@'%' IDENTIFIED BY '$password'")
        exec(c, s"GRANT ALL PRIVILEGES ON *.* TO '${userOf(p.name)}'@'%'")
      })
    // every path's pool runs at the level just set (HikariTestPool sets none of its own)
    val expected = if (rc) "READ-COMMITTED" else "REPEATABLE-READ"
    ("harness" +: ps.map(_.name)).foreach { t =>
      val previous = tag.get
      tag.set(t)
      val seen = try DB.readOnly(implicit s => sql"SELECT @@tx_isolation".map(_.string(1)).single().get)
      finally tag.set(previous)
      require(seen == expected, s"path $t runs at $seen, expected $expected")
    }
    println(s"[stress] $variant: every path's pool at $expected")
    val votesAtStart = DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM vote".map(_.long(1)).single().get)
    val logStart = SharedTestDb.container.container.getLogs().length
    val before = root(status(_, statusNames))
    val stats = ps.map(p => p.name -> new Stats).toMap
    val stop = new AtomicBoolean(false)
    val t0 = System.nanoTime()
    val threads = ps.flatMap { p =>
      (0 until p.threads).map { i =>
        val t = new Thread(
          () => {
            tag.set(p.name)
            val rnd = new Random(seed * 31 + p.name.hashCode + i)
            val st = stats(p.name)
            while (!stop.get()) {
              val start = System.nanoTime()
              var attempt = 0
              var done = false
              while (!done) {
                try {
                  if (p.run(f, rnd)) st.ok.incrementAndGet() else st.noop.incrementAndGet()
                  done = true
                } catch {
                  case e: Throwable if NonFatal(e) && DbErrors.isDeadlock(e) =>
                    st.deadlocks.incrementAndGet()
                    if ((retryAll || p.jobStep) && attempt < 3) {
                      attempt += 1; st.retries.incrementAndGet(); Thread.sleep(20L * attempt)
                    } else { st.failures.incrementAndGet(); st.sample(s"deadlock: ${e.getMessage}"); done = true }
                  case e: Throwable if NonFatal(e) && DbErrors.isLockWaitTimeout(e) =>
                    st.lockWaits.incrementAndGet(); st.failures.incrementAndGet();
                    st.sample(s"lock wait: ${e.getMessage}")
                    done = true
                  case e: Throwable if NonFatal(e) =>
                    st.failures.incrementAndGet()
                    val causes = Iterator.iterate(e: Throwable)(_.getCause).takeWhile(_ != null).take(4).map(
                      _.toString).mkString(" <- ")
                    st.sample(causes)
                    done = true
                }
              }
              st.latencies.add((System.nanoTime() - start) / 1e6)
              if (p.thinkMs > 0) Thread.sleep(rnd.nextInt(p.thinkMs * 2 + 1).toLong)
            }
          },
          s"stress-${p.name}-$i")
        t.setDaemon(true)
        t
      }
    }
    threads.foreach(_.start())
    Thread.sleep(seconds * 1000L)
    stop.set(true)
    threads.foreach(_.join(180000))
    val elapsed = (System.nanoTime() - t0) / 1e9
    val stuck = threads.filter(_.isAlive).map(_.getName)
    val after = root(status(_, statusNames))
    val log = SharedTestDb.container.container.getLogs().drop(logStart)
    val parsed = DeadlockLog.parse(log)

    // ── invariants ──
    // the counts brought up to date once the paths have stopped, as the next ticks would:
    // invariant 5 is then checked for every round that is clean. By a recompute of its own: the `recount` path's
    // may hold a recount part-way (a window found its round busy), which its next pass ends at the generation it
    // began from; a round a bulk writer changed since then stays not clean, with stale counts, until the pass
    // after that (`RoundCountsLockSpec`), and this is one pass
    val finalRecount = {
      val previous = tag.get
      tag.set("harness")
      try new RoundCountsRecompute(
          RoundCountsRecompute.Settings(background = false)).untilClean()
      finally tag.set(previous)
    }
    // the failed jobs: the distributes that failed their end check with every file left stripped by a removal, as
    // their failing steps recorded it, and the others (an end check with a file left unexplained, or with no record)
    val (endChecks, otherFailed) = DB.readOnly { implicit s =>
      sql"SELECT id FROM job WHERE status = 'failed' ORDER BY id".map(_.long(1)).list().flatMap(JobJdbc.findById(_))
    }.partition(job => isEndCheck(job) && Option(f.distribution.endChecks.get(job.id)).exists(_.explained))
    def failed(job: Job): String =
      describe(job) + Option(f.distribution.endChecks.get(job.id)).fold("")(check => s" (${check.describe})")
    val passSkips = f.distribution.passSkips.asScala.toSeq
    val checks = DB.readOnly { implicit s =>
      val ri = RoundImageInvariants.all()
      val criteriaRates = sql"""SELECT COUNT(*) FROM vote v
            WHERE v.round_id = ${f.criteria} AND v.rate <> (
              SELECT IF(COUNT(cr.id) = COUNT(rc.criterion_id) AND MIN(IFNULL(cr.rate, 0)) > 0, SUM(cr.rate), 0)
              FROM round_criterion rc LEFT JOIN criteria_rate cr ON cr.vote_id = v.id AND cr.criterion_id = rc.criterion_id
              WHERE rc.round_id = v.round_id)""".map(_.long(1)).single().get
      val foreignRates =
        sql"""SELECT COUNT(*) FROM criteria_rate cr JOIN vote v ON v.id = cr.vote_id
            WHERE NOT EXISTS (SELECT 1 FROM round_criterion rc WHERE rc.round_id = v.round_id AND rc.criterion_id = cr.criterion_id)"""
          .map(_.long(1)).single().get
      val monumentCopies = Seq("vote", "vote_aside").map { t =>
        t -> sql"SELECT COUNT(*) FROM ${SQLSyntax.createUnsafely(t)} v JOIN images i ON i.page_id = v.page_id WHERE NOT (v.monument_id <=> i.monument_id)"
          .map(_.long(1)).single().get
      }.toMap
      // the stale copies themselves (a residual window of the write-path plan's h6): table,
      // round, page, juror, the vote's copy and the image's monument id, 20 a table at most
      val monumentRows = Seq("vote", "vote_aside").flatMap { t =>
        sql"""SELECT v.round_id, v.page_id, v.jury_id, v.monument_id, i.monument_id
              FROM ${SQLSyntax.createUnsafely(t)} v JOIN images i ON i.page_id = v.page_id
              WHERE NOT (v.monument_id <=> i.monument_id) ORDER BY v.round_id, v.page_id, v.jury_id LIMIT 20"""
          .map(r =>
            s"$t round ${r.long(1)} page ${r.long(2)} juror ${r.long(3)} vote ${r.stringOpt(4).getOrElse("NULL")} " +
              s"image ${r.stringOpt(5).getOrElse("NULL")}").list()
      }
      val rounds = sql"SELECT id, freeze_count, distributing FROM round WHERE freeze_count <> 0 OR distributing <> 0"
        .map(r => s"round ${r.long(1)} freeze ${r.int(2)} distributing ${r.boolean(3)}").list()
      val jobs = sql"SELECT status, COUNT(*) FROM job GROUP BY status".map(r => r.string(1) -> r.long(2)).list().toMap
      val votes = sql"SELECT COUNT(*) FROM vote".map(_.long(1)).single().get
      // every round with counts, the conflicts rounds too
      val counted = f.all ++ Seq(f.coiRound, f.coiOpen)
      val notClean = counted.filterNot(RoundCounts.isClean(_))
      // a round left not clean: its generation, the generation of its last recount, its files marked
      val countsState = notClean.map(r =>
        r.toString ->
          RoundCounts.state(r).fold("gone")(st => s"gen ${st.gen} done ${st.genDone} dirty ${st.dirtyFiles}")).toMap
      val countDrift = counted.map(r => r.toString -> RoundCounts.drift(r).size).filter(_._2 > 0).toMap
      Json.obj(
        "countsNotClean" -> notClean,
        "countsState" -> countsState,
        "countDrift" -> countDrift,
        "finalRecount" -> Json.obj("windows" -> finalRecount.windows, "files" -> finalRecount.files,
          "changed" -> finalRecount.changed, "recounted" -> finalRecount.roundsRecounted,
          "skipped" -> finalRecount.skipped,
          "busy" -> finalRecount.busy),
        "roundImageViolations" -> ri.groupBy(_.invariant).map { case (k, v) => k.toString -> v.size },
        "roundImageViolationSamples" -> ri.take(10).map(_.toString),
        "criteriaVoteRateWrong" -> criteriaRates,
        "criteriaRateOfCriterionNotInRound" -> foreignRates,
        "monumentCopyWrong" -> monumentCopies,
        "monumentCopyWrongRows" -> monumentRows,
        "roundsLeftFrozen" -> rounds,
        "jobs" -> jobs,
        "votesAtStart" -> votesAtStart,
        "votesAtEnd" -> votes,
        "roundConflictsJobsDone" -> coiJobsDone.get, "roundConflictsOpenJobsDone" -> coiOpenJobsDone.get,
        "coiOpenVotesPaused" -> coiOpenVotesPaused.get,
        "distributeEndChecksFailed" -> endChecks.size,
        "distributeEndChecksFilesLeft" -> endChecks.flatMap(job => Option(f.distribution.endChecks.get(job.id))).map(
          _.left).sum,
        "otherFailedJobs" -> otherFailed.map(failed),
        "passSkips" -> passSkips
      )
    }

    def pct(xs: Seq[Double], q: Double) =
      if (xs.isEmpty) 0.0 else xs.sorted.apply(math.min(xs.size - 1, (q * xs.size).toInt))
    val perPath = ps.map { p =>
      val st = stats(p.name)
      val lat = st.latencies.asScala.map(_.doubleValue()).toSeq
      p.name -> Json.obj(
        "entry" -> p.entry, "threads" -> p.threads,
        "ok" -> st.ok.get, "noop" -> st.noop.get, "deadlocksCaught" -> st.deadlocks.get,
        "lockWaitTimeouts" -> st.lockWaits.get, "visibleFailures" -> st.failures.get, "retries" -> st.retries.get,
        "perSecond" -> BigDecimal((st.ok.get + st.noop.get) / elapsed).setScale(2, BigDecimal.RoundingMode.HALF_UP),
        "p50ms" -> BigDecimal(pct(lat, 0.5)).setScale(1, BigDecimal.RoundingMode.HALF_UP),
        "p95ms" -> BigDecimal(pct(lat, 0.95)).setScale(1, BigDecimal.RoundingMode.HALF_UP),
        "maxms" -> BigDecimal(if (lat.isEmpty) 0.0 else lat.max).setScale(1, BigDecimal.RoundingMode.HALF_UP),
        "samples" -> st.samples.asScala.toSeq
      )
    }
    val retried = retriedSteps.asScala.toSeq
    // each deadlock's victim as the paths saw it: a path's own deadlocks caught, and the steps the scheduler retried for
    // a job path (refix V2: the server log's "WE ROLL BACK TRANSACTION (n)" did not name the side that was rolled back)
    val seen = ps.map(p => p.name -> (stats(p.name).deadlocks.get + retried.count(_.startsWith(p.name + ":")))).toMap
    val deadlocks = DeadlockLog.attribute(parsed, seen)
    val leaps = clockWarnings.asScala.toSeq
    val invalid = WallTimeCheck.invalidReason(seconds, elapsed, leaps)
    val json = Json.obj(
      "variant" -> variant,
      "valid" -> invalid.isEmpty,
      "invalidReason" -> invalid,
      "clockWarnings" -> leaps,
      "parameters" -> Json.obj("seconds" -> seconds, "elapsed" -> elapsed, "images" -> imageCount,
        "jurors" -> jurorCount,
        "distribution" -> perImage, "chunkRows" -> chunkRows, "voteThreads" -> voteThreads,
        "adminThinkMs" -> adminThinkMs,
        "voteThinkMs" -> voteThinkMs, "lockWaitTimeout" -> lockWaitTimeout, "seed" -> seed,
        "isolation" -> (if (rc) "READ COMMITTED" else "REPEATABLE READ"),
        "importPage" -> importPage, "importChanged" -> importChanged, "retryAll" -> retryAll,
        "mariadb" -> SharedTestDb.Image),
      "server" -> Json.obj("deadlocks" -> (after("Innodb_deadlocks") - before("Innodb_deadlocks")),
        "rowLockWaits" -> (after("Innodb_row_lock_waits") - before("Innodb_row_lock_waits")),
        "rowLockTimeMs" -> (after("Innodb_row_lock_time") - before("Innodb_row_lock_time")),
        "rowLockTimeMaxMs" -> after("Innodb_row_lock_time_max")),
      "deadlockPairs" -> deadlocks.groupBy(_.pair).map { case (k, v) => k -> v.size }.toSeq.sortBy(-_._2)
        .map { case (k, n) =>
          Json.obj("pair" -> k, "count" -> n,
            "victim" -> deadlocks.filter(_.pair == k).groupBy(_.victim).map { case (v, xs) => v -> xs.size })
        },
      "deadlockLocks" -> deadlocks.groupBy(d => s"${d.pair}: ${d.locks}").map { case (k, v) =>
        k -> v.size
      }.toSeq.sortBy(-_._2).take(30)
        .map { case (k, n) => Json.obj("where" -> k, "count" -> n) },
      "stepRetries" -> retried.groupBy(_.takeWhile(_ != ':')).map { case (k, v) => k -> v.size },
      "stuckThreads" -> stuck,
      "paths" -> JsObject(perPath),
      "invariants" -> checks
    )
    val text = new StringBuilder
    invalid.foreach(reason => text ++= s"INVALID $variant: $reason\n")
    text ++= s"== $variant${if (invalid.isDefined) " (INVALID)" else ""}: ${f"$elapsed%.0f"} s, ${ps.map(_.threads).sum} threads, " +
      s"server deadlocks ${after("Innodb_deadlocks") - before("Innodb_deadlocks")}, " +
      s"row lock waits ${after("Innodb_row_lock_waits") - before("Innodb_row_lock_waits")}, steps retried ${retried.size}, " +
      s"round_conflicts jobs done ${coiJobsDone.get} (on the open round ${coiOpenJobsDone.get}; its votes answered " +
      s"round_paused ${coiOpenVotesPaused.get})\n"
    text ++= f"${"path"}%-18s ${"ops"}%7s ${"noop"}%6s ${"/s"}%7s ${"p50"}%7s ${"p95"}%8s ${"max"}%8s ${"dl"}%4s ${"lwt"}%4s ${"fail"}%5s ${"retry"}%5s\n"
    ps.foreach { p =>
      val st = stats(p.name)
      val lat = st.latencies.asScala.map(_.doubleValue()).toSeq
      text ++= f"${p.name}%-18s ${st.ok.get}%7d ${st.noop.get}%6d ${(st.ok.get + st.noop.get) / elapsed}%7.1f ${pct(lat, 0.5)}%7.1f ${pct(lat, 0.95)}%8.1f ${if (lat.isEmpty) 0.0 else lat.max}%8.1f ${st.deadlocks.get}%4d ${st.lockWaits.get}%4d ${st.failures.get}%5d ${st.retries.get}%5d\n"
    }
    text ++= "deadlock pairs (from the server's log; victim first):\n"
    deadlocks.groupBy(_.pair).toSeq.sortBy(-_._2.size).foreach { case (k, v) =>
      text ++= s"  ${v.size}x $k (victims: ${v.groupBy(_.victim).map { case (x, xs) => s"$x ${xs.size}" }.mkString(", ")})\n"
    }
    text ++= "deadlock shapes (path [statement] waits table.index lock):\n"
    deadlocks.groupBy(_.locks.replaceAll("\\d+", "N")).toSeq.sortBy(-_._2.size).take(25).foreach { case (k, v) =>
      text ++= s"  ${v.size}x $k\n"
    }
    text ++= s"distributes that failed their end check, every file left stripped by a test-only removal since it last " +
      s"had votes: ${endChecks.size}${if (endChecks.isEmpty) "" else endChecks.map(_.id).mkString(" (jobs ", ", ", ")")}\n"
    text ++= s"windows of a distribute's pass that left a file they went over without votes: ${passSkips.size}\n"
    passSkips.take(20).foreach(skip => text ++= s"  skipped: $skip\n")
    otherFailed.foreach(job => text ++= s"  failed: ${failed(job)}\n")
    text ++= s"invariants: ${Json.stringify(checks)}\n"
    (checks \ "monumentCopyWrongRows").asOpt[Seq[String]].getOrElse(Nil).foreach(row =>
      text ++= s"  stale monument copy: $row\n")
    if (stuck.nonEmpty) text ++= s"STUCK threads: ${stuck.mkString(", ")}\n"
    ps.foreach { p => stats(p.name).samples.asScala.foreach(s => text ++= s"  ${p.name}: $s\n") }

    val raw = new PrintWriter(new File(outDir, s"deadlocks-$variant.txt"), "UTF-8")
    try deadlocks.foreach(d => raw.println(d.raw + "\n"))
    finally raw.close()
    val serverLog = new PrintWriter(new File(outDir, s"server-log-$variant.txt"), "UTF-8")
    try serverLog.print(log)
    finally serverLog.close()
    Outcome(variant, json, text.toString)
  }

  def main(args: Array[String]): Unit = {
    val status = try {
      outDir.mkdirs()
      GlobalSettings.loggingSQLAndTime = LoggingSQLAndTimeSettings(enabled = false)
      val rootLogger =
        LoggerFactory.getLogger(ROOT_LOGGER_NAME).asInstanceOf[Logger]
      StepRetries.setContext(rootLogger.getLoggerContext)
      StepRetries.start()
      rootLogger.addAppender(StepRetries)
      SharedTestDb.init()
      val summary = new PrintWriter(new File(outDir, "summary.txt"), "UTF-8")
      val results = mutable.ListBuffer.empty[JsObject]
      try variants.foreach { v =>
          val o = runVariant(v)
          println(o.text)
          summary.println(o.text)
          summary.flush()
          results += o.json
          val w = new PrintWriter(new File(outDir, "results.json"), "UTF-8")
          try w.println(Json.prettyPrint(Json.toJson(results.toSeq)))
          finally w.close()
        }
      finally summary.close()
      println(s"[stress] results in ${outDir.getPath}")
      0
    } catch { case e: Throwable => e.printStackTrace(); 1 }
    sys.exit(status)
  }
}

/** Whether a variant's measurements describe the code or a host that slept (see `WritePathStress`). */
object WallTimeCheck {

  /** Elapsed time beyond the variant's `seconds` that is still a valid run (joins, a slow stop). */
  val SlackSeconds = 300

  /** HikariCP's housekeeper warnings for a forward leap or a retrograde change of the clock. */
  def isClockWarning(message: String): Boolean =
    message.contains("clock leap detected") || message.contains("Retrograde clock change detected")

  /** None for a valid variant, else why it is INVALID. Hikari's housekeeper warns the same way
    * when its thread was starved, so its reason says so.
    */
  def invalidReason(seconds: Int, elapsedSeconds: Double, clockWarnings: Seq[String]): Option[String] = {
    val reasons = Seq(
      Option.when(elapsedSeconds > seconds + SlackSeconds)(
        f"host slept or clock jumped: elapsed $elapsedSeconds%.0f s for a $seconds s run (more than ${seconds + SlackSeconds} s)"),
      Option.when(clockWarnings.nonEmpty)(
        s"host slept, clock jumped or threads starved: HikariCP logged ${clockWarnings.size} clock warning(s), " +
          s"first: ${clockWarnings.head.take(200)}")
    ).flatten
    Option.when(reasons.nonEmpty)(reasons.mkString("; "))
  }
}

/** The deadlocks MariaDB prints with `innodb_print_all_deadlocks`, by the stress paths' users. */
object DeadlockLog {

  final case class Deadlock(paths: Seq[String], victim: String, locks: String, raw: String) {
    def pair: String = paths.sorted.mkString(" x ")
  }

  private val User = """thread id \d+, OS thread handle \d+, query id \d+ \S+ s_([a-z_]+)""".r
  private val Lock = """index `?(\w+)`? of table `\w+`\.`(\w+)` trx id \d+ (.*?)(?: waiting)?$""".r
  private val Noise = """^\s*(\d+: (len|SQL)|Record lock|RECORD LOCKS space id .* heap no).*""".r

  /** The deadlocks with their victims as the paths counted them (`seen`: per path, the deadlocks it caught and the job
    * steps the scheduler retried for it), in order: a deadlock's victim is the one of its two paths with a count left
    * (each count used once); `?` when neither or both have one. The server log's own "(n)" is not read: on MariaDB 10.6
    * it named the other side.
    */
  def attribute(deadlocks: Seq[Deadlock], seen: Map[String, Long]): Seq[Deadlock] = {
    val left = mutable.Map(seen.toSeq: _*)
    deadlocks.map { d =>
      d.paths.distinct.filter(p => left.getOrElse(p, 0L) > 0) match {
        case Seq(one) => left(one) = left(one) - 1; d.copy(victim = one)
        case _        => d.copy(victim = "?")
      }
    }
  }

  def parse(log: String): Seq[Deadlock] =
    log.split("Transactions deadlock detected, dumping detailed information\\.").drop(1).toSeq.map { b =>
      val lines = b.linesIterator.filterNot(l => Noise.matches(l) || l.trim.isEmpty).toSeq
      val text = lines.mkString("\n")
      val sections = text.split("\\*\\*\\* \\(\\d\\) TRANSACTION:").drop(1).toSeq
      val sides = sections.map { t =>
        val ls = t.linesIterator.toSeq
        val user = ls.collectFirst {
          case l if User.findFirstMatchIn(l).isDefined => User.findFirstMatchIn(l).get.group(1)
        }
          .getOrElse("harness")
        val query = ls.dropWhile(l => User.findFirstMatchIn(l).isEmpty).drop(1).headOption.getOrElse("").trim
        val waiting = ls.dropWhile(!_.contains("WAITING FOR THIS LOCK TO BE GRANTED")).drop(1)
          .collectFirst {
            case l if Lock.findFirstMatchIn(l).isDefined =>
              val m = Lock.findFirstMatchIn(l).get; s"${m.group(2)}.${m.group(1)} ${m.group(3)}"
          }.getOrElse("?")
        (user, query, waiting)
      }
      val victimNo = """WE ROLL BACK TRANSACTION \((\d)\)""".r.findFirstMatchIn(text).map(_.group(1).toInt).getOrElse(0)
      val victim = sides.lift(victimNo - 1).map(_._1).getOrElse("?")
      val locks = sides.map { case (u, q, w) => s"$u [${q.take(70)}] waits $w" }.mkString(" / ")
      Deadlock(sides.map(_._1), victim, locks, text.take(8000))
    }
}
