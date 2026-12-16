package db.scalikejdbc

import scalikejdbc._
import testkit.DbSpec

import java.sql.SQLException

/** The production transaction runner ([[PoolTxRunner]], db practices §5.1): what it commits, what it
  * rolls back, the retry of a deadlock's victim and the read-only session. Its transactions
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
    new java.sql.SQLTransactionRollbackException("Lock wait timeout exceeded", "40001", DbErrors.LockWaitTimeoutErrorCode)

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
      WriteTx.write { implicit s => calls += 1; add(s"attempt $calls"); if (calls == 1) throw deadlock } must not(throwA[Throwable])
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
      tx.localTx[Int] { implicit s => add("kept"); throw new IllegalStateException("refused") } must throwAn[IllegalStateException]
      (calls === 1) and (titles() must beEmpty)
    }

    "be what ReadCommitted.localTx runs, at the pool's READ COMMITTED" in {
      val level = ReadCommitted.localTx { implicit s =>
        add("read committed")
        sql"SELECT @@tx_isolation".map(_.string(1)).single.apply()
      }
      (level must beSome("READ-COMMITTED")) and (titles() === Set("read committed"))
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
