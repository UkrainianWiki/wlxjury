package db.scalikejdbc

import scalikejdbc._

/** Write transactions that are run again when MariaDB rolls them back as a deadlock's victim
  * (docs/plans/2026-11-03-write-path-simplification.md, W3): the one wrapper for every
  * transaction owner of the vote tables' writes, and of the account's root flag
  * ([[User.setRootLocked]]). Only a deadlock's victim is retried (error 1213, or 1467 where it waited for the
  * AUTO-INC lock, [[DbErrors.AutoIncReadFailedErrorCode]]): after it the whole transaction is gone, so the body runs
  * again from the start; a lock wait timeout (1205) rolls back only the
  * statement and is not retried here (job steps retry both, [[services.jobs.JobScheduler]]).
  *
  * Rules for a body: it decides from what it reads inside the transaction (never from a read
  * made before it), and it has no effect outside the database before commit (cache
  * invalidations, log lines and job wake-ups come after the call returns). Never call it
  * inside a caller's transaction: there the caller owns the retry.
  *
  * Now the production runner's [[TxRunner.write]] ([[PoolTxRunner]]), kept for its callers until they take
  * the injected [[TxRunner]] (the explicit-sessions plan's `writers-no-default` step).
  */
object WriteTx {

  val Attempts: Int = TxRunner.Attempts

  /** `DB.localTx(f)`, retried on a deadlock: the production runner's [[TxRunner.write]]. */
  def write[A](f: DBSession => A): A = PoolTxRunner.write(f)

  /** `tx` again, up to [[Attempts]] times in all, while it fails as a deadlock's victim ([[TxRunner.retry]]). */
  def retry[A](tx: => A): A = TxRunner.retry(tx)
}
