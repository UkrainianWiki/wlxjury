package db.scalikejdbc

import com.dimafeng.testcontainers.MariaDBContainer
import org.testcontainers.utility.DockerImageName
import scalikejdbc.{ConnectionPool, DB}

object SharedTestDb {

  /** Every data table; SharedPlayApp truncates the same list, so a new table is added once, here. */
  private[scalikejdbc] val dataTables = Seq(
    "account_change", "account_join_request", "account_token", "api_token", "job", "legacy_password_retired", "criteria_rate", "criteria_rate_orphan", "round_image_event", "round_image_dirty", "round_image", "vote", "vote_aside", "image_renames", "category_members", "comment",
    "criteria", "round_criterion", "round_user", "round_source_input", "round_source_file", "round_source", "user_contest", "user_identity", "images", "round", "users",
    "category", "monument", "contest_change", "series_admin", "contest_jury", "series"
  )

  def truncateAll(): Unit = {
    require(initialized, "SharedTestDb must be initialized before truncateAll()")
    // never under a lock spec's operation that may still write (HeldRoundLock)
    HeldRoundLock.requireNoStuckOperation()
    DB.autoCommit { implicit session =>
      import scalikejdbc.SQL
      SQL("SET FOREIGN_KEY_CHECKS=0").execute.apply()
      dataTables.foreach(t => SQL(s"TRUNCATE TABLE `$t`").execute.apply())
      // the catalogue keeps the criteria V83 ships, which no test adds
      SQL(s"DELETE FROM criterion WHERE id > ${org.intracer.wmua.Criterion.Shipped.size}").execute.apply()
      SQL("SET FOREIGN_KEY_CHECKS=1").execute.apply()
    }
    // TRUNCATE resets AUTO_INCREMENT, so round ids are reused
    RoundImageCounts.clear()
    RegionCountCache.clear()
  }

  // Exposed so that the test apps (SharedDbApp) can reuse this container (one container per JVM).
  private var _url: String            = _
  private var _user: String           = _
  private var _password: String       = _
  private var _driverClassName: String = _

  def jdbcUrl: String        = { require(initialized); _url }
  def username: String       = { require(initialized); _user }
  def password: String       = { require(initialized); _password }
  def driverClassName: String = { require(initialized); _driverClassName }

  /** Lazily starts the container and wires the default ScalikeJDBC pool.
   *  Calling `init()` multiple times is safe — initialization happens once. A failure to
   *  start (Docker not answering, [[db.TestDocker]]) is kept: every spec fails at once. */
  lazy val initialized: Boolean = started.get

  private lazy val started: scala.util.Try[Boolean] = scala.util.Try(start())

  @volatile private var _started = false

  /** Whether the container has been started in this JVM, without starting it: a spec that runs
    * its own Play app (and so closes the default pool) re-registers the pool only then. */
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
    container.container.withTmpFs(java.util.Map.of("/var/lib/mysql", "rw,size=1g"))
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
    MariaDbProfile.extraServerArgs.foreach(args => container.container.withCommand(container.container.getCommandParts ++ args: _*))
    container
  }

  /** Production's MariaDB; `-Dwlxjury.test.mariadb-image=mariadb:10.11.14` runs the specs on
    * another server version (the Flyway upgrade was checked on 10.11 this way).
    */
  val Image: String = sys.props.getOrElse("wlxjury.test.mariadb-image", "mariadb:10.6.22")

  /** The test server's version, (major, minor), e.g. (10, 6). */
  lazy val serverVersion: (Int, Int) = {
    require(initialized)
    val version = DB.readOnly { implicit s =>
      scalikejdbc.SQL("SELECT VERSION()").map(_.string(1)).single.apply().getOrElse("")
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
      dbName         = "wlxjury",
      dbUsername     = "WLXJURY_DB_USER",
      dbPassword     = "WLXJURY_DB_PASSWORD"
    ))
    db.TestDocker.start("the test database", container)
    // a failure after the start (Flyway, the pool) stops the container: `started` keeps the
    // failure, so no later spec starts another
    try configure(container)
    catch { case e: Throwable => scala.util.Try(container.stop()); throw e }
  }

  @volatile private var _container: MariaDBContainer = _

  /** The shared container, for a spec that runs a client in it (mariadb-dump, mariadb). */
  private[db] def container: MariaDBContainer = { require(initialized); _container }

  private def configure(container: MariaDBContainer): Boolean = {
    _container       = container
    _url             = container.jdbcUrl
    _user            = container.username
    _password        = container.password
    _driverClassName = container.driverClassName

    Class.forName(container.driverClassName)
    registerPools()

    MariaDbProfile.status("start", container.jdbcUrl, container.password)
    db.Migrations.migrate(container.jdbcUrl, container.username, container.password)
    MariaDbProfile.status("migrated", container.jdbcUrl, container.password)

    // Initialise the hasManyThrough association so that round.users is populated
    // when Round.findById / findAll is called without a Play application.
    Round.usersRef

    Runtime.getRuntime.addShutdownHook(new Thread(() => {
      MariaDbProfile.finish(container.jdbcUrl, container.password)
      // a Play DataSourceConnectionPool left as the default throws on close (ScalikeJDBC's
      // DefaultDataSourceCloser; a HikariTestPool closes): stop the container anyway
      scala.util.Try(ConnectionPool.closeAll())
      container.stop()
    }))

    _started = true
    true
  }

  /** ScalikeJDBC's default pool: a HikariCP pool, as production's (Play's, db.default.hikaricp),
    * at READ COMMITTED as production's (`transactionIsolation`, W1 of
    * docs/plans/2026-11-03-write-path-simplification.md; CriteriaRateSpec checks it). 8
    * connections at most, the size the tests ran with on ScalikeJDBC's old commons-dbcp2 pool,
    * where production has 30: one JVM of tests against one container needs no more.
    * Registering it makes ScalikeJDBC close the pool it replaces if that is a HikariTestPool (the
    * one a spec registered of its own); a replaced Play pool is not closed so (its close throws,
    * in ScalikeJDBC's background clean-up): Play closes it when the app stops. Each registration
    * sleeps 100 ms (ScalikeJDBC's `ConnectionPool.add`), so it is registered again only when
    * something replaced it ([[reregisterDefault]]).
    */
  private def registerPools(): Unit = {
    val registered = HikariTestPool(_url, _user, _password, name = "test-default", minimumIdle = 2, maximumPoolSize = 8)
    ConnectionPool.singleton(registered)
    pool = registered
  }

  /** The shared pool last registered. */
  @volatile private var pool: HikariTestPool = _

  /** Whether ScalikeJDBC's default pool is the shared pool, open. */
  private[db] def isDefault: Boolean =
    ConnectionPool.isInitialized() && (ConnectionPool.get() eq pool) && !pool.hikari.isClosed

  /** Makes the shared container's pool ScalikeJDBC's default again, after an app that kept
   *  `PlayDBApiAdapterModule` (which made its Play pool the default, and closed it at its stop)
   *  or a spec's own pool replaced it. A no-op while the shared pool is still the default, as
   *  after an app of [[SharedDbApp]]: a registration sleeps 100 ms. */
  def reregisterDefault(): Unit = {
    require(initialized, "SharedTestDb must be initialized before reregisterDefault()")
    if (!isDefault) registerPools()
  }

  /** Call from spec `beforeAll()` to trigger lazy initialisation. */
  def init(): Unit = { val _ = initialized }
}
