package db.scalikejdbc

import scalikejdbc._

import scala.concurrent.Future
import scala.concurrent.duration._

/** A lock spec's wait (db practices §7.6): until transactions wait for a lock (`information_schema.INNODB_TRX`,
  * `LOCK WAIT`), polled every 200 ms, 20 s at most. Read as root (the view needs PROCESS, which the app's user
  * hasn't; Testcontainers gives root the same password) on the server of the default pool, which the transactions
  * use: in the full suite that was once another server than the test database's (GatlingSmokeSpec's fixture app had
  * made its pool ScalikeJDBC's default), whose view was empty.
  *
  * InnoDB refreshes the view's cache only when nobody read it for 100 ms (`CACHE_MIN_IDLE_TIME_NS`, trx0i_s.cc): a
  * read sooner gets the rows of the earlier one. So the first read waits 200 ms too: otherwise a wait that ended
  * just before (seen by the example before, whose end and the next one's set-up took under 100 ms) is seen again,
  * and the wait returns before the waiter asked for its lock (`RoundRatingChangeSpec`'s CI failure of 2026-12-05).
  */
object LockWaits {

  /** Before each read: more than the cache's 100 ms. */
  private val PollMillis = 200L

  /** A waiting transaction: its connection, and the record lock it asks for (None: a table lock). */
  private final case class Waiting(connection: Long, lock: Option[RecordLock])

  /** A record lock asked for: its mode (`X`, `S`), table (`` `db`.`t` ``), index and the record's key there. */
  private final case class RecordLock(mode: String, table: String, index: String, data: String)

  /** "LOCK WAIT" once a transaction waits for a lock, or why not: `waiter` done without waiting, or no wait in 20 s.
    * With `of`, only the wait of that connection counts (none while it is None: not recorded yet).
    */
  def lockWait(waiter: Future[_], of: Option[() => Option[Long]] = None): String = lockWaits(1, waiter, of)

  /** "LOCK WAIT" once at least `n` transactions wait for locks at once, or why not, as [[lockWait]]. */
  def lockWaits(n: Int, waiter: Future[_], of: Option[() => Option[Long]] = None): String =
    poll(waiter, s"$n lock waits", of)(_.size >= n)

  /** "LOCK WAIT" once the transactions that wait for the row `id` of `table` (a record lock on its primary key) ask
    * for at least the lock modes `modes` (`X`, `S`: one per waiting transaction), or why not, as [[lockWait]]. A wait
    * for anything else (another table, row or mode, another spec's) is not counted: the wait is the waiter's own.
    */
  def rowLockWaits(table: String, id: Long, modes: Seq[String], waiter: Future[_],
      of: Option[() => Option[Long]] = None): String =
    poll(waiter, s"${modes.mkString("+")} waits on $table $id", of) { waiting =>
      val onRow = waiting.flatMap(_.lock).filter(l =>
        l.table.endsWith(s".`$table`") && l.index == "PRIMARY" && l.data == id.toString).map(_.mode)
      modes.groupBy(identity).forall { case (mode, wanted) => onRow.count(_ == mode) >= wanted.size }
    }

  private def poll(waiter: Future[_], what: String, of: Option[() => Option[Long]])(
      done: List[Waiting] => Boolean): String = {
    // the pool's URL without its options: they name the pool's user
    val url = DB.readOnly(implicit s => s.connection.getMetaData.getURL).takeWhile(_ != '?')
    val root = java.sql.DriverManager.getConnection(url, "root", SharedTestDb.password)
    try {
      // trx_requested_lock_id: the lock a transaction in LOCK WAIT waits for (INNODB_LOCKS, kept by MariaDB)
      def waiting: List[Waiting] = {
        val statement = root.createStatement()
        try {
          val rs = statement.executeQuery(
            """SELECT t.trx_mysql_thread_id, l.lock_type, l.lock_mode, l.lock_table, l.lock_index, l.lock_data
               FROM information_schema.INNODB_TRX t
               LEFT JOIN information_schema.INNODB_LOCKS l ON l.lock_id = t.trx_requested_lock_id
               WHERE t.trx_state = 'LOCK WAIT'""")
          Iterator.continually(rs).takeWhile(_.next()).map { r =>
            Waiting(r.getLong(1), Option.when(r.getString(2) == "RECORD")(
              RecordLock(r.getString(3), r.getString(4), r.getString(5), String.valueOf(r.getString(6)))))
          }.toList
        } finally statement.close()
      }
      val deadline = 20.seconds.fromNow
      var outcome = Option.empty[String]
      while (outcome.isEmpty) {
        Thread.sleep(PollMillis)
        val now = waiting.filter(w => of.forall(_().contains(w.connection)))
        if (done(now)) outcome = Some("LOCK WAIT")
        else if (waiter.isCompleted) outcome = Some(s"done without waiting: ${waiter.value}")
        else if (deadline.isOverdue()) outcome = Some(s"no $what in 20 s: $now")
      }
      outcome.get
    } finally root.close()
  }
}
