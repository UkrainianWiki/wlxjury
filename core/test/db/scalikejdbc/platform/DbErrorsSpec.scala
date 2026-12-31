package db.scalikejdbc
package platform

import org.specs2.mutable.Specification
import testkit.ExamplesAtOnce

import java.sql.{SQLException, SQLTransactionRollbackException}

/** Which database errors the retries run a transaction again for ([[DbErrors]]: [[TxRunner.retry]]'s deadlock's
  * victim, a job step's transient error), off the database, by the driver's vendor codes and SQLStates. The real
  * cycle that ends in 1467 is `VoteMovesLockSpec`'s.
  */
class DbErrorsSpec extends Specification with ExamplesAtOnce {
  override protected def parallelReason: String = "pure: exceptions in, answers out; its examples share nothing"

  private def error(code: Int, state: String) = new SQLException("x", state, code)

  "isDeadlock" should {

    "take 1213, the deadlock's victim, also as the cause of another exception" in {
      (DbErrors.isDeadlock(new SQLTransactionRollbackException("x", "40001", 1213)) must beTrue) and
        (DbErrors.isDeadlock(new RuntimeException(error(1213, "40001"))) must beTrue)
    }

    "take 1467, the victim of a deadlock on the AUTO-INC lock (SQLSTATE HY000), also as a cause" in {
      (DbErrors.isDeadlock(error(1467, "HY000")) must beTrue) and
        (DbErrors.isDeadlock(new RuntimeException(error(1467, "HY000"))) must beTrue)
    }

    "not take a lock wait timeout, a duplicate key or another error" in {
      (DbErrors.isDeadlock(new SQLTransactionRollbackException("x", "40001", 1205)) must beFalse) and
        (DbErrors.isDeadlock(error(1205, "HY000")) must beFalse) and
        (DbErrors.isDeadlock(error(1062, "23000")) must beFalse) and
        (DbErrors.isDeadlock(error(1146, "42S02")) must beFalse) and
        (DbErrors.isDeadlock(new IllegalStateException("x")) must beFalse)
    }
  }

  "isTransient" should {

    "take 1213 and 1467 with or without lock wait timeouts, and 1205 only with them" in {
      (DbErrors.isTransient(error(1467, "HY000"), lockWaitTimeout = false) must beTrue) and
        (DbErrors.isTransient(error(1213, "40001"), lockWaitTimeout = false) must beTrue) and
        (DbErrors.isTransient(error(1205, "HY000"), lockWaitTimeout = false) must beFalse) and
        (DbErrors.isTransient(error(1205, "HY000"), lockWaitTimeout = true) must beTrue) and
        (DbErrors.isTransient(error(1062, "23000"), lockWaitTimeout = true) must beFalse)
    }
  }

  "TxRunner.retry" should {

    "run a body again that failed with 1467, up to TxRunner.Attempts in all, and not one that failed otherwise" in {
      var calls = 0
      val once = TxRunner.retry { calls += 1; if (calls == 1) throw error(1467, "HY000"); calls }
      val retried = calls
      calls = 0
      val always = TxRunner.retry[Int] { calls += 1; throw error(1467, "HY000") } must throwA[SQLException]
      val attempts = calls
      calls = 0
      val other = TxRunner.retry[Int] { calls += 1; throw error(1146, "42S02") } must throwA[SQLException]
      (once === 2) and (retried === 2) and always and (attempts === 3) and other and (calls === 1)
    }
  }
}
