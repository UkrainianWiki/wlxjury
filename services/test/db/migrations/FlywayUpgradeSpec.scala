package db
package migrations

import db.scalikejdbc.AccountChangeJdbc
import db.scalikejdbc.SharedTestDb
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationVersion
import org.flywaydb.core.api.exception.FlywayValidateException
import org.specs2.mutable.Specification
import org.specs2.specification.{AfterAll, BeforeAll}
import org.testcontainers.utility.MountableFile
import play.api.libs.json.Json
import play.api.{Configuration, Mode}

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.sql.ResultSet
import java.sql.{Connection, DriverManager}
import scala.collection.mutable
import scala.io.Source
import scala.util.Try
import scala.util.Using

/** Flyway as the app runs it ([[Migrations]]), on databases of its own on the shared test
  * server (dropped after the spec):
  *  - a fresh database: every migration, V1 onward, no baseline;
  *  - production's state: test/resources/db/flyway-9.16.3-v70.sql, a database Flyway 9.16.3
  *    built up to V70 (schema, seeded rows and its flyway_schema_history), as production's
  *    history was written by 9.16.3 (and older). With production's settings it validates, the
  *    history rows 9.16.3 wrote stay as they are, and it reaches the same schema as a fresh one;
  *  - a fresh database Flyway 9.16.3 built (test/resources/db/flyway-9.16.3-fresh-v82.sql, all
  *    migrations up to V82): validates, keeps its history, migrates any later ones, and reaches
  *    the same schema;
  *  - production's settings refuse to start (Prod without `auto`) while a migration is pending,
  *    and refuse a migration numbered below the latest one that ran (outOfOrder off);
  *  - one check per migration of the latest deployed release that migrated the database and per
  *    unreleased migration: its rollback SQL gives back the previous schema and history, and it runs
  *    again. Each starts from a copy of one database migrated forward once (the walk,
  *    [[startAt]]), not a chain from V1 of its own, and takes its forward step on the walk too
  *    ([[walkTo]]): the copy's tables are new, the walk's carry the earlier instant changes, as
  *    production's do. A migration's rollback SQL is needed only to
  *    undo that release, so when a release that migrates is deployed, the checks of the migrations
  *    before it are deleted (workflow practices §7.4; a guard the app relies on is asserted in its
  *    table's DAO spec, db practices §8.8). Production runs 26.12.1's V116–V123: V116 on.
  *
  * Each run writes the schemas and histories it saw to target/flyway-evidence/<Flyway
  * version>/, to compare runs of two Flyway versions by hand (docs/plans/2026-11-03-flyway.md;
  * test/resources/db/flyway-9.16.3-fresh-history.txt is 9.16.3's fresh history, kept for
  * comparing production's checksums). `-Dgenerate.flywayFixture=true` (with Flyway 9.16.3
  * only) rewrote both fixtures; regenerating them needs a checkout with Flyway 9.16.3.
  */
class FlywayUpgradeSpec extends Specification with BeforeAll with AfterAll {
  // outside the serial group: its databases are its own (testkit.SerialGroupSpec's Beside, testing practices §2.7)
  sequential

  override def beforeAll(): Unit = SharedTestDb.init()

  private val databases = mutable.LinkedHashSet.empty[String]

  override def afterAll(): Unit = if (databases.nonEmpty) Using.resource(connect("")) { c =>
    run(c, databases.toSeq.map(name => s"DROP DATABASE IF EXISTS $name"))
  }

  /** The Flyway version on the classpath. */
  private val flywayVersion: String =
    Using.resource(Source.fromInputStream(
      classOf[Flyway].getClassLoader.getResourceAsStream("org/flywaydb/core/internal/version.txt"),
      "UTF-8"))(
      _.mkString.trim)

  private val fixture = Paths.get("test/resources/db/flyway-9.16.3-v70.sql")
  private val evidence = Paths.get("target/flyway-evidence", flywayVersion)
  private val oldFreshDump = Paths.get("test/resources/db/flyway-9.16.3-fresh-v82.sql")

  /** production.conf's db.default.migration (deployment.ProductionConfigSpec checks they're these). */
  private val production = Migrations.Settings(auto = true)

  private def jdbcUrl(db: String): String = SharedTestDb.jdbcUrl.replaceFirst("/wlxjury(\\?|$)", s"/$db$$1")

  private def connect(db: String): Connection =
    DriverManager.getConnection(jdbcUrl(db), "root", SharedTestDb.password)

  private def run(c: Connection, sqls: Seq[String]): Unit =
    Using.resource(c.createStatement())(st => sqls.foreach(st.execute))

  private def rows[A](c: Connection, sql: String)(f: ResultSet => A): List[A] =
    Using.resource(c.createStatement()) { st =>
      Using.resource(st.executeQuery(sql))(rs => Iterator.continually(rs).takeWhile(_.next()).map(f).toList)
    }

  private def emptyDb(name: String): Unit = {
    require(name != "wlxjury", "the shared test database")
    databases += name
    Using.resource(connect(""))(c => run(c, Seq(s"DROP DATABASE IF EXISTS $name", s"CREATE DATABASE $name")))
  }

  private def flyway(db: String, settings: Migrations.Settings = production) =
    Migrations.flyway(jdbcUrl(db), "root", SharedTestDb.password, settings)

  /** Runs a client in the shared container, as root. */
  private def inContainer(command: String): String = {
    val result = SharedTestDb.container.container.execInContainer("sh", "-c", command)
    require(result.getExitCode == 0, s"$command: ${result.getStderr}")
    result.getStdout
  }

  private def dump(db: String): String =
    inContainer(
      s"mariadb-dump --skip-dump-date --skip-lock-tables --no-tablespaces -uroot -p${SharedTestDb.password} $db")

  private def restore(file: Path, db: String): Unit = {
    emptyDb(db)
    SharedTestDb.container.container.copyFileToContainer(MountableFile.forHostPath(file.toAbsolutePath.toString),
      s"/tmp/$db.sql")
    inContainer(s"mariadb -uroot -p${SharedTestDb.password} $db < /tmp/$db.sql")
    ()
  }

  /** The schema, without the history table: each table's and view's CREATE statement (without
    * AUTO_INCREMENT counters or definers), the triggers, routines and events, and each table's
    * row count (the rows migrations seed).
    */
  private def schema(db: String): String = Using.resource(connect(db)) { c =>
    val tables = rows(c,
      "SELECT TABLE_NAME, TABLE_TYPE FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() " +
        "AND TABLE_NAME <> 'flyway_schema_history' ORDER BY TABLE_NAME")(
      rs => (rs.getString(1), rs.getString(2)))
    val creates = tables.map { case (t, kind) =>
      val create = rows(c, s"SHOW CREATE ${if (kind == "VIEW") "VIEW" else "TABLE"} `$t`")(_.getString(2)).head
      create.replaceAll(" AUTO_INCREMENT=\\d+", "").replaceAll(" DEFINER=`[^`]*`@`[^`]*`", "")
    }
    val counts = tables.collect { case (t, "BASE TABLE") =>
      s"$t: ${rows(c, s"SELECT COUNT(*) FROM `$t`")(_.getLong(1)).head} rows"
    }
    val others = rows(c,
      "SELECT CONCAT('trigger ', TRIGGER_NAME, ' ', ACTION_TIMING, ' ', EVENT_MANIPULATION, ' ', " +
        "EVENT_OBJECT_TABLE, ': ', ACTION_STATEMENT) FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA = DATABASE() " +
        "UNION ALL SELECT CONCAT(ROUTINE_TYPE, ' ', ROUTINE_NAME, ': ', ROUTINE_DEFINITION) FROM information_schema.ROUTINES " +
        "WHERE ROUTINE_SCHEMA = DATABASE() UNION ALL SELECT CONCAT('event ', EVENT_NAME, ': ', EVENT_DEFINITION) " +
        "FROM information_schema.EVENTS WHERE EVENT_SCHEMA = DATABASE()")(
      _.getString(1)).sorted
    (creates ++ others ++ counts).mkString("", ";\n\n", ";\n")
  }

  /** flyway_schema_history without its times: rank, version, description, type, script, checksum, success. */
  private def history(db: String): List[String] = Using.resource(connect(db)) { c =>
    rows(c,
      "SELECT installed_rank, version, description, type, script, checksum, success FROM flyway_schema_history " +
        "ORDER BY installed_rank")(
      rs => (1 to 7).map(rs.getString).mkString(" | "))
  }

  private def write(name: String, text: String): Unit = {
    Files.createDirectories(evidence)
    Files.write(evidence.resolve(name), text.getBytes(StandardCharsets.UTF_8))
    ()
  }

  /** The versions of conf/db/migration/default, as Flyway orders them (V55_1 is 55.1). */
  private val versions: List[String] =
    new File("conf/db/migration/default").listFiles().map(_.getName).toList
      .collect { case n if n.startsWith("V") => MigrationVersion.fromVersion(n.drop(1).split("__").head) }
      .sorted.map(_.getVersion)

  /** The versions up to `last`, included, whatever migrations come after it. */
  private def upTo(last: String): List[String] =
    versions.filter(v => MigrationVersion.fromVersion(v).compareTo(MigrationVersion.fromVersion(last)) <= 0)

  private lazy val freshSchema: String = {
    emptyDb("fw_fresh")
    flyway("fw_fresh").migrate()
    val s = schema("fw_fresh")
    write("fresh-schema.sql", s)
    write("fresh-history.txt", history("fw_fresh").mkString("\n"))
    s
  }

  /** A migration's statements, without its comments, to run again by hand. */
  private def statements(file: String): Seq[String] =
    new String(Files.readAllBytes(Paths.get("conf/db/migration/default", file)), "UTF-8")
      .linesIterator.filterNot(_.trim.startsWith("--")).mkString("\n").split(";").map(_.trim).filter(_.nonEmpty).toSeq

  /** The walk: one database migrated forward from V1 as far as the per-migration checks need, so that each check starts
    * from a copy of it instead of a chain of its own from V1.
    */
  private val walk = "fw_walk"
  private var walkAt: Option[MigrationVersion] = None

  /** The walk migrated to `version`, and its schema there. A check also takes its own migration's forward step here,
    * besides on its copy: a dump's tables are created afresh, without the instant changes InnoDB records on the
    * walk's (and production's), so only the walk shows that an `ALGORITHM=INSTANT` step still runs on that shape.
    */
  private def walkTo(version: String): String = {
    val target = MigrationVersion.fromVersion(version)
    if (walkAt.forall(_.compareTo(target) > 0)) emptyDb(walk)
    flyway(walk, production.copy(target = Some(version))).migrate()
    walkAt = Some(target)
    schema(walk)
  }

  /** `db`, a copy of the walk at `version` (its schema, rows and history, by `mariadb-dump`), and the walk's schema
    * there, which the check's rollback must give back. The walk only goes forward: asked for an earlier version (a
    * check run alone, then another), it starts again from V1.
    */
  private def startAt(version: String, db: String): String = {
    walkTo(version)
    emptyDb(db)
    val file = s"/tmp/$walk-$version.sql"
    inContainer(s"mariadb-dump --skip-dump-date --skip-lock-tables --no-tablespaces --routines --events " +
      s"-uroot -p${SharedTestDb.password} $walk > $file")
    inContainer(s"mariadb -uroot -p${SharedTestDb.password} $db < $file")
    val s = schema(walk)
    require(schema(db) == s && history(db) == history(walk), s"$db is not a copy of $walk at $version")
    s
  }

  "the V70 fixture" should {
    "be regenerated only with Flyway 9.16.3 (-Dgenerate.flywayFixture=true)" in {
      if (sys.props.get("generate.flywayFixture").isEmpty) skipped("pass -Dgenerate.flywayFixture=true to regenerate")
      flywayVersion === "9.16.3"
      emptyDb("fw_gen")
      flyway("fw_gen", production.copy(target = Some("70"))).migrate()
      Files.write(fixture, dump("fw_gen").getBytes(StandardCharsets.UTF_8))
      freshSchema must not(beEmpty[String])
      Files.write(oldFreshDump, dump("fw_fresh").getBytes(StandardCharsets.UTF_8))
      history("fw_gen").last must startWith(s"${versions.indexOf("70") + 1} | 70 |")
    }
  }

  "a fresh database" should {
    "run every migration from V1, without a baseline" in {
      freshSchema must not(beEmpty[String])
      val h = history("fw_fresh")
      h.map(_.split(" \\| ")(1)) === versions
      h.map(_.split(" \\| ")(3)).distinct === List("SQL")
      h.map(_.split(" \\| ").last).distinct === List("1")
    }
  }

  "a database whose history Flyway 9.16.3 wrote, at production's V70" should {
    "validate, keep that history and reach the schema of a fresh database" in {
      restore(fixture, "fw_v70")
      val before = history("fw_v70")
      before.map(_.split(" \\| ")(1)) === upTo("70")

      val fw = flyway("fw_v70")
      fw.migrate().success must beTrue
      fw.validate() must not(throwA[Throwable])

      val after = history("fw_v70")
      after.take(before.size) === before
      after.map(_.split(" \\| ")(1)) === versions
      after.drop(before.size).map(_.split(" \\| ").last).distinct === List("1")

      val s = schema("fw_v70")
      write("upgraded-from-9.16.3-v70-schema.sql", s)
      write("upgraded-from-9.16.3-v70-history.txt", after.mkString("\n"))
      s === freshSchema
    }
  }

  "a fresh database built by Flyway 9.16.3" should {
    "validate with this Flyway, keep its history and reach the schema of a fresh database" in {
      restore(oldFreshDump, "fw_old_fresh")
      val before = history("fw_old_fresh")
      before.map(_.split(" \\| ")(1)) === upTo("82")
      val fw = flyway("fw_old_fresh")
      fw.migrate().success must beTrue
      fw.validate() must not(throwA[Throwable])
      history("fw_old_fresh").take(before.size) === before
      schema("fw_old_fresh") === freshSchema
    }
  }

  "the app's start with production's settings but without auto" should {
    "refuse while a migration is pending, without changing the database" in {
      emptyDb("fw_pending")
      val config = Configuration(
        "db.default.url" -> jdbcUrl("fw_pending"), "db.default.username" -> "root",
        "db.default.password" -> SharedTestDb.password, "db.default.migration.auto" -> false,
        "db.default.migration.validateOnMigrate" -> true, "db.default.migration.initOnMigrate" -> false,
        "db.default.migration.cleanDisabled" -> true, "db.default.migration.cleanOnValidationError" -> false,
        "db.default.migration.ignoreMigrationPatterns" -> Seq.empty[String])
      Migrations.onStart(config, Mode.Prod) must throwA[Migrations.PendingMigrations]
      Using.resource(connect("fw_pending")) { c =>
        rows(c, "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE()")(_.getInt(1)) === List(
          0)
      }
    }
  }

  "a migration numbered below the latest one that ran" should {
    "be refused with production's settings (outOfOrder off), so the second of two to deploy is renumbered" in {
      // V103, retired: V104 shipped while round lineage held it (the roadmap's "Migration numbers")
      if (versions.contains("103")) skipped("V103 exists now: pick another free number below the latest")
      else {
        // a stand-in, in a location of its own beside the real ones
        val dir = Paths.get("target", "flyway-v103-check").toAbsolutePath
        Files.createDirectories(dir)
        Files.write(dir.resolve("V103__Reserved_round_status.sql"), "DO 0;\n".getBytes(StandardCharsets.UTF_8))
        val withV103 = production.copy(locations = Seq(Migrations.DefaultLocation, s"filesystem:$dir"))
        freshSchema must not(beEmpty[String]) // fw_fresh: every migration, V104 and later among them
        val before = history("fw_fresh")
        (flyway("fw_fresh", withV103).validate() must throwA[FlywayValidateException](message = "103")) and
          (flyway("fw_fresh", withV103).migrate() must throwA[FlywayValidateException]) and
          (history("fw_fresh") === before).toResult
      }
    }
  }

  /* The per-migration checks, of the latest deployed release that migrated (26.12.1: V116–V123) and the unreleased
   * migrations, each on a copy of the walk at the migration before it (startAt): forward with rows the previous release
   * wrote, its statements run again, its rollback SQL back to the previous schema and history, and forward again. When
   * a release that migrates is deployed, the checks before its first migration are deleted (workflow practices §7.4).
   */

  /** V116's rollback SQL after reopen (the script's last comment): the thresholds rounded to 2 places, the
    * column narrowed back.
    */
  private val v116Rollback = Seq(
    "UPDATE round SET prev_min_avg_rate = ROUND(prev_min_avg_rate, 2), created_at = created_at " +
      "WHERE prev_min_avg_rate <> ROUND(prev_min_avg_rate, 2)",
    "ALTER TABLE round MODIFY COLUMN prev_min_avg_rate DECIMAL(4, 2) NULL DEFAULT NULL",
    "DELETE FROM flyway_schema_history WHERE version = '116'")

  "V116's threshold precision" should {
    "run after V115, keep the stored thresholds, store 4 places and large sums exactly, rerun as a no-op, and roll back" in {
      val before = versions.takeWhile(_ != "116").last
      val previous = startAt(before, "fw_v116")
      Using.resource(connect("fw_v116"))(c =>
        run(c,
          Seq(
            "INSERT INTO round (id, number, contest_id, prev_min_avg_rate, created_at) " +
              "VALUES (1, 1, 1, 7.25, '2020-01-02 03:04:05'), (2, 2, 1, NULL, '2020-01-02 03:04:05')")))
      flyway("fw_v116", production.copy(target = Some("116"))).migrate().success must beTrue
      val once = schema("fw_v116")
      def tablesOnly(s: String) = s.split(";\n\n").filterNot(_.matches("(?s)^\\w+: \\d+ rows.*")).mkString(";\n\n")
      // the forward step on the walk too, as production takes it (walkTo)
      val walked = tablesOnly(walkTo("116"))
      def values(db: String) = Using.resource(connect(db))(c =>
        rows(c, "SELECT prev_min_avg_rate, created_at FROM round ORDER BY id")(rs =>
          Option(rs.getBigDecimal(1)).map(_.toPlainString) -> rs.getString(2)))
      val existing = values("fw_v116")
      Using.resource(connect("fw_v116"))(c =>
        run(c,
          Seq(
            "INSERT INTO round (id, number, contest_id, prev_min_avg_rate) VALUES (3, 3, 1, 9.9091), (4, 4, 1, 123.4567), " +
              "(5, 5, 1, 999999.9999)")))
      val stored = values("fw_v116").map(_._1)
      (walked === tablesOnly(once)) and (history("fw_v116").map(_.split(" \\| ")(1)) === upTo("116")) and
        (history("fw_v116").map(_.split(" \\| ")(1)) must contain("115")) and
        (existing === List(Some("7.2500") -> "2020-01-02 03:04:05", None -> "2020-01-02 03:04:05")) and
        (stored === List(Some("7.2500"), None, Some("9.9091"), Some("123.4567"), Some("999999.9999"))) and {
          Using.resource(connect("fw_v116"))(c => run(c, Seq("DELETE FROM round WHERE id > 2")))
          Using.resource(connect("fw_v116"))(c => run(c, statements("V116__Round_prev_min_avg_rate_precision.sql")))
          (schema("fw_v116") === once) and (values("fw_v116").map(_._1) === List(Some("7.2500"), None))
        } and {
          Using.resource(connect("fw_v116"))(c =>
            run(c,
              Seq(
                "INSERT INTO round (id, number, contest_id, prev_min_avg_rate) VALUES (3, 3, 1, 9.9091)")))
          Using.resource(connect("fw_v116"))(c => run(c, v116Rollback))
          (history("fw_v116").map(_.split(" \\| ")(1)) === upTo(before)) and
            (values("fw_v116").map(_._1) === List(Some("7.25"), None, Some("9.91"))) and {
              Using.resource(connect("fw_v116"))(c => run(c, Seq("DELETE FROM round WHERE id > 2")))
              tablesOnly(schema("fw_v116")) === tablesOnly(previous)
            } and
            (flyway("fw_v116", production.copy(target = Some("116"))).migrate().success must beTrue) and
            (tablesOnly(schema("fw_v116")) === tablesOnly(once))
        }
    }
  }

  /** V119's rollback SQL after reopen (the script's last comment): the three columns dropped. */
  private val v119Rollback = Seq(
    "ALTER TABLE round DROP COLUMN IF EXISTS directions, DROP COLUMN IF EXISTS coordinator_note, " +
      "DROP COLUMN IF EXISTS deadline",
    "DELETE FROM flyway_schema_history WHERE version = '119'")

  "V119's round directions, coordinator note and deadline" should {
    "run after V118 instantly, keep the rounds as they were, take the values, rerun as a no-op, and roll back" in {
      val before = versions.takeWhile(_ != "119").last
      val previous = startAt(before, "fw_v119")
      Using.resource(connect("fw_v119"))(c =>
        run(c,
          Seq(
            "INSERT INTO round (id, number, contest_id, name, created_at) VALUES (1, 1, 1, 'R1', '2020-01-02 03:04:05')")))
      flyway("fw_v119", production.copy(target = Some("119"))).migrate().success must beTrue
      val once = schema("fw_v119")
      def tablesOnly(s: String) = s.split(";\n\n").filterNot(_.matches("(?s)^\\w+: \\d+ rows.*")).mkString(";\n\n")
      // the forward step on the walk too, as production takes it (walkTo)
      val walked = tablesOnly(walkTo("119"))
      def values(db: String) = Using.resource(connect(db))(c =>
        rows(c, "SELECT name, directions, coordinator_note, deadline, created_at FROM round ORDER BY id")(rs =>
          (rs.getString(1), Option(rs.getString(2)), Option(rs.getString(3)), Option(rs.getString(4)), rs.getString(5))))
      val existing = values("fw_v119")
      Using.resource(connect("fw_v119"))(c =>
        run(c,
          Seq(
            "UPDATE round SET directions = 'Дивіться уважно 📷', coordinator_note = 'Note', deadline = '2026-12-15', " +
              "created_at = created_at WHERE id = 1")))
      val stored = values("fw_v119")
      // instant, as V118: a server that would copy `round` refuses it (it ran here, on 10.6)
      (statements("V119__Round_directions_deadline.sql").exists(
        _.contains("ALGORITHM=INSTANT, LOCK=NONE")) must beTrue) and
        (walked === tablesOnly(once)) and (history("fw_v119").map(_.split(" \\| ")(1)) === upTo("119")) and
        (history("fw_v119").map(_.split(" \\| ")(1)) must contain("118")) and
        (existing === List(("R1", None, None, None, "2020-01-02 03:04:05"))) and
        (stored === List(
          ("R1", Some("Дивіться уважно 📷"), Some("Note"), Some("2026-12-15"), "2020-01-02 03:04:05"))) and
        {
          Using.resource(connect("fw_v119"))(c =>
            run(c,
              Seq(
                "UPDATE round SET directions = NULL, coordinator_note = NULL, deadline = NULL, created_at = created_at")))
          Using.resource(connect("fw_v119"))(c => run(c, statements("V119__Round_directions_deadline.sql")))
          schema("fw_v119") === once
        } and {
          Using.resource(connect("fw_v119"))(c => run(c, v119Rollback))
          (history("fw_v119").map(_.split(" \\| ")(1)) === upTo(before)) and
            (tablesOnly(schema("fw_v119")) === tablesOnly(previous)) and
            (flyway("fw_v119", production.copy(target = Some("119"))).migrate().success must beTrue) and
            (tablesOnly(schema("fw_v119")) === tablesOnly(once))
        }
    }
  }

  /** V120's rollback SQL after reopen (the script's last comment): the proposed versions deleted first, then the
    * key, the index and the column.
    */
  private val v120Rollback = Seq(
    "DELETE FROM round_source WHERE preview_job_id IS NOT NULL",
    "ALTER TABLE round_source DROP FOREIGN KEY IF EXISTS round_source_preview_job_fk",
    "ALTER TABLE round_source DROP INDEX IF EXISTS round_source_preview_job_idx, DROP COLUMN IF EXISTS preview_job_id",
    "DELETE FROM flyway_schema_history WHERE version = '120'")

  "V120's proposed source versions" should {
    "run after V119 without copying round_source, keep its versions applied, cascade from the job, rerun as a no-op, " +
      "and roll back" in {
        val before = versions.takeWhile(_ != "120").last
        val previous = startAt(before, "fw_v120")
        Using.resource(connect("fw_v120"))(c =>
          run(c,
            Seq(
              "INSERT INTO contest_jury (id, name, year, country) VALUES (1, 'WLM', 2026, 'Ukraine')",
              "INSERT INTO round (id, number, contest_id, created_at) VALUES (1, 1, 1, '2020-01-02 03:04:05')",
              "INSERT INTO round_source (id, round_id, contest_id, checked_by, mode) VALUES (1, 1, 1, 7, 'list')",
              "INSERT INTO round_source_input (source_id, line_number, submitted, outcome) VALUES (1, 1, 'File:A.jpg', 'pending')")))
        flyway("fw_v120", production.copy(target = Some("120"))).migrate().success must beTrue
        val once = schema("fw_v120")
        def tablesOnly(s: String) = s.split(";\n\n").filterNot(_.matches("(?s)^\\w+: \\d+ rows.*")).mkString(";\n\n")
        // the forward step on the walk too, as production takes it (walkTo)
        val walked = tablesOnly(walkTo("120"))
        def versionsOf(db: String) = Using.resource(connect(db))(c =>
          rows(c, "SELECT id, preview_job_id FROM round_source ORDER BY id")(rs =>
            rs.getLong(1) -> Option(rs.getObject(2)).map(_.toString)))
        val existing = versionsOf("fw_v120")
        def refused(
            sql: String): Boolean = Using.resource(connect("fw_v120"))(c => Try(run(c, Seq(sql))).isFailure)
        // a proposed version of a job: deleted with its job, its lines with it; no job, refused
        val noJob = refused("INSERT INTO round_source (id, round_id, contest_id, checked_by, mode, preview_job_id) " +
          "VALUES (3, 1, 1, 7, 'list', 999)")
        Using.resource(connect("fw_v120"))(c =>
          run(c,
            Seq(
              "INSERT INTO job (id, kind, status, params, state) VALUES (5, 'round_source_preview', 'done', '{}', '{}')",
              "INSERT INTO round_source (id, round_id, contest_id, checked_by, mode, preview_job_id) VALUES (2, 1, 1, 7, 'list', 5)",
              "INSERT INTO round_source_input (source_id, line_number, submitted, outcome) VALUES (2, 1, 'File:B.jpg', 'pending')")))
        val proposed = versionsOf("fw_v120")
        val statements120 = statements("V120__Round_source_preview_version.sql")
        // replayed with a proposed version stored: kept, still its job's, the key still there (the cascade below)
        Using.resource(connect("fw_v120"))(c => run(c, statements120))
        val replayed = versionsOf("fw_v120")
        Using.resource(connect("fw_v120"))(c => run(c, Seq("DELETE FROM job WHERE id = 5")))
        val afterJobDeleted = versionsOf("fw_v120")
        val lines =
          Using.resource(connect("fw_v120"))(c => rows(c, "SELECT source_id FROM round_source_input")(_.getLong(1)))
        (statements120.exists(_.contains("ALGORITHM=INSTANT, LOCK=NONE")) must beTrue) and
          (statements120.count(_.contains("ALGORITHM=INSTANT")) === 2) and
          (walked === tablesOnly(once)) and (history("fw_v120").map(_.split(" \\| ")(1)) === upTo("120")) and
          (history("fw_v120").map(_.split(" \\| ")(1)) must contain("119")) and
          (existing === List(1L -> None)) and (noJob must beTrue) and
          (proposed === List(1L -> None, 2L -> Some("5"))) and (replayed === proposed) and
          (afterJobDeleted === List(1L -> None)) and
          (lines === List(1L)) and {
            Using.resource(connect("fw_v120"))(c => run(c, statements120))
            tablesOnly(schema("fw_v120")) === tablesOnly(once)
          } and {
            Using.resource(connect("fw_v120"))(c =>
              run(c,
                Seq(
                  "INSERT INTO job (id, kind, status, params, state) VALUES (6, 'round_source_preview', 'done', '{}', '{}')",
                  "INSERT INTO round_source (id, round_id, contest_id, checked_by, mode, preview_job_id) VALUES (4, 1, 1, 7, 'list', 6)")))
            Using.resource(connect("fw_v120"))(c => run(c, v120Rollback))
            (history("fw_v120").map(_.split(" \\| ")(1)) === upTo(before)) and
              (Using.resource(connect("fw_v120"))(c => rows(c, "SELECT id FROM round_source")(_.getLong(1))) === List(
                1L)) and
              (tablesOnly(schema("fw_v120")) === tablesOnly(previous)) and
              (flyway("fw_v120", production.copy(target = Some("120"))).migrate().success must beTrue) and
              (tablesOnly(schema("fw_v120")) === tablesOnly(once))
          }
      }
  }

  /** V121's rollback SQL after reopen (the script's last comment): a list's date dispositions made
    * `ineligible`, the disposition check put back, the columns dropped.
    */
  private val v121Rollback = Seq(
    "UPDATE round_source_file SET disposition = 'ineligible' WHERE disposition IN ('early', 'late', 'unknown', 'no_time')",
    "ALTER TABLE round_source_file DROP CONSTRAINT IF EXISTS round_source_file_disposition_chk, " +
      "ADD CONSTRAINT round_source_file_disposition_chk CHECK (BINARY disposition IN ('eligible', 'ineligible', 'deleted'))",
    "ALTER TABLE round DROP COLUMN IF EXISTS upload_rule, DROP COLUMN IF EXISTS upload_start_ms, " +
      "DROP COLUMN IF EXISTS upload_end_ms, DROP COLUMN IF EXISTS upload_zone",
    "ALTER TABLE contest_jury DROP COLUMN IF EXISTS upload_first_day, DROP COLUMN IF EXISTS upload_last_day, " +
      "DROP COLUMN IF EXISTS timezone",
    "DELETE FROM flyway_schema_history WHERE version = '121'")

  "V121's upload period and upload-date rule" should {
    "run after the migration before it, keep contests and rounds without a period or rule, take the values and the date dispositions, rerun as a no-op, and roll back" in {
      val before = versions.takeWhile(_ != "121").last
      val previous = startAt(before, "fw_v121")
      Using.resource(connect("fw_v121"))(c =>
        run(c,
          Seq(
            "INSERT INTO contest_jury (id, name, year, country) VALUES (1, 'WLE', 2026, 'Ukraine')",
            "INSERT INTO round (id, number, contest_id, name, created_at) VALUES (1, 1, 1, 'R1', '2020-01-02 03:04:05')",
            "INSERT INTO round_source (id, round_id, contest_id, checked_by, mode) VALUES (1, 1, 1, 1, 'list')",
            "INSERT INTO round_source_file (source_id, page_id, disposition) VALUES (1, 10, 'eligible')")))
      flyway("fw_v121", production.copy(target = Some("121"))).migrate().success must beTrue
      val once = schema("fw_v121")
      def tablesOnly(s: String) = s.split(";\n\n").filterNot(_.matches("(?s)^\\w+: \\d+ rows.*")).mkString(";\n\n")
      // the forward step on the walk too, as production takes it (walkTo)
      val walked = tablesOnly(walkTo("121"))
      def contests(db: String) = Using.resource(connect(db))(c =>
        rows(c, "SELECT upload_first_day, upload_last_day, timezone FROM contest_jury ORDER BY id")(rs =>
          (Option(rs.getString(1)), Option(rs.getString(2)), rs.getString(3))))
      def rounds(db: String) = Using.resource(connect(db))(c =>
        rows(c, "SELECT upload_rule, upload_start_ms, upload_end_ms, upload_zone, created_at FROM round ORDER BY id")(
          rs =>
            (Option(rs.getString(1)), Option(rs.getString(2)), Option(rs.getString(3)), Option(rs.getString(4)),
              rs.getString(5))))
      val existing = (contests("fw_v121"), rounds("fw_v121"))
      Using.resource(connect("fw_v121"))(c =>
        run(c,
          Seq(
            "INSERT INTO contest_jury (id, name, year, country) VALUES (2, 'WLM', 2026, 'Nepal')",
            "UPDATE contest_jury SET upload_first_day = '2026-05-01', upload_last_day = '2026-05-31', timezone = 'Asia/Kathmandu' WHERE id = 1",
            "UPDATE round SET upload_rule = 'custom', upload_start_ms = 1777582800000, upload_end_ms = 1780261200000, " +
              "upload_zone = 'Europe/Kyiv', created_at = created_at WHERE id = 1",
            "INSERT INTO round_source_file (source_id, page_id, disposition) VALUES (1, 11, 'early'), (1, 12, 'late'), (1, 13, 'unknown'), (1, 14, 'no_time')")))
      val stored = (contests("fw_v121"), rounds("fw_v121"))
      val refusesOther = Try(Using.resource(connect("fw_v121"))(c =>
        run(c,
          Seq(
            "INSERT INTO round_source_file (source_id, page_id, disposition) VALUES (1, 15, 'held')"
          ))))
      (statements("V121__Upload_period.sql").count(_.contains("ALGORITHM=INSTANT, LOCK=NONE")) === 2) and
        (walked === tablesOnly(once)) and (history("fw_v121").map(_.split(" \\| ")(1)) === upTo("121")) and
        (existing === ((List((None, None, "Europe/Kyiv")), List((None, None, None, None, "2020-01-02 03:04:05"))))) and
        (stored === ((List((Some("2026-05-01"), Some("2026-05-31"), "Asia/Kathmandu"), (None, None, "Europe/Kyiv")),
          List((Some("custom"), Some("1777582800000"), Some("1780261200000"), Some("Europe/Kyiv"),
            "2020-01-02 03:04:05"))))) and
        (refusesOther must beFailedTry) and
        {
          // the rows the next test's rollback turns back: a rerun keeps them and the schema as it was
          Using.resource(connect("fw_v121"))(c => run(c, statements("V121__Upload_period.sql")))
          tablesOnly(schema("fw_v121")) === tablesOnly(once)
        } and {
          Using.resource(connect("fw_v121"))(c => run(c, v121Rollback))
          val dispositions = Using.resource(connect("fw_v121"))(c =>
            rows(c, "SELECT page_id, disposition FROM round_source_file ORDER BY page_id")(rs =>
              (rs.getLong(1), rs.getString(2))))
          (history("fw_v121").map(_.split(" \\| ")(1)) === upTo(before)) and
            (dispositions === List(10L -> "eligible", 11L -> "ineligible", 12L -> "ineligible", 13L -> "ineligible",
              14L -> "ineligible")) and
            (tablesOnly(schema("fw_v121")) === tablesOnly(previous)) and
            (flyway("fw_v121", production.copy(target = Some("121"))).migrate().success must beTrue) and
            (tablesOnly(schema("fw_v121")) === tablesOnly(once))
        }
    }
  }

  /** V122's rollback SQL after reopen (the script's last comment): the Commons category versions read as
    * `category`, the mode check put back.
    */
  private val v122Rollback = Seq(
    "UPDATE round_source SET mode = 'category' WHERE mode = 'commons_category'",
    "ALTER TABLE round_source DROP CONSTRAINT IF EXISTS round_source_mode_chk, " +
      "ADD CONSTRAINT round_source_mode_chk CHECK (BINARY mode IN ('all', 'category', 'previous', 'list'))",
    "DELETE FROM flyway_schema_history WHERE version = '122'")

  "V122's Commons category source mode" should {
    "run after the migration before it, keep the sources, take the new mode and refuse others, rerun as a no-op, and roll back" in {
      val before = versions.takeWhile(_ != "122").last
      val previous = startAt(before, "fw_v122")
      Using.resource(connect("fw_v122"))(c =>
        run(c,
          Seq(
            "INSERT INTO contest_jury (id, name, year, country) VALUES (1, 'WLE', 2026, 'Ukraine')",
            "INSERT INTO round (id, number, contest_id, name) VALUES (1, 1, 1, 'R1')",
            "INSERT INTO round_source (id, round_id, contest_id, checked_by, mode) VALUES (1, 1, 1, 7, 'list')")))
      val refusedBefore = Try(Using.resource(connect("fw_v122"))(c =>
        run(c,
          Seq(
            "INSERT INTO round_source (id, round_id, contest_id, checked_by, mode) VALUES (2, 1, 1, 7, 'commons_category')"))))
      flyway("fw_v122", production.copy(target = Some("122"))).migrate().success must beTrue
      val once = schema("fw_v122")
      def tablesOnly(s: String) = s.split(";\n\n").filterNot(_.matches("(?s)^\\w+: \\d+ rows.*")).mkString(";\n\n")
      // the forward step on the walk too, as production takes it (walkTo)
      val walked = tablesOnly(walkTo("122"))
      def modes = Using.resource(connect("fw_v122"))(c =>
        rows(c, "SELECT id, mode FROM round_source ORDER BY id")(rs =>
          rs.getLong(1) -> rs.getString(2)))
      Using.resource(connect("fw_v122"))(c =>
        run(c,
          Seq(
            "INSERT INTO round_source (id, round_id, contest_id, checked_by, mode) VALUES (2, 1, 1, 7, 'commons_category')")))
      val stored = modes
      val refusesOther = Try(Using.resource(connect("fw_v122"))(c =>
        run(c,
          Seq(
            "INSERT INTO round_source (id, round_id, contest_id, checked_by, mode) VALUES (3, 1, 1, 7, 'Commons_category')"
          ))))
      (refusedBefore must beFailedTry) and (walked === tablesOnly(once)) and (history("fw_v122").map(
        _.split(" \\| ")(1)) === upTo("122")) and
        (stored === List(1L -> "list", 2L -> "commons_category")) and (refusesOther must beFailedTry) and
        {
          Using.resource(connect("fw_v122"))(c => run(c, statements("V122__Round_source_commons_category.sql")))
          tablesOnly(schema("fw_v122")) === tablesOnly(once)
        } and {
          Using.resource(connect("fw_v122"))(c => run(c, v122Rollback))
          (history("fw_v122").map(_.split(" \\| ")(1)) === upTo(before)) and
            (modes === List(1L -> "list", 2L -> "category")) and
            (tablesOnly(schema("fw_v122")) === tablesOnly(previous)) and
            (flyway("fw_v122", production.copy(target = Some("122"))).migrate().success must beTrue) and
            (tablesOnly(schema("fw_v122")) === tablesOnly(once))
        }
    }
  }

  /** V123's rollback SQL after reopen (the script's last comment): the setting's column dropped. */
  private val v123Rollback = Seq(
    "ALTER TABLE round DROP COLUMN IF EXISTS also_to_contest",
    "DELETE FROM flyway_schema_history WHERE version = '123'")

  "V123's round setting \"Also add these files to the contest's files\"" should {
    "run after the migration before it, turn it on for the list and Commons category rounds whose latest done fill had it, keep the rest off, rerun as a no-op, and roll back" in {
      val before = versions.takeWhile(_ != "123").last
      val previous = startAt(before, "fw_v123")
      // the latest fill (mode 'fill') decides, done and with the choice, and the current applied source:
      // 1: a list round whose fill had it (a distribute queued after, without it); 2: a Commons category round whose fill
      // had it; 3: one whose fill had it while a list round, then changed to all contest files; 4: no source, no job;
      // 5: a list round whose fill with it was superseded by a fill without; 6: a list round whose latest fill with it
      // failed; 7: a list round whose fill had it, with a newer preview's proposed version (another mode) left out
      def fill(id: Int, round: Int, status: String, ticked: Boolean, mode: String = "fill") = {
        val params = Json.obj("roundId" -> round, "mode" -> mode) ++
          (if (ticked) Json.obj("listToContest" -> true) else Json.obj())
        s"($id, 'round_distribution', '$status', 'round', $round, '${Json.stringify(params)}', '{}')"
      }
      Using.resource(connect("fw_v123"))(c =>
        run(c,
          Seq(
            "INSERT INTO contest_jury (id, name, year, country) VALUES (1, 'WLE', 2026, 'Ukraine')",
            "INSERT INTO round (id, number, contest_id, name, created_at) VALUES " +
              (1 to 7).map(i => s"($i, $i, 1, 'R$i', '2020-01-02 03:04:05')").mkString(", "),
            "INSERT INTO job (id, kind, status, subject_type, subject_id, params, state) VALUES " + Seq(
              fill(1, 1, "done", ticked = true), fill(2, 1, "done", ticked = false, mode = "distribute"),
              fill(3, 2, "done", ticked = true), fill(4, 3, "done", ticked = true),
              fill(5, 5, "done", ticked = true), fill(6, 5, "done", ticked = false),
              fill(7, 6, "done", ticked = false), fill(8, 6, "failed", ticked = true),
              fill(9, 7, "done", ticked = true)).mkString(", "),
            "INSERT INTO job (id, kind, status, params, state) VALUES (10, 'round_source_preview', 'done', '{}', '{}')",
            "INSERT INTO round_source (id, round_id, contest_id, checked_by, mode, preview_job_id) VALUES " +
              "(1, 1, 1, 7, 'list', NULL), (2, 2, 1, 7, 'commons_category', NULL), (3, 3, 1, 7, 'list', NULL), " +
              "(4, 3, 1, 7, 'all', NULL), (5, 5, 1, 7, 'list', NULL), (6, 6, 1, 7, 'list', NULL), (7, 7, 1, 7, 'list', NULL), " +
              "(8, 7, 1, 7, 'all', 10)")))
      flyway("fw_v123", production.copy(target = Some("123"))).migrate().success must beTrue
      val once = schema("fw_v123")
      def tablesOnly(s: String) = s.split(";\n\n").filterNot(_.matches("(?s)^\\w+: \\d+ rows.*")).mkString(";\n\n")
      // the forward step on the walk too, as production takes it (walkTo)
      val walked = tablesOnly(walkTo("123"))
      def rounds = Using.resource(connect("fw_v123"))(c =>
        rows(c, "SELECT id, also_to_contest, created_at FROM round ORDER BY id")(rs =>
          (rs.getLong(1), rs.getInt(2), rs.getString(3))))
      val migrated = rounds
      (statements("V123__Round_also_to_contest.sql").count(_.contains("ALGORITHM=INSTANT, LOCK=NONE")) === 1) and
        (walked === tablesOnly(once)) and (history("fw_v123").map(_.split(" \\| ")(1)) === upTo("123")) and
        (migrated.map(r => r._1 -> r._2) === List(1L -> 1, 2L -> 1, 3L -> 0, 4L -> 0, 5L -> 0, 6L -> 0, 7L -> 1)) and
        (migrated.map(_._3).distinct === List("2020-01-02 03:04:05")) and
        {
          Using.resource(connect("fw_v123"))(c => run(c, statements("V123__Round_also_to_contest.sql")))
          (tablesOnly(schema("fw_v123")) === tablesOnly(once)) and (rounds === migrated)
        } and {
          Using.resource(connect("fw_v123"))(c => run(c, v123Rollback))
          (history("fw_v123").map(_.split(" \\| ")(1)) === upTo(before)) and
            (tablesOnly(schema("fw_v123")) === tablesOnly(previous)) and
            (flyway("fw_v123", production.copy(target = Some("123"))).migrate().success must beTrue) and
            (tablesOnly(schema("fw_v123")) === tablesOnly(once))
        }
    }
  }

  /** V124's rollback SQL after reopen (the script's last comment): the reason's column dropped. */
  private val v124Rollback = Seq(
    "ALTER TABLE round_source_file DROP COLUMN IF EXISTS reason, ALGORITHM=INSTANT, LOCK=NONE",
    "DELETE FROM flyway_schema_history WHERE version = '124'")

  "V124's reason of a list's file not eligible" should {
    "run after the migration before it instantly, keep the files without a reason, take the reasons and refuse others, rerun as a no-op, and roll back" in {
      val before = versions.takeWhile(_ != "124").last
      val previous = startAt(before, "fw_v124")
      Using.resource(connect("fw_v124"))(c =>
        run(c,
          Seq(
            "INSERT INTO contest_jury (id, name, year, country) VALUES (1, 'WLE', 2026, 'Ukraine')",
            "INSERT INTO round (id, number, contest_id, name) VALUES (1, 1, 1, 'R1')",
            "INSERT INTO round_source (id, round_id, contest_id, checked_by, mode) VALUES (1, 1, 1, 7, 'list')",
            "INSERT INTO round_source_file (source_id, page_id, disposition) VALUES (1, 10, 'eligible'), (1, 11, 'ineligible'), " +
              "(1, 12, 'deleted'), (1, 13, 'early')")))
      flyway("fw_v124", production.copy(target = Some("124"))).migrate().success must beTrue
      val once = schema("fw_v124")
      def tablesOnly(s: String) = s.split(";\n\n").filterNot(_.matches("(?s)^\\w+: \\d+ rows.*")).mkString(";\n\n")
      // the forward step on the walk too, as production takes it (walkTo)
      val walked = tablesOnly(walkTo("124"))
      def files = Using.resource(connect("fw_v124"))(c =>
        rows(c, "SELECT page_id, disposition, reason FROM round_source_file ORDER BY page_id")(rs =>
          (rs.getLong(1), rs.getString(2), Option(rs.getString(3)))))
      val existing = files
      // as ua.org.wikimedia.wlx.jury.cmd.FilterReason.Order has them (PerImageFiltersSpec holds the two equal)
      val reasons = Seq("coi", "excluded_round", "category", "region", "monument", "nomination", "media_type", "size",
        "mpx", "previous", "other")
      Using.resource(connect("fw_v124"))(c =>
        run(c,
          Seq(
            "INSERT INTO round_source_file (source_id, page_id, disposition, reason) VALUES " +
              reasons.zipWithIndex.map { case (r, i) => s"(1, ${20 + i}, 'ineligible', '$r')" }.mkString(", "))))
      val stored = files.filter(_._1 >= 20).map(_._3)
      def refused(reason: String) = Try(Using.resource(connect("fw_v124"))(c =>
        run(c,
          Seq(
            s"INSERT INTO round_source_file (source_id, page_id, disposition, reason) VALUES (1, 99, 'ineligible', '$reason')"
          ))))
      (statements("V124__Round_source_file_reason.sql").count(_.contains("ALGORITHM=INSTANT, LOCK=NONE")) === 1) and
        (walked === tablesOnly(once)) and (history("fw_v124").map(_.split(" \\| ")(1)) === upTo("124")) and
        (existing === List((10L, "eligible", None), (11L, "ineligible", None), (12L, "deleted", None),
          (13L, "early", None))) and
        (stored === reasons.map(Some(_))) and
        (refused("held") must beFailedTry) and (refused("COI") must beFailedTry) and
        {
          Using.resource(connect("fw_v124"))(c => run(c, statements("V124__Round_source_file_reason.sql")))
          tablesOnly(schema("fw_v124")) === tablesOnly(once)
        } and {
          Using.resource(connect("fw_v124"))(c => run(c, v124Rollback))
          (history("fw_v124").map(_.split(" \\| ")(1)) === upTo(before)) and
            (tablesOnly(schema("fw_v124")) === tablesOnly(previous)) and
            (flyway("fw_v124", production.copy(target = Some("124"))).migrate().success must beTrue) and
            (tablesOnly(schema("fw_v124")) === tablesOnly(once))
        }
    }
  }

  /** V125's rollback SQL after reopen (the script's last comment): the removals' log rows go, the CHECK as V112 left it. */
  private val v125Rollback = Seq(
    "DELETE FROM account_change WHERE field = 'membership_removed'",
    "ALTER TABLE account_change DROP CONSTRAINT IF EXISTS account_change_field_chk, ADD CONSTRAINT account_change_field_chk " +
      "CHECK (BINARY field IN ('email', 'password', 'role', 'name', 'wiki_account', 'root', 'account_created', 'invitation', " +
      "'invitation_cancelled', 'password_link', 'share_link', 'sessions_ended', 'account_joined', 'account_retired', " +
      "'series_admin_granted', 'series_admin_revoked', 'series_admin_from_year', 'series_admin_confirmed'))",
    "DELETE FROM flyway_schema_history WHERE version = '125'")

  "V125's membership_removed field" should {
    "run after the migration before it, keep every field, take membership_removed and refuse others, rerun, roll back" in {
      val before = versions.takeWhile(_ != "125").last
      val previous = startAt(before, "fw_v125")
      Using.resource(connect("fw_v125"))(c =>
        run(c,
          Seq(
            "INSERT INTO users (id, fullname, email) VALUES (1, 'A', 'a@example.com'), (2, 'B', 'b@example.com')",
            "INSERT INTO account_change (user_id, actor_id, field) VALUES (1, 2, 'account_retired')")))
      flyway("fw_v125", production.copy(target = Some("125"))).migrate().success must beTrue
      val once = schema("fw_v125")
      def tablesOnly(s: String) = s.split(";\n\n").filterNot(_.matches("(?s)^\\w+: \\d+ rows.*")).mkString(";\n\n")
      // the forward step on the walk too, as production takes it (walkTo)
      val walked = tablesOnly(walkTo("125"))
      def refused(field: String): Boolean = Using.resource(connect("fw_v125"))(c =>
        Try(run(c,
          Seq(
            s"INSERT INTO account_change (user_id, actor_id, contest_id, field, old_value) VALUES (1, 2, NULL, '$field', 'jury')")))
          .isFailure)
      val kept = AccountChangeJdbc.Fields.filterNot(_ == "membership_removed").filter(refused)
      (walked === tablesOnly(once)) and (history("fw_v125").map(_.split(" \\| ")(1)) === upTo("125")) and
        (kept must beEmpty) and (refused("membership_removed") must beFalse) and
        (refused("Membership_removed") must beTrue) and (refused("membership_removed ") must beTrue) and
        (refused("membership") must beTrue) and {
          Using.resource(connect("fw_v125"))(c => run(c, statements("V125__Account_change_membership_removed.sql")))
          tablesOnly(schema("fw_v125")) === tablesOnly(once)
        } and {
          Using.resource(connect("fw_v125"))(c => run(c, v125Rollback))
          (history("fw_v125").map(_.split(" \\| ")(1)) === upTo(before)) and
            (tablesOnly(schema("fw_v125")) === tablesOnly(previous)) and
            (flyway("fw_v125", production.copy(target = Some("125"))).migrate().success must beTrue) and
            (tablesOnly(schema("fw_v125")) === tablesOnly(once))
        }
    }
  }

  /** V126's rollback SQL after reopen (the script's last comment): the check and the column dropped. */
  private val v126Rollback = Seq(
    "ALTER TABLE users DROP CONSTRAINT IF EXISTS users_style_chk, DROP COLUMN IF EXISTS style",
    "DELETE FROM flyway_schema_history WHERE version = '126'")

  "V126's colour set of a user" should {
    "leave every user As the contest, take the three sets and refuse others, rerun as a no-op, and roll back" in {
      val before = versions.takeWhile(_ != "126").last
      val previous = startAt(before, "fw_v126")
      Using.resource(connect("fw_v126"))(c =>
        run(c,
          Seq(
            "INSERT INTO users (id, fullname, email) VALUES (1, 'A', 'a@example.com'), (2, 'B', 'b@example.com')")))
      flyway("fw_v126", production.copy(target = Some("126"))).migrate().success must beTrue
      val once = schema("fw_v126")
      def tablesOnly(s: String) = s.split(";\n\n").filterNot(_.matches("(?s)^\\w+: \\d+ rows.*")).mkString(";\n\n")
      // the forward step on the walk too, as production takes it (walkTo)
      val walked = tablesOnly(walkTo("126"))
      def styles = Using.resource(connect("fw_v126"))(c =>
        rows(c, "SELECT id, style FROM users ORDER BY id")(rs => (rs.getLong(1), Option(rs.getString(2)))))
      val existing = styles
      def set(value: String) = Try(Using.resource(connect("fw_v126"))(c =>
        run(c,
          Seq(
            s"UPDATE users SET style = $value WHERE id = 1"))))
      // the last one NULL, so that the rerun below checks the rows as the migration left them
      val taken = Seq("'codex'", "'spring'", "'autumn'", "NULL").map(v => set(v).isSuccess)
      (walked === tablesOnly(once)) and (history("fw_v126").map(_.split(" \\| ")(1)) === upTo("126")) and
        (existing === List((1L, None), (2L, None))) and
        (taken === Seq(true, true, true, true)) and
        (set("'Spring'") must beFailedTry) and (set("'wle'") must beFailedTry) and
        (set("'contest'") must beFailedTry) and (set("''") must beFailedTry) and
        (styles === List((1L, None), (2L, None))) and
        {
          Using.resource(connect("fw_v126"))(c => run(c, statements("V126__User_style.sql")))
          tablesOnly(schema("fw_v126")) === tablesOnly(once)
        } and {
          Using.resource(connect("fw_v126"))(c => run(c, v126Rollback))
          (history("fw_v126").map(_.split(" \\| ")(1)) === upTo(before)) and
            (tablesOnly(schema("fw_v126")) === tablesOnly(previous)) and
            (flyway("fw_v126", production.copy(target = Some("126"))).migrate().success must beTrue) and
            (tablesOnly(schema("fw_v126")) === tablesOnly(once))
        }
    }
  }

  /** V127's rollback SQL after reopen (the script's last comment): the check and the column dropped. */
  private val v127Rollback = Seq(
    "ALTER TABLE contest_jury DROP CONSTRAINT IF EXISTS contest_jury_thumb_sizes_chk, DROP COLUMN IF EXISTS thumb_sizes",
    "DELETE FROM flyway_schema_history WHERE version = '127'")

  "V127's thumbnail size scheme of a contest" should {
    "leave every contest legacy, take the two schemes and refuse others, rerun as a no-op, and roll back" in {
      val before = versions.takeWhile(_ != "127").last
      val previous = startAt(before, "fw_v127")
      Using.resource(connect("fw_v127"))(c =>
        run(c,
          Seq(
            "INSERT INTO contest_jury (id, name, year, country) VALUES (1, 'WLE', 2026, 'Ukraine'), " +
              "(2, 'WLM', 2026, 'Ukraine')")))
      flyway("fw_v127", production.copy(target = Some("127"))).migrate().success must beTrue
      val once = schema("fw_v127")
      def tablesOnly(s: String) = s.split(";\n\n").filterNot(_.matches("(?s)^\\w+: \\d+ rows.*")).mkString(";\n\n")
      // the forward step on the walk too, as production takes it (walkTo)
      val walked = tablesOnly(walkTo("127"))
      def schemes = Using.resource(connect("fw_v127"))(c =>
        rows(c, "SELECT id, thumb_sizes FROM contest_jury ORDER BY id")(rs => (rs.getLong(1), rs.getString(2))))
      val existing = schemes
      def set(value: String) = Try(Using.resource(connect("fw_v127"))(c =>
        run(c,
          Seq(
            s"UPDATE contest_jury SET thumb_sizes = $value WHERE id = 1"))))
      // the last one 'legacy', so that the rerun below checks the rows as the migration left them
      val taken = Seq("'standard'", "'legacy'").map(v => set(v).isSuccess)
      (walked === tablesOnly(once)) and (history("fw_v127").map(_.split(" \\| ")(1)) === upTo("127")) and
        (existing === List((1L, "legacy"), (2L, "legacy"))) and
        (taken === Seq(true, true)) and
        (set("'Standard'") must beFailedTry) and (set("'current'") must beFailedTry) and
        (set("''") must beFailedTry) and (set("NULL") must beFailedTry) and
        (schemes === List((1L, "legacy"), (2L, "legacy"))) and
        {
          Using.resource(connect("fw_v127"))(c => run(c, statements("V127__Contest_thumb_sizes.sql")))
          tablesOnly(schema("fw_v127")) === tablesOnly(once)
        } and {
          Using.resource(connect("fw_v127"))(c => run(c, v127Rollback))
          (history("fw_v127").map(_.split(" \\| ")(1)) === upTo(before)) and
            (tablesOnly(schema("fw_v127")) === tablesOnly(previous)) and
            (flyway("fw_v127", production.copy(target = Some("127"))).migrate().success must beTrue) and
            (tablesOnly(schema("fw_v127")) === tablesOnly(once))
        }
    }
  }

  /** V128's rollback SQL after reopen (the script's last comment): the table dropped. */
  private val v128Rollback = Seq(
    "DROP TABLE IF EXISTS screen_profile",
    "DELETE FROM flyway_schema_history WHERE version = '128'")

  "V128's screen profiles of the accounts" should {
    "create the table empty, take a profile and refuse others, rerun as a no-op, and roll back" in {
      val before = versions.takeWhile(_ != "128").last
      val previous = startAt(before, "fw_v128")
      Using.resource(connect("fw_v128"))(c =>
        run(c,
          Seq(
            "INSERT INTO users (id, fullname, email) VALUES (1, 'A', 'a@example.com')")))
      flyway("fw_v128", production.copy(target = Some("128"))).migrate().success must beTrue
      val once = schema("fw_v128")
      def tablesOnly(s: String) = s.split(";\n\n").filterNot(_.matches("(?s)^\\w+: \\d+ rows.*")).mkString(";\n\n")
      // the forward step on the walk too, as production takes it (walkTo)
      val walked = tablesOnly(walkTo("128"))
      def profiles = Using.resource(connect("fw_v128"))(c =>
        rows(c, "SELECT user_id, density, width FROM screen_profile ORDER BY user_id")(rs =>
          (rs.getLong(1), rs.getInt(2), rs.getString(3))))
      val existing = profiles
      def store(user: Int, density: String, width: String) = Try(Using.resource(connect("fw_v128"))(c =>
        run(c,
          Seq(
            s"INSERT INTO screen_profile (user_id, density, width) VALUES ($user, $density, $width)"))))
      val taken = store(1, "2", "'laptop'").isSuccess
      (walked === tablesOnly(once)) and (history("fw_v128").map(_.split(" \\| ")(1)) === upTo("128")) and
        (existing === Nil) and (taken must beTrue) and
        (store(1, "3", "'phone'") must beFailedTry) and // one row per account
        (store(2, "1", "'large'") must beFailedTry) and // no such account
        (profiles === List((1L, 2, "laptop"))) and
        {
          // the table emptied first, so that the rerun checks the schema as the migration left it
          Using.resource(connect("fw_v128"))(c =>
            run(c, Seq("DELETE FROM screen_profile") ++ statements("V128__Screen_profile.sql")))
          tablesOnly(schema("fw_v128")) === tablesOnly(once)
        } and {
          Using.resource(connect("fw_v128"))(c => run(c, v128Rollback))
          (history("fw_v128").map(_.split(" \\| ")(1)) === upTo(before)) and
            (tablesOnly(schema("fw_v128")) === tablesOnly(previous)) and
            (flyway("fw_v128", production.copy(target = Some("128"))).migrate().success must beTrue) and
            (tablesOnly(schema("fw_v128")) === tablesOnly(once))
        }
    }
  }

  /** V129's rollback SQL after reopen (the script's last comment): the check and the column dropped. */
  private val v129Rollback = Seq(
    "ALTER TABLE users DROP CONSTRAINT IF EXISTS users_tile_loading_chk, DROP COLUMN IF EXISTS tile_loading",
    "DELETE FROM flyway_schema_history WHERE version = '129'")

  "V129's tile loading of a user" should {
    "leave every user on pages (NULL), take the two choices and NULL and refuse others, rerun as a no-op, and roll back" in {
      val before = versions.takeWhile(_ != "129").last
      val previous = startAt(before, "fw_v129")
      Using.resource(connect("fw_v129"))(c =>
        run(c,
          Seq(
            "INSERT INTO users (id, fullname, email) VALUES (1, 'A', 'a@example.com'), (2, 'B', 'b@example.com')")))
      flyway("fw_v129", production.copy(target = Some("129"))).migrate().success must beTrue
      val once = schema("fw_v129")
      def tablesOnly(s: String) = s.split(";\n\n").filterNot(_.matches("(?s)^\\w+: \\d+ rows.*")).mkString(";\n\n")
      // the forward step on the walk too, as production takes it (walkTo)
      val walked = tablesOnly(walkTo("129"))
      def loadings = Using.resource(connect("fw_v129"))(c =>
        rows(c, "SELECT id, tile_loading FROM users ORDER BY id")(rs => (rs.getLong(1), Option(rs.getString(2)))))
      val existing = loadings
      def set(value: String) = Try(Using.resource(connect("fw_v129"))(c =>
        run(c,
          Seq(
            s"UPDATE users SET tile_loading = $value WHERE id = 1"))))
      // the last one NULL, so that the rerun below checks the rows as the migration left them
      val taken = Seq("'continuous'", "'pages'", "NULL").map(v => set(v).isSuccess)
      (walked === tablesOnly(once)) and (history("fw_v129").map(_.split(" \\| ")(1)) === upTo("129")) and
        (existing === List((1L, None), (2L, None))) and
        (taken === Seq(true, true, true)) and
        (set("'Continuous'") must beFailedTry) and (set("'window'") must beFailedTry) and
        (set("''") must beFailedTry) and (set("'pages '") must beFailedTry) and
        (loadings === List((1L, None), (2L, None))) and
        {
          Using.resource(connect("fw_v129"))(c => run(c, statements("V129__User_tile_loading.sql")))
          tablesOnly(schema("fw_v129")) === tablesOnly(once)
        } and {
          Using.resource(connect("fw_v129"))(c => run(c, v129Rollback))
          (history("fw_v129").map(_.split(" \\| ")(1)) === upTo(before)) and
            (tablesOnly(schema("fw_v129")) === tablesOnly(previous)) and
            (flyway("fw_v129", production.copy(target = Some("129"))).migrate().success must beTrue) and
            (tablesOnly(schema("fw_v129")) === tablesOnly(once))
        }
    }
  }

  /** V130's rollback SQL after reopen (the script's last comment): the column dropped. */
  private val v130Rollback = Seq(
    "ALTER TABLE users DROP COLUMN IF EXISTS feature_flags",
    "DELETE FROM flyway_schema_history WHERE version = '130'")

  "V130's feature flags of a user" should {
    "leave every user with none (''), take the flag and none and refuse others, rerun as a no-op, and roll back" in {
      val before = versions.takeWhile(_ != "130").last
      val previous = startAt(before, "fw_v130")
      Using.resource(connect("fw_v130"))(c =>
        run(c,
          Seq(
            "INSERT INTO users (id, fullname, email) VALUES (1, 'A', 'a@example.com'), (2, 'B', 'b@example.com')")))
      flyway("fw_v130", production.copy(target = Some("130"))).migrate().success must beTrue
      val once = schema("fw_v130")
      def tablesOnly(s: String) = s.split(";\n\n").filterNot(_.matches("(?s)^\\w+: \\d+ rows.*")).mkString(";\n\n")
      // the forward step on the walk too, as production takes it (walkTo)
      val walked = tablesOnly(walkTo("130"))
      def flags = Using.resource(connect("fw_v130"))(c =>
        rows(c, "SELECT id, feature_flags FROM users ORDER BY id")(rs => (rs.getLong(1), rs.getString(2))))
      val existing = flags
      def set(value: String) = Try(Using.resource(connect("fw_v130"))(c =>
        run(c,
          Seq(
            s"UPDATE users SET feature_flags = $value WHERE id = 1"))))
      val on = set("'show_earlier'").isSuccess
      val read = flags
      // the last one '', so that the rerun below checks the rows as the migration left them
      val off = set("''").isSuccess
      (walked === tablesOnly(once)) and (history("fw_v130").map(_.split(" \\| ")(1)) === upTo("130")) and
        (existing === List((1L, ""), (2L, ""))) and
        (on must beTrue) and (read === List((1L, "show_earlier"), (2L, ""))) and (off must beTrue) and
        (set("'window'") must beFailedTry) and (set("'show_earlier,window'") must beFailedTry) and
        (set("NULL") must beFailedTry) and
        (flags === List((1L, ""), (2L, ""))) and
        {
          Using.resource(connect("fw_v130"))(c => run(c, statements("V130__User_feature_flags.sql")))
          tablesOnly(schema("fw_v130")) === tablesOnly(once)
        } and {
          Using.resource(connect("fw_v130"))(c => run(c, v130Rollback))
          (history("fw_v130").map(_.split(" \\| ")(1)) === upTo(before)) and
            (tablesOnly(schema("fw_v130")) === tablesOnly(previous)) and
            (flyway("fw_v130", production.copy(target = Some("130"))).migrate().success must beTrue) and
            (tablesOnly(schema("fw_v130")) === tablesOnly(once))
        }
    }
  }

  /** V131's rollback SQL after reopen (the script's last comment): the windowing trial switched off in every row, the
    * member taken off the SET, the history row deleted.
    */
  private val v131Rollback = Seq(
    "UPDATE users SET feature_flags = feature_flags & ~2 WHERE FIND_IN_SET('windowing', feature_flags)",
    "ALTER TABLE users MODIFY COLUMN feature_flags SET('show_earlier') NOT NULL DEFAULT ''",
    "DELETE FROM flyway_schema_history WHERE version = '131'")

  "V131's windowing trial" should {
    "keep every user's flags, take the new one beside the first and refuse others, rerun as a no-op, and roll back" in {
      val before = versions.takeWhile(_ != "131").last
      val previous = startAt(before, "fw_v131")
      Using.resource(connect("fw_v131"))(c =>
        run(c,
          Seq(
            "INSERT INTO users (id, fullname, email, feature_flags) VALUES (1, 'A', 'a@example.com', 'show_earlier'), " +
              "(2, 'B', 'b@example.com', '')")))
      flyway("fw_v131", production.copy(target = Some("131"))).migrate().success must beTrue
      val once = schema("fw_v131")
      def tablesOnly(s: String) = s.split(";\n\n").filterNot(_.matches("(?s)^\\w+: \\d+ rows.*")).mkString(";\n\n")
      // the forward step on the walk too, as production takes it (walkTo): an instant change of a SET made instantly
      val walked = tablesOnly(walkTo("131"))
      def flags = Using.resource(connect("fw_v131"))(c =>
        rows(c, "SELECT id, feature_flags FROM users ORDER BY id")(rs => (rs.getLong(1), rs.getString(2))))
      val existing = flags
      def set(id: Int, value: String) = Try(Using.resource(connect("fw_v131"))(c =>
        run(c, Seq(s"UPDATE users SET feature_flags = $value WHERE id = $id"))))
      val both = set(1, "'windowing,show_earlier'").isSuccess
      val alone = set(2, "'windowing'").isSuccess
      val read = flags
      (walked === tablesOnly(once)) and (history("fw_v131").map(_.split(" \\| ")(1)) === upTo("131")) and
        (existing === List((1L, "show_earlier"), (2L, ""))) and (both must beTrue) and (alone must beTrue) and
        // stored in the SET's order, whatever order was written
        (read === List((1L, "show_earlier,windowing"), (2L, "windowing"))) and
        (set(2, "'window'") must beFailedTry) and (set(2, "'windowing,window'") must beFailedTry) and
        (set(2, "NULL") must beFailedTry) and (flags === read) and
        {
          Using.resource(connect("fw_v131"))(c => run(c, statements("V131__User_feature_flags_windowing.sql")))
          (tablesOnly(schema("fw_v131")) === tablesOnly(once)) and (flags === read)
        } and {
          Using.resource(connect("fw_v131"))(c => run(c, v131Rollback))
          (history("fw_v131").map(_.split(" \\| ")(1)) === upTo(before)) and
            (flags === List((1L, "show_earlier"), (2L, ""))) and
            (tablesOnly(schema("fw_v131")) === tablesOnly(previous)) and
            (flyway("fw_v131", production.copy(target = Some("131"))).migrate().success must beTrue) and
            (tablesOnly(schema("fw_v131")) === tablesOnly(once))
        }
    }
  }

  /** V132's rollback SQL after reopen (the script's last comment): the counter back, the history row deleted. */
  private val v132Rollback = Seq(
    "ALTER TABLE vote_aside MODIFY COLUMN id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT",
    "DELETE FROM flyway_schema_history WHERE version = '132'")

  "V132's vote_aside.id without AUTO_INCREMENT" should {
    "keep the column's type and the rows aside, take a row with its id and refuse one without, rerun as a no-op, and roll back" in {
      val before = versions.takeWhile(_ != "132").last
      val previous = startAt(before, "fw_v132")
      Using.resource(connect("fw_v132"))(c =>
        run(c,
          Seq(
            "INSERT INTO vote_aside (id, page_id, jury_id, round_id, rate) VALUES (7, 101, 1, 1, 1), (9, 102, 1, 1, 0)")))
      def column = Using.resource(connect("fw_v132"))(c =>
        rows(c,
          "SELECT COLUMN_TYPE, IS_NULLABLE, EXTRA FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() " +
            "AND TABLE_NAME = 'vote_aside' AND COLUMN_NAME = 'id'")(
          rs => (rs.getString(1), rs.getString(2), rs.getString(3))))
      val was = column
      flyway("fw_v132", production.copy(target = Some("132"))).migrate().success must beTrue
      val once = schema("fw_v132")
      def tablesOnly(s: String) = s.split(";\n\n").filterNot(_.matches("(?s)^\\w+: \\d+ rows.*")).mkString(";\n\n")
      // the forward step on the walk too, as production takes it (walkTo): an instant change
      val walked = tablesOnly(walkTo("132"))
      def aside = Using.resource(connect("fw_v132"))(c =>
        rows(c, "SELECT id, page_id FROM vote_aside ORDER BY id")(rs => (rs.getLong(1), rs.getLong(2))))
      val kept = aside
      def insert(values: String) = Try(Using.resource(connect("fw_v132"))(c =>
        run(c, Seq(s"INSERT INTO vote_aside $values"))))
      val withId = insert("(id, page_id, jury_id, round_id, rate) VALUES (20, 103, 1, 1, 0)").isSuccess
      val withoutId = insert("(page_id, jury_id, round_id, rate) VALUES (104, 1, 1, 0)")
      (was === List(("bigint(20) unsigned", "NO", "auto_increment"))) and
        (column === List(("bigint(20) unsigned", "NO", ""))) and
        (walked === tablesOnly(once)) and (history("fw_v132").map(_.split(" \\| ")(1)) === upTo("132")) and
        (kept === List((7L, 101L), (9L, 102L))) and (withId must beTrue) and (withoutId must beFailedTry) and
        (aside === List((7L, 101L), (9L, 102L), (20L, 103L))) and
        {
          Using.resource(connect("fw_v132"))(c => run(c, statements("V132__Vote_aside_id_without_auto_increment.sql")))
          (tablesOnly(schema("fw_v132")) === tablesOnly(once)) and (column === List(("bigint(20) unsigned", "NO", "")))
        } and {
          Using.resource(connect("fw_v132"))(c => run(c, v132Rollback))
          (history("fw_v132").map(_.split(" \\| ")(1)) === upTo(before)) and (column === was) and
            (aside === List((7L, 101L), (9L, 102L), (20L, 103L))) and
            (tablesOnly(schema("fw_v132")) === tablesOnly(previous)) and
            (flyway("fw_v132", production.copy(target = Some("132"))).migrate().success must beTrue) and
            (tablesOnly(schema("fw_v132")) === tablesOnly(once))
        }
    }

    "run instantly on production's shape (UNIQUE KEY id, no primary key: db practices §11, V6), and roll back to it" in {
      val before = versions.takeWhile(_ != "132").last
      startAt(before, "fw_v132p")
      // production's key: the column's unique key, which InnoDB clusters on, and no primary key
      Using.resource(connect("fw_v132p"))(c =>
        run(c,
          Seq(
            "ALTER TABLE vote_aside DROP PRIMARY KEY, ADD UNIQUE KEY id (id)",
            "INSERT INTO vote_aside (id, page_id, jury_id, round_id, rate) VALUES (7, 101, 1, 1, 1)")))
      def tablesOnly(s: String) = s.split(";\n\n").filterNot(_.matches("(?s)^\\w+: \\d+ rows.*")).mkString(";\n\n")
      val shaped = tablesOnly(schema("fw_v132p"))
      def create = Using.resource(connect("fw_v132p"))(c =>
        rows(c, "SHOW CREATE TABLE vote_aside")(_.getString(2)).head)
      def aside = Using.resource(connect("fw_v132p"))(c =>
        rows(c, "SELECT id, page_id FROM vote_aside ORDER BY id")(rs => (rs.getLong(1), rs.getLong(2))))
      val was = create
      val migrated = flyway("fw_v132p", production.copy(target = Some("132"))).migrate().success
      val after = create
      (was must contain("`id` bigint(20) unsigned NOT NULL AUTO_INCREMENT,")) and
        (was must contain("UNIQUE KEY `id` (`id`)")) and (was must not(contain("PRIMARY KEY"))) and
        (migrated must beTrue) and (after must contain("`id` bigint(20) unsigned NOT NULL,")) and
        (after must contain("UNIQUE KEY `id` (`id`)")) and (after must not(contain("PRIMARY KEY"))) and
        (aside === List((7L, 101L))) and {
          Using.resource(connect("fw_v132p"))(c => run(c, v132Rollback))
          (tablesOnly(schema("fw_v132p")) === shaped) and (aside === List((7L, 101L))) and
            (flyway("fw_v132p", production.copy(target = Some("132"))).migrate().success must beTrue) and
            (create === after)
        }
    }
  }

  /** V133's rollback SQL after reopen (the script's last comment): the switches' entries deleted, V115's kinds back,
    * the column dropped, the history row deleted.
    */
  private val v133Rollback = Seq(
    "DELETE FROM contest_change WHERE kind = 'passwords'",
    "ALTER TABLE contest_change DROP CONSTRAINT IF EXISTS contest_change_kind_chk, " +
      "ADD CONSTRAINT contest_change_kind_chk CHECK (kind IN ('created', 'identity', 'series_assigned', " +
      "'series_unassigned', 'series_changed', 'split_out', 'split_in', 'split_undone', 'retired', 'unretired', " +
      "'round_juror_stopped', 'round_juror_reopened', 'round_juror_closed', 'round_created', 'round_changed', " +
      "'round_filters_reapplied', 'round_track_changed'))",
    "ALTER TABLE contest_jury DROP COLUMN IF EXISTS passwords_on",
    "DELETE FROM flyway_schema_history WHERE version = '133'"
  )

  "V133's password switch of a contest" should {
    "leave every contest on, keep the log's kinds and take the new one, rerun as a no-op, and roll back" in {
      val before = versions.takeWhile(_ != "133").last
      val previous = startAt(before, "fw_v133")
      // every kind the release before wrote (V115's)
      val kinds = Seq("created", "identity", "series_assigned", "series_unassigned", "series_changed", "split_out",
        "split_in", "split_undone", "retired", "unretired", "round_juror_stopped", "round_juror_reopened",
        "round_juror_closed", "round_created", "round_changed", "round_filters_reapplied", "round_track_changed")
      def log(kind: String) = Try(Using.resource(connect("fw_v133"))(c =>
        run(c, Seq(s"INSERT INTO contest_change (contest_id, actor_id, kind) VALUES (1, 1, '$kind')"))))
      def logged = Using.resource(connect("fw_v133"))(c =>
        rows(c, "SELECT kind FROM contest_change ORDER BY id")(_.getString(1)))
      def switches = Using.resource(connect("fw_v133"))(c =>
        rows(c, "SELECT id, passwords_on FROM contest_jury ORDER BY id")(rs => (rs.getLong(1), rs.getInt(2))))
      Using.resource(connect("fw_v133"))(c =>
        run(c,
          Seq(
            "INSERT INTO contest_jury (id, name, year, country) VALUES (1, 'WLM', 2026, 'Ukraine'), " +
              "(2, 'WLE', 2026, 'Ukraine')")))
      val written = kinds.filter(log(_).isSuccess)
      val tooEarly = log("passwords")
      flyway("fw_v133", production.copy(target = Some("133"))).migrate().success must beTrue
      val once = schema("fw_v133")
      def tablesOnly(s: String) = s.split(";\n\n").filterNot(_.matches("(?s)^\\w+: \\d+ rows.*")).mkString(";\n\n")
      // the forward step on the walk too, as production takes it (walkTo)
      val walked = tablesOnly(walkTo("133"))
      val existing = switches
      Using.resource(connect("fw_v133"))(c => run(c, Seq("UPDATE contest_jury SET passwords_on = 0 WHERE id = 2")))
      val taken = log("passwords").isSuccess
      (written === kinds) and (tooEarly must beFailedTry) and
        (walked === tablesOnly(once)) and (history("fw_v133").map(_.split(" \\| ")(1)) === upTo("133")) and
        (existing === List((1L, 1), (2L, 1))) and (taken must beTrue) and (log("password") must beFailedTry) and
        (logged === (kinds :+ "passwords").toList) and
        {
          Using.resource(connect("fw_v133"))(c => run(c, statements("V133__Contest_passwords_switch.sql")))
          (tablesOnly(schema("fw_v133")) === tablesOnly(once)) and (switches === List((1L, 1), (2L, 0))) and
            (logged === (kinds :+ "passwords").toList)
        } and {
          Using.resource(connect("fw_v133"))(c => run(c, v133Rollback))
          (history("fw_v133").map(_.split(" \\| ")(1)) === upTo(before)) and (logged === kinds.toList) and
            (tablesOnly(schema("fw_v133")) === tablesOnly(previous)) and
            (flyway("fw_v133", production.copy(target = Some("133"))).migrate().success must beTrue) and
            (tablesOnly(schema("fw_v133")) === tablesOnly(once))
        }
    }
  }

}
