package db.scalikejdbc
package platform

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import scalikejdbc._
import testkit.{LogCapture, RollbackDbSpec, SerialGroup}

import java.sql.DriverManager
import scala.util.Try

/** N11: a slow or failed statement is logged at WARN/ERROR without its bound values, ScalikeJDBC's JVM-wide settings
  * set for the example. The statement's template, an exception's description and the shipped config are
  * [[SqlLoggingTemplateSpec]]'s, off the database.
  */
class SqlLoggingSpec extends RollbackDbSpec with SerialGroup {
  override protected def serialReason: String =
    "runs DDL or locks tables and opens a connection outside the pools"

  sequential

  private val Secret = "sql-logging-secret@example.com"

  /** Every event at WARN or above while `f` runs, from any logger, and `db.sql`'s. */
  private def logged[T](f: => T): Seq[ILoggingEvent] = {
    val saved = (GlobalSettings.loggingSQLAndTime, GlobalSettings.loggingSQLErrors,
      GlobalSettings.taggedQueryCompletionListener, GlobalSettings.taggedQueryFailureListener)
    val savedSlowMillis = SqlLogging.slowStatementMillis
    try {
      // as before the fix: a 0 ms threshold, so the statement is slow, and every warning on
      GlobalSettings.loggingSQLAndTime = LoggingSQLAndTimeSettings(enabled = true, logLevel = "debug",
        warningEnabled = true, warningThresholdMillis = 0, warningLogLevel = "warn")
      GlobalSettings.loggingSQLErrors = true
      SqlLogging.install(slowStatementMillis = 0)
      LogCapture.everyThread.all()(Try(f))._2.filter(_.getLevel.isGreaterOrEqual(Level.WARN))
    } finally {
      SqlLogging.install(savedSlowMillis) // the threshold as it was; then the settings and listeners
      GlobalSettings.loggingSQLAndTime = saved._1
      GlobalSettings.loggingSQLErrors = saved._2
      GlobalSettings.taggedQueryCompletionListener = saved._3
      GlobalSettings.taggedQueryFailureListener = saved._4
    }
  }

  "a slow statement" should {
    "be logged at WARN as its template, without the bound value" in {
      val events = logged(sql"SELECT id FROM users WHERE email = $Secret".map(_.long(1)).list.apply())
      val slow = events.filter(e => e.getLoggerName == SqlLogging.LoggerName && e.getLevel == Level.WARN)
      (slow.map(_.getFormattedMessage) must contain(contain("SELECT id FROM users WHERE email = ?"))) and
        (events.map(LogCapture.withException) must not(contain(contain(Secret))))
    }
  }

  "a failed statement" should {
    "be logged at ERROR as its template and the exception's class, without the bound value" in {
      val events = logged(sql"SELECT no_such_column FROM users WHERE email = $Secret".map(_.long(1)).list.apply())
      val failed = events.filter(e => e.getLoggerName == SqlLogging.LoggerName && e.getLevel == Level.ERROR)
      (failed.map(_.getFormattedMessage) must contain(
        contain("(java.sql.") and contain("SQLState 42S22") and contain(
          "SELECT no_such_column FROM users WHERE email = ?"))) and
        (events.map(LogCapture.withException) must not(contain(contain(Secret))))
    }
  }

  "a statement tagged as expecting a lock failure" should {
    def lockedRow(tag: Boolean): Seq[ILoggingEvent] = {
      sql"CREATE TABLE IF NOT EXISTS sql_logging_lock_t (id INT PRIMARY KEY)".execute.apply()
      sql"INSERT IGNORE INTO sql_logging_lock_t (id) VALUES (1)".update.apply()
      val url = DB.readOnly(implicit session => session.connection.getMetaData.getURL).takeWhile(_ != '?')
      val holder = DriverManager.getConnection(url, "root", SharedTestDb.password)
      try {
        holder.setAutoCommit(false)
        holder.createStatement().execute("SELECT id FROM sql_logging_lock_t WHERE id = 1 FOR UPDATE")
        logged(DB.localTx { implicit session =>
          val q = sql"SELECT id FROM sql_logging_lock_t WHERE id = 1 FOR UPDATE NOWAIT"
          (if (tag) q.tags(SqlLogging.ExpectedFailureTag) else q).map(_.long(1)).list.apply()
        })
      } finally {
        holder.rollback(); holder.close()
        sql"DROP TABLE IF EXISTS sql_logging_lock_t".execute.apply()
      }
    }
    "not be logged at ERROR for a lock wait timeout, but the same statement untagged is" in {
      val tagged =
        lockedRow(tag = true).filter(e => e.getLoggerName == SqlLogging.LoggerName && e.getLevel == Level.ERROR)
      val untagged =
        lockedRow(tag = false).filter(e => e.getLoggerName == SqlLogging.LoggerName && e.getLevel == Level.ERROR)
      (tagged must beEmpty) and (untagged.map(_.getFormattedMessage) must contain(contain("code 1205")))
    }
  }
}
