package db.scalikejdbc

import scala.concurrent.Future
import scala.concurrent.duration._

/** A lock spec's wait (db practices §7.6), as [[WritePathLockSpec]]'s: until transactions of the test database wait
  * for a lock (`information_schema.INNODB_TRX`, `LOCK WAIT`, read as root), polled every 200 ms, 20 s at most.
  */
object LockWaits {

  /** "LOCK WAIT" once a transaction waits for a lock, or why not: `waiter` done without waiting, or no wait in 20 s. */
  def lockWait(waiter: Future[_]): String = lockWaits(1, waiter)

  /** "LOCK WAIT" once at least `n` transactions wait for locks at once, or why not, as [[lockWait]]. */
  def lockWaits(n: Int, waiter: Future[_]): String = {
    val url = SharedTestDb.jdbcUrl.takeWhile(_ != '?')
    val root = java.sql.DriverManager.getConnection(url, "root", SharedTestDb.password)
    try {
      def transactions = {
        val rs = root.createStatement().executeQuery(
          "SELECT trx_mysql_thread_id, trx_state, trx_query FROM information_schema.INNODB_TRX")
        Iterator.continually(rs).takeWhile(_.next()).map(r => s"${r.getLong(1)} ${r.getString(2)} ${r.getString(3)}").toList
      }
      val deadline = 20.seconds.fromNow
      var outcome = Option.empty[String]
      while (outcome.isEmpty) {
        val now = transactions
        if (now.count(_.contains(" LOCK WAIT ")) >= n) outcome = Some("LOCK WAIT")
        else if (waiter.isCompleted) outcome = Some(s"done without waiting: ${waiter.value}")
        else if (deadline.isOverdue()) outcome = Some(s"no $n lock waits in 20 s: $now")
        else Thread.sleep(200)
      }
      outcome.get
    } finally root.close()
  }
}
