package db.scalikejdbc
package platform

import scalikejdbc._
import testkit.ScopedDbSpec

import java.sql.SQLException
import java.sql.SQLTransactionRollbackException

/** The production transaction runner ([[PoolTxRunner]], db practices §5.1): what it commits, what it
  * rolls back, the retry of a deadlock's victim, the auto-commit and the read-only sessions, and its quiet
  * sessions' commits (that they log neither statements nor failures, every thread's statement lines read, is
  * [[TxRunnerQuietLogSpec]]'s, in the serial group). Its transactions commit on the shared pool, where the rows of
  * other examples stay (testing practices §2.1a): each example's titles are its own ([[TxRunnerTitles]], a suffix of
  * the example's), and it reads only those, on a connection outside the pools that only reads
  * (`SerialGroupSpec.Beside`); its examples run at once.
  */
class TxRunnerSpec extends ScopedDbSpec {

  private val tx: TxRunner = PoolTxRunner

  private def deadlock = new SQLException("Deadlock found when trying to get lock", "40001", DbErrors.DeadlockErrorCode)
  private def lockWaitTimeout =
    new SQLTransactionRollbackException("Lock wait timeout exceeded", "40001",
      DbErrors.LockWaitTimeoutErrorCode)

  "write" should {

    "commit what its body wrote" in {
      val t = TxRunnerTitles()
      tx.write(implicit s => t.add("written")) === 1
      t.titles() === Set("written")
    }

    "roll back everything its body wrote when it throws" in {
      val t = TxRunnerTitles()
      tx.write[Int] { implicit s => t.add("first"); t.add("second"); throw new IllegalStateException("refused") } must
        throwAn[IllegalStateException]
      t.titles() must beEmpty
    }

    "run its body again from the start when it is a deadlock's victim, the first attempt's writes rolled back" in {
      val t = TxRunnerTitles()
      var calls = 0
      tx.write { implicit s =>
        calls += 1
        t.add(s"attempt $calls")
        if (calls == 1) throw deadlock
        calls
      } === 2
      t.titles() === Set("attempt 2")
    }

    "give up after TxRunner.Attempts deadlocks, and not retry a lock wait timeout" in {
      val t = TxRunnerTitles()
      var calls = 0
      tx.write[Int] { implicit s => calls += 1; t.add(s"attempt $calls"); throw deadlock } must throwA[SQLException]
      val deadlocked = calls
      calls = 0
      tx.write[Int] { implicit s => calls += 1; t.add("timed out"); throw lockWaitTimeout } must throwA[SQLException]
      (deadlocked === TxRunner.Attempts) and (calls === 1) and (t.titles() must beEmpty)
    }

    "be what WriteTx.write runs" in {
      val t = TxRunnerTitles()
      var calls = 0
      WriteTx.write { implicit s => calls += 1; t.add(s"attempt $calls"); if (calls == 1) throw deadlock } must not(
        throwA[Throwable]
      )
      (calls === 2) and (t.titles() === Set("attempt 2")) and (WriteTx.Attempts === TxRunner.Attempts)
    }
  }

  "localTx" should {

    "commit what its body wrote" in {
      val t = TxRunnerTitles()
      tx.localTx(implicit s => t.add("plain")) === 1
      t.titles() === Set("plain")
    }

    "roll back on an exception, and not retry a deadlock's victim" in {
      val t = TxRunnerTitles()
      var calls = 0
      tx.localTx[Int] { implicit s => calls += 1; t.add("victim"); throw deadlock } must throwA[SQLException]
      tx.localTx[Int] { implicit s => t.add("kept"); throw new IllegalStateException("refused") } must throwAn[
        IllegalStateException
      ]
      (calls === 1) and (t.titles() must beEmpty)
    }
  }

  "autoCommit" should {

    "commit each statement at once: visible to another connection before its body ends" in {
      val t = TxRunnerTitles()
      tx.autoCommit { implicit s => t.add("at once"); t.titles() } === Set("at once")
    }

    "open no transaction: a failing second statement leaves the first committed" in {
      val t = TxRunnerTitles()
      tx.autoCommit[Int] { implicit s => t.add("first"); t.add("first") } must throwA[SQLException]
      t.titles() === Set("first")
    }
  }

  /** The contract of [[TxRunner.quiet]]'s commits, for any runner (`runner`; this spec runs it on [[PoolTxRunner]],
    * and a test's runner is to run it too): its sessions commit as the runner's do. That ScalikeJDBC logs neither
    * their statements nor their failures is [[TxRunnerQuietLogSpec]]'s.
    */
  private def quietContract(runner: TxRunner) = {

    "commit as the runner does, in a transaction and in auto-commit" in {
      val t = TxRunnerTitles()
      runner.quiet.localTx(q => t.add("in a transaction")(q.session))
      runner.quiet.autoCommit { q => t.add("at once")(q.session); t.titles() } === Set("in a transaction", "at once")
    }
  }

  "quiet" should {
    quietContract(tx)
  }

  "read" should {

    "read what was committed" in {
      val t = TxRunnerTitles()
      tx.localTx(implicit s => t.add("seen"))
      tx.read(implicit s => t.ownTitles()) === List("seen")
    }

    "refuse a write" in {
      val t = TxRunnerTitles()
      tx.read(implicit s => t.add("refused")) must throwA[SQLException]
      t.titles() must beEmpty
    }
  }
}
