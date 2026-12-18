package db.scalikejdbc
package platform

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.{Logger => LogbackLogger}
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory
import scalikejdbc._
import testkit.DbSpec

import java.sql.SQLException
import scala.jdk.CollectionConverters._
import scala.util.Try

/** The production transaction runner ([[PoolTxRunner]], db practices §5.1): what it commits, what it
  * rolls back, the retry of a deadlock's victim, the auto-commit and the read-only sessions, and its quiet
  * sessions that log neither statements nor failures (secure-coding §13). Its transactions
  * commit on the shared pool, so the tables are truncated before each example ([[DbSpec]]).
  */
class TxRunnerSpec extends DbSpec {

  private val tx: TxRunner = PoolTxRunner

  private def add(title: String)(implicit s: DBSession): Int =
    sql"INSERT INTO category (title) VALUES ($title)".update.apply()

  /** The titles committed, read on a connection of their own. */
  private def titles(): Set[String] =
    DB.readOnly(implicit s => sql"SELECT title FROM category".map(_.string(1)).list.apply().toSet)

  private def deadlock = new SQLException("Deadlock found when trying to get lock", "40001", DbErrors.DeadlockErrorCode)
  private def lockWaitTimeout =
    new java.sql.SQLTransactionRollbackException("Lock wait timeout exceeded", "40001",
      DbErrors.LockWaitTimeoutErrorCode)

  "write" should {

    "commit what its body wrote" in {
      tx.write(implicit s => add("written")) === 1
      titles() === Set("written")
    }

    "roll back everything its body wrote when it throws" in {
      tx.write[Int] { implicit s => add("first"); add("second"); throw new IllegalStateException("refused") } must
        throwAn[IllegalStateException]
      titles() must beEmpty
    }

    "run its body again from the start when it is a deadlock's victim, the first attempt's writes rolled back" in {
      var calls = 0
      tx.write { implicit s =>
        calls += 1
        add(s"attempt $calls")
        if (calls == 1) throw deadlock
        calls
      } === 2
      titles() === Set("attempt 2")
    }

    "give up after TxRunner.Attempts deadlocks, and not retry a lock wait timeout" in {
      var calls = 0
      tx.write[Int] { implicit s => calls += 1; add(s"attempt $calls"); throw deadlock } must throwA[SQLException]
      val deadlocked = calls
      calls = 0
      tx.write[Int] { implicit s => calls += 1; add("timed out"); throw lockWaitTimeout } must throwA[SQLException]
      (deadlocked === TxRunner.Attempts) and (calls === 1) and (titles() must beEmpty)
    }

    "be what WriteTx.write runs" in {
      var calls = 0
      WriteTx.write { implicit s => calls += 1; add(s"attempt $calls"); if (calls == 1) throw deadlock } must not(
        throwA[Throwable]
      )
      (calls === 2) and (titles() === Set("attempt 2")) and (WriteTx.Attempts === TxRunner.Attempts)
    }
  }

  "localTx" should {

    "commit what its body wrote" in {
      tx.localTx(implicit s => add("plain")) === 1
      titles() === Set("plain")
    }

    "roll back on an exception, and not retry a deadlock's victim" in {
      var calls = 0
      tx.localTx[Int] { implicit s => calls += 1; add("victim"); throw deadlock } must throwA[SQLException]
      tx.localTx[Int] { implicit s => add("kept"); throw new IllegalStateException("refused") } must throwAn[
        IllegalStateException
      ]
      (calls === 1) and (titles() must beEmpty)
    }
  }

  "autoCommit" should {

    "commit each statement at once: visible to another connection before its body ends" in {
      tx.autoCommit { implicit s => add("at once"); titles() } === Set("at once")
    }

    "open no transaction: a failing second statement leaves the first committed" in {
      tx.autoCommit[Int] { implicit s => add("first"); add("first") } must throwA[SQLException]
      titles() === Set("first")
    }
  }

  /** The messages logged while `body` runs, with ScalikeJDBC's statement logging at WARN and its error logging
    * on, so that an ordinary session would log both.
    */
  private def loggedLoudly[A](body: => A): (A, Seq[String]) = {
    val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[LogbackLogger]
    val appender = new ListAppender[ILoggingEvent]
    val (statements, errors) = (GlobalSettings.loggingSQLAndTime, GlobalSettings.loggingSQLErrors)
    GlobalSettings.loggingSQLAndTime = LoggingSQLAndTimeSettings(enabled = true, logLevel = "warn")
    GlobalSettings.loggingSQLErrors = true
    appender.start()
    root.addAppender(appender)
    try {
      val result = body
      (result, appender.list.asScala.toSeq.map(_.getFormattedMessage))
    } finally {
      root.detachAppender(appender)
      appender.stop()
      GlobalSettings.loggingSQLAndTime = statements
      GlobalSettings.loggingSQLErrors = errors
    }
  }

  "quiet" should {

    "commit as the runner does, in a transaction and in auto-commit" in {
      tx.quiet.localTx(implicit s => add("in a transaction"))
      tx.quiet.autoCommit { implicit s => add("at once"); titles() } === Set("in a transaction", "at once")
    }

    "log neither its statements nor their failures, where an ordinary session logs both" in {
      tx.localTx(implicit s => add("MARKER-taken"))
      val (_, loud) = loggedLoudly {
        tx.autoCommit(implicit s => add("MARKER-loud"))
        Try(tx.autoCommit(implicit s => add("MARKER-taken")))
      }
      val (failed, quiet) = loggedLoudly {
        tx.quiet.autoCommit(implicit s => add("MARKER-quiet"))
        Try(tx.quiet.localTx(implicit s => add("MARKER-taken")))
      }
      (loud.count(_.contains("MARKER-")) must be_>=(2)) and (failed.isFailure must beTrue) and
        (quiet.filter(_.contains("MARKER-")) must beEmpty) and
        (titles() === Set("MARKER-taken", "MARKER-loud", "MARKER-quiet"))
    }
  }

  "read" should {

    "read what was committed" in {
      tx.localTx(implicit s => add("seen"))
      tx.read(implicit s => sql"SELECT title FROM category".map(_.string(1)).list.apply()) === List("seen")
    }

    "refuse a write" in {
      tx.read(implicit s => add("refused")) must throwA[SQLException]
      titles() must beEmpty
    }
  }
}
