package db.scalikejdbc

import scalikejdbc._

import java.sql.DriverManager
import java.sql.{Connection => SqlConnection}
import scala.concurrent.Future
import scala.concurrent.duration._

/** A lock spec's wait (db practices §7.6): until transactions wait for a lock (`information_schema.INNODB_TRX`,
  * `LOCK WAIT`), read as soon as the view can show it (below), 20 s at most. Read as root (the view needs PROCESS,
  * which the app's user hasn't; Testcontainers gives root the same password) on the server of the default pool, which
  * the transactions use: in the full suite that was once another server than the test database's (GatlingSmokeSpec's
  * fixture app had made its pool ScalikeJDBC's default), whose view was empty.
  *
  * InnoDB refreshes the view's cache only when nobody read it for 100 ms (`CACHE_MIN_IDLE_TIME_NS`, trx0i_s.cc): a
  * read sooner gets the rows of the earlier one, and counts as a read, so reads less than 100 ms apart never see
  * anything new. A wait seen by the example before, whose end and the next one's set-up took under 100 ms, would be
  * seen again, and the wait would return before the waiter asked for its lock (`RoundRatingChangeSpec`'s CI failure
  * of 2026-12-05). So every read of the view in this JVM ([[asRoot]]) records when it ended, and the next one waits
  * until [[IdleMillis]] have passed since: each read gets fresh rows. The first read of a wait comes
  * [[FirstReadMillis]] after it starts (time for the waiter to ask for its lock), the next ones every [[IdleMillis]].
  * (They were 200 ms apart, the first one too, before 2026-12-16.)
  *
  * What each wait proves, from the weakest: [[lockWait]], that some transaction of the server waits for some lock
  * (InnoDB's own, or one a spec before left, counts too: never the check that a holder blocks nothing, [[blockedBy]]);
  * [[rowLockWaits]], that some transaction waits for that row's primary-key record lock in that mode (a wait on
  * another row, table or index is not counted, but any transaction's wait on that row is); [[waitsFor]], that some
  * transaction waits for a lock on that table, on any index, that the given holder's transaction holds. `of`, on
  * each, counts only the waits of that connection: the transaction's own, where the spec runs it on a connection it
  * can record ([[Connection]]). [[blockedBy]], the other way round: whether any transaction waits for a lock the
  * holder's transaction holds, on any table, while the waiter runs; a wait of a transaction the holder doesn't hold
  * up is not counted, and a wait it does is named in the answer.
  */
object LockWaits {

  /** Between the end of a read of the view and the start of the next: more than the cache's 100 ms. */
  private val IdleMillis = 120L

  /** From the start of a wait to its first read: the waiter's time to reach its lock, most often. */
  private val FirstReadMillis = 25L

  /** When the last read of the view in this JVM ended ([[System.nanoTime]]); None before the first. */
  private var lastRead: Option[Long] = None

  /** `f` on a root connection to the default pool's server, for a read of `information_schema`'s InnoDB lock views;
    * its end is recorded. `fresh`: it starts once the view's cache can be refreshed, [[IdleMillis]] after the last
    * read in this JVM, and not before `notBefore` (a [[System.nanoTime]]) if given; else at once, and it may get the
    * rows of the last read (a failure message's details, read right after a wait). One read at a time.
    */
  def asRoot[T](notBefore: Option[Long] = None, fresh: Boolean = true)(f: SqlConnection => T): T = synchronized {
    // the pool's URL without its options: they name the pool's user
    val url = DB.readOnly(implicit s => s.connection.getMetaData.getURL).takeWhile(_ != '?')
    val root = DriverManager.getConnection(url, "root", SharedTestDb.password)
    try {
      // instants compared by their difference only (nanoTime may overflow); no instant: no pause
      val starts = (if (fresh) lastRead.map(_ + IdleMillis * 1000000L) else None).toSeq ++ notBefore
      val pause = starts.map(_ - System.nanoTime()).maxOption.getOrElse(0L)
      if (pause > 0) Thread.sleep(pause / 1000000L, (pause % 1000000L).toInt)
      try f(root)
      finally lastRead = Some(System.nanoTime())
    } finally root.close()
  }

  /** A transaction's connection, recorded in its transaction ([[record]]): the waiter (`of`) or the holder
    * ([[waitsFor]]). None until recorded. (Without it, another transaction's wait once ended a wait before the waiter
    * ran: `CriteriaRateSpec`'s restore, CI's failure of 2026-11-16.)
    */
  final class Connection {
    @volatile private var recorded: Option[Long] = None
    def record()(implicit session: DBSession): Unit = recorded = sql"SELECT CONNECTION_ID()".map(_.long(1)).single()
    def id: Option[Long] = recorded
  }

  /** A waiting transaction: its connection, the record lock it asks for (None: a table lock), and the connections of
    * the transactions it waits for.
    */
  private final case class Waiting(connection: Long, lock: Option[RecordLock], blockers: Set[Long])

  /** A record lock asked for: its mode (`X`, `S`, `X,GAP`...), table (`` `db`.`t` ``), index and the record's key. */
  private final case class RecordLock(mode: String, table: String, index: String, data: String) {
    def in(t: String): Boolean = table.endsWith(s".`$t`")
    def is(m: String): Boolean = mode == m || mode.startsWith(s"$m,")
  }

  /** "LOCK WAIT" once a transaction waits for a lock, or why not: `waiter` done without waiting, or no wait in 20 s. */
  def lockWait(waiter: Future[_], of: Option[Connection] = None): String = lockWaits(1, waiter, of)

  /** "LOCK WAIT" once at least `n` transactions wait for locks at once, or why not, as [[lockWait]]. */
  def lockWaits(n: Int, waiter: Future[_], of: Option[Connection] = None): String =
    poll(waiter, s"$n lock waits", of)(_.size >= n)

  /** "LOCK WAIT" once transactions wait for the row `id` of `table`'s primary-key record lock in at least the modes
    * `modes` (`X`, `S`: one per waiting transaction), or why not, as [[lockWait]]. Use it only where the waiter's
    * wait can be on that record alone: its statement locks the row by primary key, or the holder holds that record
    * and no entry of another index of the table (it locked by primary key and changed no indexed column).
    */
  def rowLockWaits(table: String, id: Long, modes: Seq[String], waiter: Future[_],
      of: Option[Connection] = None): String =
    poll(waiter, s"${modes.mkString("+")} waits on $table $id", of) { waiting =>
      val onRow = waiting.flatMap(_.lock).filter(l => l.in(table) && l.index == "PRIMARY" && l.data == id.toString)
      modes.groupBy(identity).forall { case (mode, wanted) => onRow.count(_.is(mode)) >= wanted.size }
    }

  /** "LOCK WAIT" once a transaction waits in `mode` for a record lock on `table`, on any of its indexes, that
    * `holder`'s transaction holds (`INNODB_LOCK_WAITS`), or why not, as [[lockWait]]: where the waiter runs on a
    * connection the spec can't record and may wait on a secondary index's entry (the holder changed an indexed column,
    * or locked through a secondary index, and the waiter's statement may read through one).
    */
  def waitsFor(holder: Connection, table: String, mode: String, waiter: Future[_]): String =
    poll(waiter, s"$mode waits on $table for ${holder.id}", None) { waiting =>
      waiting.exists(w => w.lock.exists(l => l.in(table) && l.is(mode)) && holder.id.exists(w.blockers.contains))
    }

  /** "done without waiting" once `waiter` is done while no transaction waited for a lock that `holder`'s transaction
    * holds (`INNODB_LOCK_WAITS`: any table, index or mode), else "LOCK WAIT: " and each such wait (its connection and
    * the lock it asks for), or no answer in 20 s as [[lockWait]]: the check that a held transaction blocks nothing.
    * Other transactions' waits don't count: InnoDB's own and those of anything a spec before left running, which
    * [[lockWait]] counts. The holder must be recorded before.
    */
  def blockedBy(holder: Connection, waiter: Future[_]): String = {
    require(holder.id.nonEmpty, "the holder's connection is not recorded: record it in its transaction first")
    pollFor(waiter, s"wait for ${holder.id}'s locks", None) { waiting =>
      val held = waiting.filter(w => holder.id.exists(w.blockers.contains))
      Option.when(held.nonEmpty)(s"LOCK WAIT: ${held.map(describe).mkString("; ")}")
    }
  }

  /** A wait as [[blockedBy]] names it: "connection 12 waits for X,GAP on `db`.`vote` vote_page_jury_round_uidx
    * (1500000001, 1000002, 1000003)", or for a table lock.
    */
  private def describe(w: Waiting): String =
    s"connection ${w.connection} waits for " + w.lock.fold("a table lock")(l =>
      s"${l.mode} on ${l.table} ${l.index} (${l.data})")

  private def poll(waiter: Future[_], what: String, of: Option[Connection])(done: List[Waiting] => Boolean): String =
    pollFor(waiter, what, of)(waiting => Option.when(done(waiting))("LOCK WAIT"))

  /** Reads the waits until `found` answers for them, `waiter` is done ("done without waiting") or 20 s passed. */
  private def pollFor(waiter: Future[_], what: String, of: Option[Connection])(
      found: List[Waiting] => Option[String]): String = {
    // trx_requested_lock_id: the lock a transaction in LOCK WAIT waits for (INNODB_LOCKS, kept by MariaDB);
    // INNODB_LOCK_WAITS: the transactions holding a lock it conflicts with
    def waiting(root: SqlConnection): List[Waiting] = {
      val statement = root.createStatement()
      try {
        val rs = statement.executeQuery(
          """SELECT t.trx_mysql_thread_id, l.lock_type, l.lock_mode, l.lock_table, l.lock_index, l.lock_data,
                    b.trx_mysql_thread_id
             FROM information_schema.INNODB_TRX t
             LEFT JOIN information_schema.INNODB_LOCKS l ON l.lock_id = t.trx_requested_lock_id
             LEFT JOIN information_schema.INNODB_LOCK_WAITS w
               ON w.requesting_trx_id = t.trx_id AND w.requested_lock_id = t.trx_requested_lock_id
             LEFT JOIN information_schema.INNODB_TRX b ON b.trx_id = w.blocking_trx_id
             WHERE t.trx_state = 'LOCK WAIT'""")
        val rows = Iterator.continually(rs).takeWhile(_.next()).map { r =>
          val lock = Option.when(r.getString(2) == "RECORD")(
            RecordLock(r.getString(3), r.getString(4), r.getString(5), String.valueOf(r.getString(6))))
          val blocker = Option(r.getObject(7)).map(_ => r.getLong(7))
          (r.getLong(1), lock, blocker)
        }.toList
        rows.groupBy(_._1).map { case (connection, rs) =>
          Waiting(connection, rs.head._2, rs.flatMap(_._3).toSet)
        }.toList
      } finally statement.close()
    }
    val firstRead = System.nanoTime() + FirstReadMillis * 1000000L
    val deadline = 20.seconds.fromNow
    var outcome = Option.empty[String]
    while (outcome.isEmpty) {
      val now = asRoot(Some(firstRead))(waiting).filter(w => of.forall(_.id.contains(w.connection)))
      val answer = found(now)
      if (answer.nonEmpty) outcome = answer
      else if (waiter.isCompleted) outcome = Some(s"done without waiting: ${waiter.value}")
      else if (deadline.isOverdue()) outcome = Some(s"no $what in 20 s: $now")
    }
    outcome.get
  }
}
