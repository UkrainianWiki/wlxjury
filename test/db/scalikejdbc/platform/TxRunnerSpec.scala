package db.scalikejdbc
package platform

import scalikejdbc._
import testkit.Unique
import testkit.{DbSpec, LogCapture, SerialGroup}

import java.sql.SQLTransactionRollbackException
import java.sql.{DriverManager, SQLException}
import scala.util.{Try, Using}

/** The production transaction runner ([[PoolTxRunner]], db practices §5.1): what it commits, what it
  * rolls back, the retry of a deadlock's victim, the auto-commit and the read-only sessions, and its quiet
  * sessions that log neither statements nor failures (secure-coding §13). Its transactions
  * commit on the shared pool, where the rows of other examples stay (testing practices §2.1a): each example's
  * titles carry a suffix of its own ([[suffix]]), and it reads only those.
  */
class TxRunnerSpec extends DbSpec with SerialGroup {
  override protected def serialReason: String =
    "opens a connection outside the pools"

  private val tx: TxRunner = PoolTxRunner

  /** The example's own suffix on its titles (a category's title is a unique key): set before each example. */
  @volatile private var suffix: String = ""

  override protected def before: Any = {
    super.before
    suffix = Unique.tag()
  }

  private def add(title: String)(implicit s: DBSession): Int =
    sql"INSERT INTO category (title) VALUES (${title + suffix})".update.apply()

  /** The example's titles in `rows`, without its suffix. */
  private def own(rows: List[String]): List[String] = rows.filter(_.endsWith(suffix)).map(_.dropRight(suffix.length))

  /** The titles committed, read on a connection of their own, outside the pool: inside a session of the runner
    * the pool refuses a second connection (testing practices §2.4a).
    */
  private def titles(): Set[String] =
    Using.resource(DriverManager.getConnection(SharedTestDb.jdbcUrl, SharedTestDb.username, SharedTestDb.password)) {
      c => DB(c).readOnly(implicit s => own(sql"SELECT title FROM category".map(_.string(1)).list.apply()).toSet)
    }

  private def deadlock = new SQLException("Deadlock found when trying to get lock", "40001", DbErrors.DeadlockErrorCode)
  private def lockWaitTimeout =
    new SQLTransactionRollbackException("Lock wait timeout exceeded", "40001",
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

  /** The contract of [[TxRunner.quiet]], for any runner (`runner`; this spec runs it on [[PoolTxRunner]], and a
    * test's runner is to run it too): its sessions commit as the runner's do, and ScalikeJDBC logs neither their
    * statements nor their failures, where the same runner's ordinary sessions log both
    * ([[testkit.LogCapture.EveryThreadCapture.sql]]).
    */
  private def quietContract(runner: TxRunner) = {

    "commit as the runner does, in a transaction and in auto-commit" in {
      runner.quiet.localTx(q => add("in a transaction")(q.session))
      runner.quiet.autoCommit { q => add("at once")(q.session); titles() } === Set("in a transaction", "at once")
    }

    "log neither its statements nor their failures, where an ordinary session logs both" in {
      runner.localTx(implicit s => add("MARKER-taken"))
      val (_, loud) = LogCapture.everyThread.sql {
        runner.autoCommit(implicit s => add("MARKER-loud"))
        Try(runner.autoCommit(implicit s => add("MARKER-taken")))
      }
      val (failed, quiet) = LogCapture.everyThread.sql {
        runner.quiet.autoCommit(q => add("MARKER-quiet")(q.session))
        Try(runner.quiet.localTx(q => add("MARKER-taken")(q.session)))
      }
      (loud.count(_.contains("MARKER-loud")) must be_>=(1)) and
        (loud.count(_.contains("MARKER-taken")) must be_>=(1)) and (failed.isFailure must beTrue) and
        (quiet.filter(_.contains("MARKER-")) must beEmpty) and
        (titles() === Set("MARKER-taken", "MARKER-loud", "MARKER-quiet"))
    }
  }

  "quiet" should {
    quietContract(tx)
  }

  "read" should {

    "read what was committed" in {
      tx.localTx(implicit s => add("seen"))
      tx.read(implicit s => own(sql"SELECT title FROM category".map(_.string(1)).list.apply())) === List("seen")
    }

    "refuse a write" in {
      tx.read(implicit s => add("refused")) must throwA[SQLException]
      titles() must beEmpty
    }
  }
}
