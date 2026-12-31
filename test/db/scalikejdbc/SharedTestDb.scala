package db.scalikejdbc

import com.dimafeng.testcontainers.MariaDBContainer
import com.typesafe.config.ConfigFactory
import db.{Migrations, TestDbAddress, TestDocker}
import org.testcontainers.utility.DockerImageName
import scalikejdbc.SQL
import scalikejdbc.{ConnectionPool, DB}
import testkit.{LiveWikimedia, SharedWikimedia, SpecGate}
import ua.org.wikimedia.wlx.jury.Criterion
import wlxjury.build.TestForks

import java.sql.DriverManager
import java.util.concurrent.ConcurrentHashMap
import java.util.{Map => JMap}
import scala.jdk.CollectionConverters._
import scala.util.{Try, Using}

object SharedTestDb {

  /** The tables the cleanup keeps as the migrations left them, each for its reason; every other
    * table of the schema is emptied by [[truncateAll]] (once per JVM, at the first use of the database, and
    * before each example of a spec that still needs empty tables: [[testkit.CleanTablesEachExample]]). The
    * guard checks these keep their row counts.
    */
  private[scalikejdbc] val keptTables: Map[String, String] = Map(
    "flyway_schema_history" -> "Flyway's record of the migrations run",
    "criterion" -> "the criteria V83 ships; rows a test adds (id above them) are deleted",
    "legacy_password_retirement" -> "V81's one row, the grace period's end, which PasswordStorageSpec moves and puts back",
    "session_upgrade_window" -> "V80's one row, the window's end, which SessionsSpec sets"
  )

  /** A table the cleanup empties, or the part of a kept table it deletes (`where`), named in the
    * count's result by `label`.
    */
  private final case class Cleaned(name: String, where: Option[String] = None, autoIncrement: Boolean = false) {
    def rows: String = s"`$name`" + where.fold("")(" WHERE " + _)
    def label: String = name + where.fold("")(_ => " (added rows)")
  }

  /** Above this many rows a table is truncated, not deleted from: a DELETE costs per row, a
    * TRUNCATE about 1-2 ms whatever the size. A spec seeds a few rows a table; few seed hundreds.
    */
  private val DeleteAtMost = 1000

  /** Where every table's generated ids start, set once after the migrations; a DELETE leaves
    * AUTO_INCREMENT as it is, so they grow from here over a JVM's examples. Far above the ids
    * specs choose (contests 10, 20; a missing round 999999 stays missing), so a generated id
    * never takes one of them, whatever ran before in the JVM; and a spec that assumes ids from 1
    * fails every time, not in one order only (testing practices §2.5).
    */
  private[scalikejdbc] val FirstId = 1000000L

  /** The tables to clean and the kept tables' row counts, read from the schema once, right after
    * the migrations: a table a migration adds is cleaned without a change here.
    */
  private final case class Schema(cleaned: Seq[Cleaned], kept: Map[String, Long]) {

    /** One statement: each cleaned table's rows (counted up to DeleteAtMost + 1) and each kept
      * table's, so that an empty table costs an index probe, not a TRUNCATE.
      */
    val countSql: String = (
      cleaned.map(c =>
        s"SELECT '${c.label}' AS t, (SELECT COUNT(*) FROM (SELECT 1 FROM ${c.rows} LIMIT ${DeleteAtMost + 1}) x) AS n") ++
        kept.keys.toSeq.sorted.map(t => s"SELECT '$t' AS t, (SELECT COUNT(*) FROM `$t`) AS n")
    ).mkString(" UNION ALL ")
    val byLabel: Map[String, Cleaned] = cleaned.map(c => c.label -> c).toMap
  }

  private def readSchema(): Schema = DB.autoCommit { implicit session =>
    import scalikejdbc.SQL
    // AUTO_INCREMENT is NULL for a table without a generated id
    val tables = SQL("""SELECT TABLE_NAME, AUTO_INCREMENT IS NOT NULL FROM information_schema.TABLES
                       |WHERE TABLE_SCHEMA = DATABASE() AND TABLE_TYPE = 'BASE TABLE' ORDER BY TABLE_NAME""".stripMargin)
      .map(r => r.string(1) -> r.boolean(2)).list.apply()
    val missing = keptTables.keySet -- tables.map(_._1)
    require(missing.isEmpty, s"kept tables not in the schema: ${missing.mkString(", ")}")
    tables.collect { case (t, true) => SQL(s"ALTER TABLE `$t` AUTO_INCREMENT = $FirstId").execute.apply() }
    val criterion = Cleaned("criterion", Some(s"id > ${Criterion.Shipped.size}"))
    val cleaned =
      tables.collect { case (t, ai) if !keptTables.contains(t) => Cleaned(t, autoIncrement = ai) } :+ criterion
    val kept = keptTables.keys.toSeq.map(t =>
      t -> SQL(s"SELECT COUNT(*) FROM `$t`").map(_.long(1)).single.apply().getOrElse(0L)).toMap
    Schema(cleaned, kept)
  }

  @volatile private var _schema: Schema = _

  /** Empties every table the examples may have written (testing practices §2.1a): once per JVM, at the
    * first use of the database ([[init]]), and before each example of a spec that says it still needs empty
    * tables ([[testkit.CleanTablesEachExample]]); the other examples run beside the rows of the examples
    * before them, isolated by the ids the database assigns (§1.9a). One statement counts the rows of every table (the schema's, not a hand list), then only the
    * tables with rows are emptied, by a DELETE (microseconds, where a TRUNCATE of even an empty
    * table re-creates its file: 1-2 ms). The kept tables ([[keptTables]]) stay as the migrations
    * left them. The guard: after the deletes, the count runs again and every cleaned table must
    * be empty and every kept table at its count, or the example fails naming the tables.
    *
    * A DELETE doesn't reset AUTO_INCREMENT: generated ids grow from [[FirstId]] over a JVM's
    * examples. A table above [[DeleteAtMost]] rows is truncated instead, its ids going on from where
    * they were (a TRUNCATE alone would start them again from 1).
    */
  def truncateAll(): Unit = {
    require(initialized, "SharedTestDb must be initialized before truncateAll()")
    cleanTables()
  }

  /** [[truncateAll]] without its check that this object was initialised: SharedPlayApp's. */
  private[scalikejdbc] def cleanTables(): Unit = {
    cleanupsRefused.foreach(why => throw new IllegalStateException(why))
    // never under a lock spec's operation that may still write (HeldRoundLock)
    HeldRoundLock.requireNoStuckOperation()
    val s = _schema
    DB.autoCommit { implicit session =>
      import scalikejdbc.SQL
      def counts(): Seq[(String, Long)] = SQL(s.countSql).map(r => (r.string(1), r.long(2))).list.apply()
      // a cleaned table with rows, or a kept table off its count
      def unclean(c: Seq[(String, Long)]) = c.filter { case (t, n) => s.kept.get(t).fold(n > 0)(_ != n) }
      val before = counts()
      val dirty = before.filter { case (t, n) => !s.kept.contains(t) && n > 0 }
      dirty.foreach { case (t, n) =>
        val c = s.byLabel(t)
        // FOREIGN_KEY_CHECKS off for this statement only: a failure leaves the connection as it was
        if (n > DeleteAtMost && c.where.isEmpty) {
          // TRUNCATE starts the ids again from 1: they go on from where they were, as after a DELETE, so that an id
          // never comes back within the JVM
          val next = if (!c.autoIncrement) None
          else SQL(
            "SELECT AUTO_INCREMENT FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?")
            .bind(c.name).map(_.long(1)).single.apply()
          SQL(s"SET STATEMENT foreign_key_checks = 0 FOR TRUNCATE TABLE `${c.name}`").execute.apply()
          next.foreach(id => SQL(s"ALTER TABLE `${c.name}` AUTO_INCREMENT = ${id max FirstId}").execute.apply())
        } else SQL(s"SET STATEMENT foreign_key_checks = 0 FOR DELETE FROM ${c.rows}").update.apply()
      }
      // the guard: counted again after a delete (with none, the first count is the check)
      val left = unclean(if (dirty.isEmpty) before else counts())
      if (left.nonEmpty) throw new IllegalStateException(
        "the test tables are not clean after the cleanup (table: rows; a kept table's count from the migrations in brackets): " +
          left.map { case (t, n) => s"$t: $n" + s.kept.get(t).fold("")(k => s" [$k]") }.mkString(", "))
    }
    resetCaches()
  }

  /** The refusals of the examples running now, each by its own token: [[testkit.ReadOnlyFixtureSpec]]s' examples may
    * run beside one another (their write check scoped to their own rows).
    */
  private val cleanupsRefusedBy = new ConcurrentHashMap[Object, String]()

  private def cleanupsRefused: Option[String] = cleanupsRefusedBy.values.asScala.headOption

  /** `body` with every cleanup refused, `why` its error: [[truncateAll]], `SharedPlayApp`'s and the
    * production-filter apps' (`ProductionFilters.withSharedApp`, `withApp`, so `withCsrfApp`). A
    * [[testkit.ReadOnlyFixtureSpec]]'s example runs under it, since a cleanup would take its fixture
    * away. For the JVM while any such example runs: a spec that cleans runs alone in its fork (the serial group).
    */
  def refusingCleanups[T](why: String)(body: => T): T = {
    val token = new Object
    cleanupsRefusedBy.put(token, why)
    try body
    finally { val _ = cleanupsRefusedBy.remove(token) }
  }

  /** What runs before each example in place of the cleanup, which runs once per JVM ([[truncateAll]]):
    * the refusal to go on beside a lock spec's stuck operation ([[HeldRoundLock]]) and [[resetCaches]].
    * `testkit.DbSpec`'s, `testDbApp`'s and the other apps' (`OwnDbApp`, `security.ProductionFilters`).
    */
  def beforeExample(): Unit = {
    require(initialized, "SharedTestDb must be initialized before an example")
    HeldRoundLock.requireNoStuckOperation()
    resetCaches()
  }

  /** What a cleanup resets beside the tables: the caches keyed by ids. [[beforeExample]] and
    * [[testkit.ReadOnlyFixtureSpec]] call it before each example. Not the shared app's Wikimedia fakes: each
    * example's end with its own scope, and what the app keeps of their answers with them
    * ([[testkit.SharedWikimedia]]); here only what it keeps for keys no running example owns (an answer kept from a
    * refusal, which must not answer this example's call).
    */
  def resetCaches(): Unit = {
    SharedWikimedia.registry.forgetUnowned()
    // ids a spec chooses (contest 10) come again: drop what the caches hold for them
    RoundImageCounts.clear()
    ContestThumbSizes.clear()
    RegionCountCache.clear()
  }

  // Exposed so that the test apps (SharedDbApp) can reuse this container (one container per JVM).
  private var _url: String = _
  private var _user: String = _
  private var _password: String = _
  private var _driverClassName: String = _

  def jdbcUrl: String = { require(initialized); _url }
  def username: String = { require(initialized); _user }
  def password: String = { require(initialized); _password }
  def driverClassName: String = { require(initialized); _driverClassName }

  /** Lazily starts the container and wires the default ScalikeJDBC pool.
    *  Calling `init()` multiple times is safe — initialization happens once. A failure to
    *  start (Docker not answering, [[db.TestDocker]]) is kept: every spec fails at once.
    */
  lazy val initialized: Boolean = started.get

  private lazy val started: Try[Boolean] = Try(start())

  @volatile private var _started = false

  /** Whether the container has been started in this JVM, without starting it: a spec that runs
    * its own Play app (and so closes the default pool) re-registers the pool only then.
    */
  def isStarted: Boolean = _started

  /** The test server's settings, for the shared container and the specs that start a
    * MariaDB of their own (not the Gatling fixture's, which stays production-like): the
    * data directory on tmpfs (TRUNCATE drops and re-creates each table's file: 0.5-1 s per
    * `truncateAll` on disk, 30-40 ms on tmpfs; 98a8a79e:docs/plans/2026-11-01-open-followups.md,
    * "Database-heavy specs"), capped at 1 GB so a runaway spec fails ("table is full")
    * instead of filling the Docker VM's memory; and caches sized for the suite instead of
    * Testcontainers' my.cnf (a 16M buffer pool, a 5M redo log, 4 open tables). Sized for
    * memory as well (docs/plans/2026-11-30-test-framework-evaluation.md §12, "Memory of the
    * forks and their containers"): the pool at 64M, which holds the most data a spec keeps
    * (16-56 MB of pages in use in two full runs, outside the migration specs' scratch
    * databases); the redo log at 16M, since it lives on tmpfs at its full size; and glibc's
    * malloc at two arenas, where the default (8 per core) let the server's resident memory
    * climb from about 210 to 455 MB through a one-fork run while its own count of what it
    * uses (Memory_used) stayed at about 300 MB. Together about 260 MB less per container, at
    * the same speed. O_DIRECT doesn't work on tmpfs: fsync. Durability is moot on tmpfs.
    * max_allowed_packet stays at Testcontainers' 1M: DistributeImagesBatchSpec checks that a
    * distribution's batch fits it. Nothing here changes what a spec sees: the isolation level
    * (the pool's), sql_mode, character set and time zone are as before.
    */
  private[db] def forTests(container: MariaDBContainer): MariaDBContainer = {
    container.container.withTmpFs(JMap.of("/var/lib/mysql", "rw,size=1g"))
    container.container.withEnv("MALLOC_ARENA_MAX", "2")
    container.container.withCommand(
      "--innodb-flush-method=fsync",
      "--innodb-buffer-pool-size=64M",
      "--innodb-log-file-size=16M",
      "--table-open-cache=2000",
      "--table-definition-cache=1000",
      "--sort-buffer-size=2M",
      "--innodb-flush-log-at-trx-commit=0",
      "--innodb-doublewrite=0",
      // A leaked lock fails fast, naming the lock, instead of hanging the suite: row locks after
      // 10 s (default 50), metadata locks after 60 s (default a year). The lock specs wait
      // deliberately but briefly; CriteriaRateSpec sets its own 10 s.
      "--innodb-lock-wait-timeout=10",
      "--lock-wait-timeout=60"
    )
    // an opt-in profile's server options, after the suite's (MariaDbProfile)
    MariaDbProfile.extraServerArgs.foreach(args =>
      container.container.withCommand(container.container.getCommandParts ++ args: _*))
    container
  }

  /** Production's MariaDB; `-Dwlxjury.test.mariadb-image=mariadb:10.11.14` runs the specs on
    * another server version (the Flyway upgrade was checked on 10.11 this way).
    */
  val Image: String = sys.props.getOrElse("wlxjury.test.mariadb-image", "mariadb:10.6.22")

  /** The test server's version, (major, minor), e.g. (10, 6). Read on a connection of its own, outside the pool: its
    * first reader may be inside an example's transaction, where the pool refuses a second one (testing §2.4a).
    */
  lazy val serverVersion: (Int, Int) = {
    require(initialized)
    val version = Using.resource(DriverManager.getConnection(_url, _user, _password)) { c =>
      DB(c).readOnly(implicit s => SQL("SELECT VERSION()").map(_.string(1)).single.apply().getOrElse(""))
    }
    version.split("[.-]").take(2).map(_.toInt) match { case Array(major, minor) => (major, minor) }
  }

  /** Whether the server stores DESC index keys (MariaDB 10.8+; before, DESC is parsed and
    * ignored): V85 swaps the juror gallery's index only there.
    */
  def descendingIndexKeys: Boolean = serverVersion._1 * 1000 + serverVersion._2 >= 10008

  /** vote's index on (jury_id, round_id, rate, monument_id, page_id, voted_at): V82's name, or
    * V85's with rate descending; V99 added voted_at under either name.
    */
  def voteGalleryIndex: String =
    if (descendingIndexKeys) "vote_jury_round_ratedesc_mon_page_idx" else "vote_jury_round_rate_mon_page_idx"

  private def start(): Boolean = {
    val container = forTests(MariaDBContainer(
      dockerImageName = DockerImageName.parse(Image),
      dbName = "wlxjury",
      dbUsername = "WLXJURY_DB_USER",
      dbPassword = "WLXJURY_DB_PASSWORD",
      // a mapper's column names from this database only, not the migration specs' scratch ones (CurrentDatabaseColumnsSpec)
      urlParams = Map("nullDatabaseMeansCurrent" -> "true")
    ))
    TestDocker.start("the test database", container)
    // a failure after the start (Flyway, the pool) stops the container: `started` keeps the
    // failure, so no later spec starts another
    try configure(container)
    catch { case e: Throwable => Try(container.stop()); throw e }
  }

  @volatile private var _container: MariaDBContainer = _

  @volatile private var _columnsLoadedAtStart = false

  /** Whether the start ([[configure]]) completed [[MapperColumns.load]]: what `MapperColumnsSpec` checks, since
    * ScalikeJDBC's cache of the column names is JVM-wide and an earlier spec's read outside a session fills it too.
    */
  private[db] def columnsLoadedAtStart: Boolean = _columnsLoadedAtStart

  /** The shared container, for a spec that runs a client in it (mariadb-dump, mariadb). */
  private[db] def container: MariaDBContainer = { require(initialized); _container }

  private def configure(container: MariaDBContainer): Boolean = {
    _container = container
    // the container's own address where the host reaches it, else the mapped port
    _url = TestDbAddress.jdbcUrl("the test database", container)
    _user = container.username
    _password = container.password
    _driverClassName = container.driverClassName

    Class.forName(container.driverClassName)
    registerPools()

    MariaDbProfile.status("start", _url, container.password)
    Migrations.migrate(_url, container.username, container.password)
    MariaDbProfile.status("migrated", _url, container.password)
    _schema = readSchema()
    // the cleanup once per JVM: what the migrations wrote outside the kept tables, and the guard's first count
    cleanTables()
    // every mapper's column names, before any example: none borrows a second connection for them (testing §2.4a)
    _columnsLoadedAtStart = { MapperColumns.load(); true }

    Runtime.getRuntime.addShutdownHook(new Thread(() => {
      MariaDbProfile.finish(_url, container.password,
        Try(container.container.execInContainer("du", "-sk", "/var/lib/mysql").getStdout.trim).toOption)
      // a Play DataSourceConnectionPool left as the default throws on close (ScalikeJDBC's
      // DefaultDataSourceCloser; a HikariTestPool closes): stop the container anyway
      Try(ConnectionPool.closeAll())
      container.stop()
    }))

    _started = true
    true
  }

  /** The shared pool's size for the specs in flight in the JVM (testing practices §2.4; the pool rule of the
    * explicit-sessions plan's `parallel-specs`, decided 2026-12-22, then counted by specs2's threads in package 1):
    * specs2's threads plus 4 ([[TestForks.specs2Threads]]: 2N, at least 4), never below 8. One spec at a time (the
    * default) keeps the 8 the tests ran with on ScalikeJDBC's old commons-dbcp2 pool. The examples at once are at
    * most specs2's threads less the specs running (each holds one while it waits on its examples), at the tail of a
    * fork one spec's: counted by the specs in flight (N + 4), 5 in flight gave a spec 9 examples at once against a
    * pool of 9, each holding a connection and asking for a second (a mapper's first read of its column names, which
    * [[MapperColumns.load]] now does before any example). The
    * parallel spike (the test-cost plan's §12, "The pool") measured a peak of up to the examples in flight plus 4
    * (an example's code holding a second connection) and a pool of only the examples in flight starving; production's
    * pool is its own (30), untouched.
    */
  def poolSize(specsInFlight: Int): Int = math.max(MinPoolSize, TestForks.specs2Threads(specsInFlight) + PoolMargin)

  /** The shared pool's size in this JVM: [[poolSize]] for the specs in flight, unless `-Dwlxjury.test.pool-size=N` on
    * sbt's command line (build.sbt forwards it) sets it, for measuring another pool rule (the explicit-sessions plan's
    * `parallel-specs`, package 3: an app's examples at once borrow on the app's dispatchers too, testing practices §2.4).
    * Off by default.
    */
  def sharedPoolSize: Int =
    sys.props.get(PoolSizeProperty).flatMap(_.toIntOption).filter(_ > 0).getOrElse(poolSize(SpecGate.specsInFlight))

  val PoolSizeProperty = "wlxjury.test.pool-size"

  /** The shared pool's size one spec at a time, and its margin above specs2's threads ([[poolSize]]). */
  val MinPoolSize = 8
  val PoolMargin = 4

  /** ScalikeJDBC's default pool: a HikariCP pool, as production's (Play's, db.default.hikaricp),
    * at READ COMMITTED as production's (`transactionIsolation`, W1 of
    * docs/plans/2026-11-03-write-path-simplification.md; CriteriaRateSpec checks it). [[poolSize]]
    * connections at most for the specs in flight ([[SpecGate.specsInFlight]]): 8 one spec at a time,
    * where production has 30: one JVM of tests against one container needs no more.
    * Registering it makes ScalikeJDBC close the pool it replaces if that is a HikariTestPool (the
    * one a spec registered of its own); a replaced Play pool is not closed so (its close throws,
    * in ScalikeJDBC's background clean-up): Play closes it when the app stops. Each registration
    * sleeps 100 ms (ScalikeJDBC's `ConnectionPool.add`), so it is registered again only when
    * something replaced it ([[reregisterDefault]]).
    */
  private def registerPools(): Unit = {
    val registered = HikariTestPool(_url, _user, _password, name = "test-default", minimumIdle = 2,
      maximumPoolSize = sharedPoolSize, refuseNested = true)
    ConnectionPool.singleton(registered)
    pool = registered
    PoolPeak.start(() => Option(pool))
  }

  /** The shared pool last registered. */
  @volatile private var pool: HikariTestPool = _

  /** Whether ScalikeJDBC's default pool is the shared pool, open. */
  private[db] def isDefault: Boolean =
    ConnectionPool.isInitialized() && (ConnectionPool.get() eq pool) && !pool.hikari.isClosed

  /** Makes the shared container's pool ScalikeJDBC's default again, after an app that kept
    *  `PlayDBApiAdapterModule` (which made its Play pool the default, and closed it at its stop)
    *  or a spec's own pool replaced it. A no-op while the shared pool is still the default, as
    *  after an app of [[SharedDbApp]]: a registration sleeps 100 ms. Then the mappers' column names
    *  ([[MapperColumns.load]]): `PlayDBApiAdapter` empties ScalikeJDBC's cache of them at its app's stop; with
    *  the cache full, as after an app of [[SharedDbApp]], nothing is read.
    */
  def reregisterDefault(): Unit = {
    require(initialized, "SharedTestDb must be initialized before reregisterDefault()")
    if (!isDefault) registerPools()
    MapperColumns.load()
  }

  /** Call from spec `beforeAll()` to trigger lazy initialisation: the container, started once per JVM, and,
    * before any test app, the bots that refuse the live Wikimedia ([[LiveWikimedia.guardBots]]), and the vote gate's
    * wait of the tests' config ([[Round.VoteGateWait]], as an app's start sets it) for the specs that vote without one.
    */
  def init(): Unit = {
    LiveWikimedia.guardBots()
    Round.VoteGateWait.install(Round.VoteGateWait.from(ConfigFactory.load()))
    val _ = initialized
  }
}
