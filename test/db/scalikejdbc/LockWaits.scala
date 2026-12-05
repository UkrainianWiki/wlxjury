package db.scalikejdbc

import scala.concurrent.Future
import scala.concurrent.duration._

/** A lock spec's wait (db practices §7.6), as [[WritePathLockSpec]]'s: until transactions of the test database wait
  * for a lock (`information_schema.INNODB_TRX`, `LOCK WAIT`, read as root), polled every 200 ms, 20 s at most.
  *
  * InnoDB refreshes the view's cache only when nobody read it for 100 ms (`CACHE_MIN_IDLE_TIME_NS`, trx0i_s.cc): a
  * read sooner gets the rows of the earlier one. So the first read waits 200 ms too: otherwise a wait that ended
  * just before (seen by the example before, whose end and the next one's set-up took under 100 ms) is seen again,
  * and the wait returns before the waiter asked for its lock (`RoundRatingChangeSpec`'s CI failure of 2026-12-05).
  */
object LockWaits {

  /** Before each read: more than the cache's 100 ms. */
  private val PollMillis = 200L

  /** "LOCK WAIT" once a transaction waits for a lock, or why not: `waiter` done without waiting, or no wait in 20 s. */
  def lockWait(waiter: Future[_]): String = lockWaits(1, waiter)

  /** "LOCK WAIT" once at least `n` transactions wait for locks at once, or why not, as [[lockWait]]. */
  def lockWaits(n: Int, waiter: Future[_]): String =
    poll(waiter, s"$n lock waits",
      "SELECT trx_mysql_thread_id, trx_state, trx_query FROM information_schema.INNODB_TRX", Nil)(
      _.count(_.contains(" LOCK WAIT ")) >= n)

  /** "LOCK WAIT" once the transactions that wait for the row `id` of `table` (a record lock on its primary key) ask
    * for at least the lock modes `modes` (`X`, `S`: one per waiting transaction), or why not, as [[lockWait]]. A wait
    * for anything else (another table, row or mode, another spec's) is not counted: the wait is the waiter's own.
    */
  def rowLockWaits(table: String, id: Long, modes: Seq[String], waiter: Future[_]): String =
    poll(waiter, s"${modes.mkString("+")} waits on $table $id",
      // trx_requested_lock_id: the lock a transaction in LOCK WAIT waits for (INNODB_LOCKS, kept by MariaDB)
      """SELECT l.lock_mode FROM information_schema.INNODB_TRX t
         JOIN information_schema.INNODB_LOCKS l ON l.lock_id = t.trx_requested_lock_id
         WHERE t.trx_state = 'LOCK WAIT' AND l.lock_type = 'RECORD' AND l.lock_table LIKE ?
           AND l.lock_index = 'PRIMARY' AND l.lock_data = ?""", Seq(s"%.`$table`", id.toString)) { waiting =>
      modes.groupBy(identity).forall { case (mode, wanted) => waiting.count(_ == mode) >= wanted.size }
    }

  private def poll(waiter: Future[_], what: String, query: String, params: Seq[String])(done: List[String] => Boolean): String = {
    val url = SharedTestDb.jdbcUrl.takeWhile(_ != '?')
    val root = java.sql.DriverManager.getConnection(url, "root", SharedTestDb.password)
    try {
      def rows = {
        val statement = root.prepareStatement(query)
        try {
          params.zipWithIndex.foreach { case (p, i) => statement.setString(i + 1, p) }
          val rs = statement.executeQuery()
          val columns = rs.getMetaData.getColumnCount
          Iterator.continually(rs).takeWhile(_.next()).map(r => (1 to columns).map(i => r.getString(i)).mkString(" ")).toList
        } finally statement.close()
      }
      val deadline = 20.seconds.fromNow
      var outcome = Option.empty[String]
      while (outcome.isEmpty) {
        Thread.sleep(PollMillis)
        val now = rows
        if (done(now)) outcome = Some("LOCK WAIT")
        else if (waiter.isCompleted) outcome = Some(s"done without waiting: ${waiter.value}")
        else if (deadline.isOverdue()) outcome = Some(s"no $what in 20 s: $now")
      }
      outcome.get
    } finally root.close()
  }
}
