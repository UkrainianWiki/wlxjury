package db.scalikejdbc

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.sql.{Connection, DriverManager}
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import scala.util.Using

/** An opt-in profile of the test MariaDB, for measuring where a run's time goes (testing
  * practices §8.6; docs/plans/2026-11-30-test-framework-evaluation.md §12, "Where the run's time
  * goes"). Off unless `-Dwlxjury.test.mariadb-args="…"` is on sbt's command line (build.sbt
  * forwards it to the forks): the default suite starts its containers and runs as before.
  *
  * With it, every test container gets those server options after the suite's own (e.g.
  * `--performance-schema=ON`), and the shared container of each fork writes, under
  * `target/test-profile/fork-<n>-<start>/`, `SHOW GLOBAL STATUS` when it started, after the
  * migrations and when the JVM ends, and, if the Performance Schema is on, its consumers and
  * `events_statements_summary_by_digest` at the end (read as root before the container stops); at the end too,
  * each table's rows and bytes (`tables.tsv`: the rows a fork's run left, since the cleanup runs once per fork,
  * testing practices §2.1a) and the data directory's size on its tmpfs (`data-dir.txt`, `du -sk`).
  */
object MariaDbProfile {

  /** The extra server options, split at whitespace; None when the property isn't set. */
  val extraServerArgs: Option[Seq[String]] =
    sys.props.get("wlxjury.test.mariadb-args").map(_.trim.split("\\s+").toSeq.filter(_.nonEmpty))

  def enabled: Boolean = extraServerArgs.isDefined

  private lazy val dir: Path = {
    val fork = sys.props.getOrElse("wlxjury.test.fork", "1")
    val stamp = LocalDateTime.now.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
    Files.createDirectories(Paths.get("target", "test-profile", s"fork-$fork-$stamp"))
  }

  /** `SHOW GLOBAL STATUS` into `status-<label>.tsv`. */
  def status(label: String, url: String, password: String): Unit =
    if (enabled) asRoot(url, password)(c => write(c, "SHOW GLOBAL STATUS", s"status-$label.tsv"))

  /** The end of the run: the status, the tables' rows and sizes, the data directory's size (`dataDir`, `du -sk`'s
    * line, if it could be read), and the statement digests when the Performance Schema is on.
    */
  def finish(url: String, password: String, dataDir: => Option[String]): Unit =
    if (enabled) asRoot(url, password) { c =>
      write(c, "SHOW GLOBAL STATUS", "status-end.tsv")
      write(c,
        """SELECT TABLE_NAME, TABLE_ROWS, DATA_LENGTH, INDEX_LENGTH, DATA_FREE FROM information_schema.TABLES
          |WHERE TABLE_SCHEMA = 'wlxjury' ORDER BY DATA_LENGTH + INDEX_LENGTH DESC""".stripMargin, "tables.tsv")
      dataDir.foreach(line => Files.write(dir.resolve("data-dir.txt"), line.getBytes(StandardCharsets.UTF_8)))
      val on = Using.resource(c.createStatement())(s =>
        Using.resource(s.executeQuery("SELECT @@performance_schema"))(r => r.next() && r.getInt(1) == 1))
      if (on) {
        write(c, "SELECT * FROM performance_schema.setup_consumers", "setup-consumers.tsv")
        write(c, "SELECT * FROM performance_schema.events_statements_summary_by_digest ORDER BY SUM_TIMER_WAIT DESC",
          "digests.tsv")
      }
    }

  // a failure to profile never fails the run: it is logged on stderr
  private def asRoot(url: String, password: String)(body: Connection => Unit): Unit =
    try Using.resource(DriverManager.getConnection(url, "root", password))(body)
    catch { case e: Exception => System.err.println(s"MariaDbProfile: ${e.getClass.getName}: ${e.getMessage}") }

  // tab-separated, a header line first; tabs and line breaks in values (digest texts) as spaces
  private def write(c: Connection, sql: String, file: String): Unit =
    Using.resource(c.createStatement()) { s =>
      Using.resource(s.executeQuery(sql)) { r =>
        val meta = r.getMetaData
        val columns = (1 to meta.getColumnCount).map(meta.getColumnLabel)
        val lines = Iterator.continually(r).takeWhile(_.next()).map { row =>
          columns.indices.map(i =>
            Option(row.getString(i + 1)).getOrElse("NULL").replaceAll("[\\t\\r\\n]+", " ")).mkString("\t")
        }.toVector
        Files.write(dir.resolve(file),
          (columns.mkString("\t") +: lines).mkString("", "\n", "\n").getBytes(StandardCharsets.UTF_8))
      }
    }
}
