package db.scalikejdbc
package locking

import scalikejdbc._
import services.imports.DeletedFiles
import testkit.TestData
import testkit.Unique
import testkit.{CleanTablesEachExample, DbSpec, SerialGroup}
import ua.org.wikimedia.wlx.jury.{ContestJury, Image, Vote}

import java.sql.{Connection, DriverManager}
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.Try

/** The vote moves ([[ImageJdbc.moveVotesAsideInRound]], [[ImageJdbc.moveVotesBackInRound]], the archive of files
  * deleted on Commons and its restore) read and lock the rows of their own round and files only (db practices §7.1,
  * §7.3a): while a move of round A's file is held open in its transaction, the writers of the same file's rows in
  * another round are not blocked, nor, by a move of 1,200 files, the rows of other files. Each of those examples ends
  * with `done without waiting` ([[LockWaits.blockedBy]]: no transaction waited for a lock the move's transaction holds
  * before the other writer was done), the opposite of the other lock specs' `LOCK WAIT`. Only waits for the move's
  * locks count, and one is named (its connection and lock): a wait of another transaction, InnoDB's own or one a spec
  * before left, is not the move's (the last group).
  *
  * The file is in three rounds with two jurors each, so that an index of `vote` or of `vote_aside` that starts with
  * the file (`vote_page_jury_round_uidx`) holds the other rounds' entries beside the moved ones: a move that reads
  * through it locks them (the conflicts job's review of 2026-12-06, I1 and I2).
  *
  * Before a move is held, InnoDB's purge is waited for ([[purged]]): an insert into a unique index that finds an
  * entry of its own key still marked deleted (the same vote moved the other way a moment ago) checks for duplicates
  * past it. It takes next-key locks (the entry and the gap before it), shared for the `INSERT` into `vote`, exclusive
  * for the `REPLACE` into `vote_aside`, on each entry it passes that is marked deleted and on the entry after them, the
  * next one present in key order: the same juror's vote of the file in the next round, else the next juror's, else
  * the next file's first vote, in any round. Until the move's commit a delete or a move aside of that vote waits, and
  * so does an insert into a locked gap (a move back of the same file in a neighbouring round, a distribution's new
  * row there); a juror's vote does not. Two moves of the same files in two rounds can deadlock that way (one is
  * rolled back and retried, no vote lost). The lock is the engine's, taken by any statement that inserts the row,
  * and master has it (db practices §6.2). The last two examples hold two typical cases of it, not every one.
  *
  * The same check runs with nothing marked deleted where the moved vote's entry was the first of a leaf page of the
  * unique key when InnoDB split the page: the parent keeps its key as the page's separator after the entry is moved
  * aside and purged, and an insert of that key matches it on every column of the key. The check then starts at the
  * previous page's end and takes next-key locks on its supremum and on the page's first entry now, the same juror's
  * vote of the file in round C: a move back in round B, inserting into that gap, waits (the example after the two
  * typical cases). Beside other examples' rows such a split fell at a file's round A vote in one repetition of 53 (CI,
  * 2026-12-22; purge was done, to the transaction id counter). Production's tables have such separators all through
  * (db practices §6.2). The other examples hold the moves' own reads and writes, so the tables are emptied before
  * each ([[CleanTablesEachExample]]): an example's few entries of each unique key then go to a page with room for them,
  * and no split falls among them.
  *
  * A move back's `INSERT … SELECT` holds `vote`'s AUTO-INC lock to its statement's end, also while it waits for such a
  * lock: a vote inserted without an id by the transaction it waits for closes a cycle, and InnoDB rolls that
  * transaction back with error 1467, which [[TxRunner.retry]] runs again as a deadlock's victim (db practices §7.5,
  * §11 V12; the group before the last).
  */
class VoteMovesLockSpec extends DbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root, opens a connection outside the pools and runs its work on threads of its own"

  override protected def cleanTablesReason: String =
    "its examples need each file's entries of vote's and vote_aside's unique keys on one page: beside other examples' rows a page split can fall at a file's vote, and the move back of that vote locks the page's next entry, another round's vote of the file (db practices §6.2)"

  /** The rating a vote's page showed, which every vote names: its round's, a yes/no round here (`Round`'s default). */
  private val PageRates = Round.binaryRound.id

  private def withPool[A](body: ExecutionContext => A): A = {
    val pool = Executors.newFixedThreadPool(2)
    try body(ExecutionContext.fromExecutor(pool))
    finally pool.shutdownNow(): Unit
  }

  /** Rounds A (stopped), B (open to its jurors) and C (stopped), two jurors, and the page ids of files 1 and 2
    * ([[Unique.pageIds]], ascending).
    */
  private final case class Rounds(a: Long, b: Long, c: Long, jurors: Seq[Long], p1: Long, p2: Long)

  /** Files 1 and 2, each with an unrated vote of both jurors in each of the three rounds. */
  private def setUp(): Rounds = {
    implicit val contest: ContestJury = newContest()
    val jurors = createUsers("jury", 1, 2).map(_.getId)
    val Seq(p1, p2) = Unique.pageIds(2)
    TestData.insertImages(Seq(p1, p2).zip(1 to 2).map { case (id, i) =>
      Image(id, s"File:Image$i.jpg", None, None, 640, 480, Some(s"07-101-000$i"))
    })
    def round(number: Int, active: Boolean): Long = {
      val id = TestData.insertRound(Round(None, number, Some(s"R$number"), contest.getId, active = active)).getId
      for (p <- Seq(p1, p2); j <- jurors) TestData.insertVote(p, rate = 0, juryId = j, roundId = id)
      jurors.foreach(j =>
        sql"INSERT INTO round_user (round_id, user_id, role, active) VALUES ($id, $j, 'jury', TRUE)"
          .update.apply()(AutoSession))
      id
    }
    Rounds(round(1, active = false), round(2, active = true), round(3, active = false), jurors, p1, p2)
  }

  /** The file's votes of the round moved aside, as a disqualify's window moves them: the round locked first. */
  private def aside(round: Long, page: Long)(implicit s: DBSession): Seq[Long] = {
    RoundWrites.lock(Seq(round))
    ImageJdbc.moveVotesAsideInRound(round, Seq(page))
  }

  /** The file's votes aside moved back, as a requalify's window moves them: the round locked first. */
  private def back(round: Long, page: Long)(implicit s: DBSession): Seq[Long] = {
    RoundWrites.lock(Seq(round))
    ImageJdbc.moveVotesBackInRound(round, Seq(page))
  }

  /** A connection as root on the pool's server ([[LockWaits]] reads the same way). */
  private def asRoot[A](body: Connection => A): A = {
    val url = DB.readOnly(implicit s => s.connection.getMetaData.getURL).takeWhile(_ != '?')
    val root = DriverManager.getConnection(url, "root", SharedTestDb.password)
    try body(root)
    finally root.close()
  }

  /** Waits until InnoDB's purge has removed the index entries the committed deletes left marked
    * (`innodb_max_purge_lag_wait = 0` returns then, as `plans.PlanDb.purged`).
    */
  private def purged(): Unit = asRoot { c =>
    val statement = c.createStatement()
    try { statement.setQueryTimeout(60); statement.execute("SET GLOBAL innodb_max_purge_lag_wait = 0"); () }
    finally statement.close()
  }

  /** `body` while a snapshot older than its writes is held open (REPEATABLE READ, a connection of its own): the purge
    * leaves the index entries `body`'s deletes mark, as it does in production for as long as any older read is open.
    */
  private def beforePurge[A](body: => A): A = asRoot { c =>
    c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)
    c.setAutoCommit(false)
    val statement = c.createStatement()
    try { statement.executeQuery("SELECT COUNT(*) FROM vote").close(); body }
    finally { statement.close(); c.rollback() }
  }

  /** `other` run while `move` is held open in its transaction: whether a transaction had to wait for a lock of the
    * move's before `other` was done ([[LockWaits.blockedBy]]), then `move` committed and `other`'s result. InnoDB's
    * purge waited for first ([[purged]]), unless `purge` is false (the caller did).
    */
  private def beside[A](move: DBSession => Any, purge: Boolean = true)(other: => A)(implicit
      ec: ExecutionContext): (String, A) = {
    if (purge) purged()
    val ready = new CountDownLatch(1)
    val go = new CountDownLatch(1)
    val mover = new LockWaits.Connection
    val holder = Future(DB.localTx { implicit s =>
      try { mover.record(); move(s) }
      finally ready.countDown()
      go.await(30, TimeUnit.SECONDS)
    })
    try {
      ready.await(30, TimeUnit.SECONDS)
      val waiter = Future(other)
      val waited = LockWaits.blockedBy(mover, waiter)
      go.countDown()
      Await.result(holder, 30.seconds)
      (waited, Await.result(waiter, 30.seconds))
    } finally go.countDown()
  }

  private def votes(table: SQLSyntax, round: Long, page: Long): Int =
    sql"SELECT COUNT(*) FROM $table WHERE round_id = $round AND page_id = $page".map(_.int(1)).single().getOrElse(0)

  private def voteId(round: Long, page: Long, juror: Long): Long =
    sql"SELECT id FROM vote WHERE round_id = $round AND page_id = $page AND jury_id = $juror".map(
      _.long(1)).single().get

  private def deleteVote(id: Long): Int = DB.localTx(implicit s => sql"DELETE FROM vote WHERE id = $id".update())

  private val NotBlocked = "done without waiting"

  /** The pages of `vote_page_jury_round_uidx` in the buffer pool and their entries (a non-leaf page's: its child
    * pages), by page number: every page of the index, the table being small. Read on `root`, a root connection.
    */
  private def keyPages(root: Connection): Map[Long, Int] = {
    val rs = root.createStatement().executeQuery(
      """SELECT PAGE_NUMBER, NUMBER_RECORDS FROM information_schema.INNODB_BUFFER_PAGE
         WHERE TABLE_NAME = CONCAT('`', DATABASE(), '`.`vote`') AND INDEX_NAME = 'vote_page_jury_round_uidx'""")
    try Iterator.continually(rs).takeWhile(_.next()).map(r => r.getLong(1) -> r.getInt(2)).toMap
    finally rs.close()
  }

  /** At most this many votes [[fillLastLeafPage]] adds: a page of the key holds about 530. */
  private val FillAtMost = 5000

  /** Fills the last leaf page of `vote_page_jury_round_uidx` with votes of the file `file`, so that the next entry
    * added after them starts a page of its own: the parent then keeps that entry's key as the page's separator. The
    * votes' keys go up from the table's last (juror 1, 2, …, round 1: padding, no account or round has such an id).
    * With the key's entries appended in order, InnoDB fills a page and starts the next one with the entry that
    * doesn't fit. The pages are counted from the key's root alone: the table emptied before the example
    * ([[CleanTablesEachExample]]) and purge waited for, no page of an earlier example's entries is left. Returns the
    * entries a full leaf page holds. Fails, naming why, where the buffer pool shows no page of the key or the pages
    * don't grow within [[FillAtMost]] votes.
    */
  private def fillLastLeafPage(file: Long): Int = asRoot { c =>
    val insert = c.prepareStatement(
      "INSERT INTO vote (page_id, jury_id, round_id, rate) SELECT ?, ? + seq, 1, 0 FROM seq_1_to_2000 WHERE seq <= ?")
    var added = 0
    def add(n: Int): Unit = {
      if (added + n > FillAtMost)
        throw new IllegalStateException(
          s"the pages of vote_page_jury_round_uidx didn't grow as expected within $FillAtMost votes: ${keyPages(c)}")
      insert.setLong(1, file); insert.setInt(2, added); insert.setInt(3, n)
      insert.executeUpdate()
      added += n
    }
    try {
      add(1)
      if (keyPages(c).isEmpty)
        throw new IllegalStateException("no page of vote_page_jury_round_uidx in the buffer pool (INNODB_BUFFER_PAGE)")
      // the root and three leaves: the middle one is full
      while (keyPages(c).size < 4) add(100)
      val perPage = keyPages(c).values.max
      val before = keyPages(c).size
      // a new last leaf, its first entry the one that didn't fit
      while (keyPages(c).size == before) add(1)
      add(perPage - 1)
      perPage
    } finally insert.close()
  }

  /** `n` files, each with an unrated vote of one juror in round A (stopped) and in round B (open): the rounds and the
    * files' page ids ([[Unique.pageIds]], ascending).
    */
  private def setUpMany(n: Int): (Long, Long, Seq[Long]) = {
    implicit val contest: ContestJury = newContest()
    val juror = createUsers("jury", 1).head.getId
    val files = Unique.pageIds(n)
    TestData.insertImages(files.map(i => Image(i, s"File:Image$i.jpg", None, None, 640, 480, None)))
    def round(number: Int, active: Boolean): Long = {
      val id = TestData.insertRound(Round(None, number, Some(s"R$number"), contest.getId, active = active)).getId
      TestData.insertVotes(files.map(p => Vote(p, juror, id, 0)))
      id
    }
    (round(1, active = false), round(2, active = true), files)
  }

  /** The row `id` of `table` locked for update by its id alone, in a transaction of its own: its id, once it has it. */
  private def lockRow(table: SQLSyntax, id: Long): Option[Long] =
    DB.localTx(implicit s => sql"SELECT id FROM $table WHERE id = $id FOR UPDATE".map(_.long(1)).single())

  private def rowId(table: SQLSyntax, round: Long, page: Long): Long =
    sql"SELECT id FROM $table WHERE round_id = $round AND page_id = $page".map(_.long(1)).single().get

  private def count(table: SQLSyntax, round: Long): Int =
    sql"SELECT COUNT(*) FROM $table WHERE round_id = $round".map(_.int(1)).single().getOrElse(0)

  "a move aside of a round's file (a disqualify's window, a source edit's removal), held open" should {

    "not block a juror's vote on the same file in another round" in withPool { implicit ec =>
      val r = setUp()
      val (waited, voted) = beside(aside(r.a, r.p1)(_))(VoteJdbc.rateIfOpen(r.p1, r.jurors.head, r.b, 1, PageRates))
      (waited must startWith(NotBlocked)) and (voted === Right(1)) and
        (VoteJdbc.findBy(r.p1, r.jurors.head, r.b).map(_.rate) === Some(1)) and
        (votes(sqls"vote_aside", r.a, r.p1) === 2) and (votes(sqls"vote", r.a, r.p1) === 0)
    }

    "not block a delete of that vote of the other round" in withPool { implicit ec =>
      val r = setUp()
      val id = voteId(r.b, r.p1, r.jurors.head)
      val (waited, deleted) = beside(aside(r.a, r.p1)(_))(deleteVote(id))
      (waited must startWith(NotBlocked)) and (deleted === 1) and (votes(sqls"vote", r.b, r.p1) === 1) and
        (votes(sqls"vote_aside", r.a, r.p1) === 2)
    }

    "not block the same file's move aside in another round" in withPool { implicit ec =>
      val r = setUp()
      val (waited, moved) = beside(aside(r.a, r.p1)(_))(DB.localTx(implicit s => aside(r.b, r.p1)))
      (waited must startWith(NotBlocked)) and (moved === Seq(r.b)) and
        (votes(sqls"vote_aside", r.a, r.p1) === 2) and (votes(sqls"vote_aside", r.b, r.p1) === 2) and
        (votes(sqls"vote", r.c, r.p1) === 2)
    }

    "not block the same file's move back in another round" in withPool { implicit ec =>
      val r = setUp()
      DB.localTx(implicit s => aside(r.b, r.p1))
      val (waited, moved) = beside(aside(r.a, r.p1)(_))(DB.localTx(implicit s => back(r.b, r.p1)))
      (waited must startWith(NotBlocked)) and (moved === Seq(r.b)) and
        (votes(sqls"vote_aside", r.a, r.p1) === 2) and (votes(sqls"vote", r.b, r.p1) === 2) and
        (votes(sqls"vote_aside", r.b, r.p1) === 0)
    }
  }

  // from 1,000 values the server turns an IN list into a subquery (in_predicate_conversion_threshold), and a statement
  // that names its files in one such list reads its whole round, or all of vote_aside: the moves take 500 files at a time
  "a move of 1,200 files, held open" should {

    "as the archive of files deleted on Commons: not lock the votes of the round's other files" in withPool {
      implicit ec =>
        val (a, b, files) = setUpMany(1300)
        val other = rowId(sqls"vote", b, files(1249))
        val (waited, locked) =
          beside(s => DeletedFiles.markDeleted(files.take(1200))(s))(lockRow(sqls"vote", other))
        // the open round's votes of the 1,200 files aside, the others and the stopped round's as they were
        (waited must startWith(NotBlocked)) and (locked must beSome(other)) and
          (count(sqls"vote_aside", b) === 1200) and (count(sqls"vote", b) === 100) and
          (count(sqls"vote", a) === 1300) and (count(sqls"vote_aside", a) === 0)
    }

    "as their restore: not lock another round's rows aside" in withPool { implicit ec =>
      val (a, b, files) = setUpMany(1300)
      DB.localTx { implicit s => DeletedFiles.markDeleted(files.take(1200)); aside(a, files(1249)) }
      val other = rowId(sqls"vote_aside", a, files(1249))
      val (waited, locked) =
        beside(s => DeletedFiles.restore(files.take(1200))(s))(lockRow(sqls"vote_aside", other))
      // every vote back in the open round, the other round's row aside as it was
      (waited must startWith(NotBlocked)) and (locked must beSome(other)) and
        (count(sqls"vote", b) === 1300) and (count(sqls"vote_aside", b) === 0) and
        (count(sqls"vote_aside", a) === 1) and (count(sqls"vote", a) === 1299)
    }
  }

  "a move back of a round's file (a requalify's window), held open" should {

    "not block a juror's vote on the same file in another round" in withPool { implicit ec =>
      val r = setUp()
      DB.localTx(implicit s => aside(r.a, r.p1))
      val (waited, voted) = beside(back(r.a, r.p1)(_))(VoteJdbc.rateIfOpen(r.p1, r.jurors.head, r.b, 1, PageRates))
      (waited must startWith(NotBlocked)) and (voted === Right(1)) and
        (VoteJdbc.findBy(r.p1, r.jurors.head, r.b).map(_.rate) === Some(1)) and
        (votes(sqls"vote", r.a, r.p1) === 2) and (votes(sqls"vote_aside", r.a, r.p1) === 0)
    }

    "not block a delete of that vote of the other round" in withPool { implicit ec =>
      val r = setUp()
      DB.localTx(implicit s => aside(r.a, r.p1))
      val id = voteId(r.b, r.p1, r.jurors.head)
      val (waited, deleted) = beside(back(r.a, r.p1)(_))(deleteVote(id))
      (waited must startWith(NotBlocked)) and (deleted === 1) and (votes(sqls"vote", r.b, r.p1) === 1) and
        (votes(sqls"vote", r.a, r.p1) === 2)
    }

    "not block the same file's move back in another round, its rows aside beside the moved ones" in withPool {
      implicit ec =>
        val r = setUp()
        DB.localTx { implicit s => aside(r.a, r.p1); aside(r.b, r.p1); aside(r.c, r.p2) }
        val (waited, moved) = beside(back(r.a, r.p1)(_))(DB.localTx(implicit s => back(r.b, r.p1)))
        (waited must startWith(NotBlocked)) and (moved === Seq(r.b)) and
          (votes(sqls"vote", r.a, r.p1) === 2) and (votes(sqls"vote", r.b, r.p1) === 2) and
          (votes(sqls"vote_aside", r.c, r.p2) === 2)
    }

    "not block the same file's move aside in another round" in withPool { implicit ec =>
      val r = setUp()
      DB.localTx(implicit s => aside(r.a, r.p1))
      val (waited, moved) = beside(back(r.a, r.p1)(_))(DB.localTx(implicit s => aside(r.b, r.p1)))
      (waited must startWith(NotBlocked)) and (moved === Seq(r.b)) and
        (votes(sqls"vote", r.a, r.p1) === 2) and (votes(sqls"vote_aside", r.b, r.p1) === 2)
    }

    // the engine's lock, not a statement's read (the class doc): two typical cases of it held here, so that it is known,
    // and seen if it goes. Not every case: the entry after may be another juror's or another file's, and the waits
    // can close a cycle (a deadlock, retried)
    "right after the same votes were moved aside (their key's entries not purged), make a move back of the same file in the next round wait for its commit: an insert into the gap its duplicate check holds (a typical case of the limit)" in
      withPool { implicit ec =>
        val r = setUp()
        beforePurge {
          DB.localTx { implicit s => aside(r.a, r.p1); aside(r.b, r.p1) }
          val ready = new CountDownLatch(1)
          val go = new CountDownLatch(1)
          val mover = new LockWaits.Connection
          val holder = Future(DB.localTx { implicit s =>
            mover.record()
            try back(r.a, r.p1)
            finally ready.countDown()
            go.await(30, TimeUnit.SECONDS)
          })
          try {
            ready.await(30, TimeUnit.SECONDS)
            val other = Future(DB.localTx(implicit s => back(r.b, r.p1)))
            val waited = LockWaits.waitsFor(mover, "vote", "X", other)
            go.countDown()
            Await.result(holder, 30.seconds)
            (waited === "LOCK WAIT") and (Await.result(other, 30.seconds) === Seq(r.b)) and
              (votes(sqls"vote", r.a, r.p1) === 2) and (votes(sqls"vote", r.b, r.p1) === 2) and
              (votes(sqls"vote_aside", r.a, r.p1) === 0) and (votes(sqls"vote_aside", r.b, r.p1) === 0)
          } finally go.countDown()
        }
      }

    "right after the same votes were moved aside, make a delete of the next round's vote of the file and juror wait for its commit, but no juror's vote (a typical case of the limit)" in
      withPool { implicit ec =>
        val r = setUp()
        val juror = r.jurors.head
        val id = voteId(r.b, r.p1, juror)
        beforePurge {
          DB.localTx(implicit s => aside(r.a, r.p1))
          val ready = new CountDownLatch(1)
          val go = new CountDownLatch(1)
          val mover = new LockWaits.Connection
          val holder = Future(DB.localTx { implicit s =>
            mover.record()
            try back(r.a, r.p1)
            finally ready.countDown()
            go.await(30, TimeUnit.SECONDS)
          })
          try {
            ready.await(30, TimeUnit.SECONDS)
            val vote = Future(VoteJdbc.rateIfOpen(r.p1, juror, r.b, 1, PageRates))
            val voted = LockWaits.blockedBy(mover, vote)
            val delete = Future(deleteVote(id))
            val waited = LockWaits.waitsFor(mover, "vote", "X", delete)
            go.countDown()
            Await.result(holder, 30.seconds)
            (voted must startWith(NotBlocked)) and (Await.result(vote, 30.seconds) === Right(1)) and
              (waited === "LOCK WAIT") and (Await.result(delete, 30.seconds) === 1) and
              (votes(sqls"vote", r.a, r.p1) === 2) and (votes(sqls"vote", r.b, r.p1) === 1)
          } finally go.countDown()
        }
      }
  }

  "a move aside of the next file, held open between two rounds" should {

    // the limit's wait inside a move aside's REPLACE … SELECT, which with vote_aside's AUTO_INCREMENT (before V132)
    // held the table's AUTO-INC lock to its statement's end: the held move's next REPLACE then waited for it, a cycle
    // (DeletedFilesSpec on CI, 2026-12-27; db practices §6.2)
    "right after a file's votes were moved back (their entries aside not purged), make a move aside of that file wait for the next file's entry aside, and the held move go on to another round: no deadlock" in
      withPool { implicit ec =>
        val r = setUp()
        beforePurge {
          DB.localTx(implicit s => aside(r.c, r.p1))
          DB.localTx(implicit s => back(r.c, r.p1))
          val ready = new CountDownLatch(1)
          val go = new CountDownLatch(1)
          val mover = new LockWaits.Connection
          // file 2's votes of round A aside, then (after the other move waits) those of round B, in one transaction
          val holder = Future(DB.localTx { implicit s =>
            mover.record()
            try aside(r.a, r.p2)
            finally ready.countDown()
            go.await(30, TimeUnit.SECONDS)
            aside(r.b, r.p2)
          })
          try {
            ready.await(30, TimeUnit.SECONDS)
            // file 1's votes of round C aside again: its last juror's key checked past the entry marked deleted, up
            // to the next one present, file 2's first entry aside, which the held move inserted
            val other = Future(DB.localTx(implicit s => aside(r.c, r.p1)))
            val waited = LockWaits.waitsFor(mover, "vote_aside", "X", other)
            go.countDown()
            (waited === "LOCK WAIT") and (Await.result(holder, 30.seconds) === Seq(r.b)) and
              (Await.result(other, 30.seconds) === Seq(r.c)) and
              (votes(sqls"vote_aside", r.c, r.p1) === 2) and (votes(sqls"vote_aside", r.a, r.p2) === 2) and
              (votes(sqls"vote_aside", r.b, r.p2) === 2) and (votes(sqls"vote", r.c, r.p1) === 0)
          } finally go.countDown()
        }
      }
  }

  "a move back of a vote whose key starts a leaf page of the unique key (its separator in the parent), held open" should {

    // the limit without an entry marked deleted: the separator stays when the page's first entry is moved aside and
    // purged, and an insert of its key matches it on every field of the key, so InnoDB checks for a duplicate from
    // the previous page's end: next-key locks on that page's supremum and on this page's first entry (CI, 2026-12-22)
    "make a move back of the same file in the next round wait for its commit, after purge: an insert into the gap before the page's first entry, the file's vote in the third round (the limit at a page's end)" in
      withPool { implicit ec =>
        purged()
        val Seq(filler) = Unique.pageIds(1)
        TestData.insertImages(Seq(Image(filler, "File:Filler.jpg", None, None, 640, 480, None)))
        val perPage = fillLastLeafPage(filler)
        val full = asRoot(keyPages)
        // round A's vote of file 1 and the first juror is the first vote added: it starts a page, and the other 11
        // of setUp's votes, all of a greater key, go there too
        val r = setUp()
        val split = asRoot(keyPages)
        val added = (split -- full.keySet).values.toList
        // only the root changed (a separator more); the filler pages kept their entries, the last one full: a full
        // page is what keeps purge from merging the new page into it once the moves aside leave that one half empty
        val changed = full.filter { case (page, n) => split.get(page).contains(n + 1) }.keySet
        val unchanged = full.keySet -- changed
        DB.localTx { implicit s => aside(r.a, r.p1); aside(r.b, r.p1) }
        val (waited, moved) = beside(back(r.a, r.p1)(_))(DB.localTx(implicit s => back(r.b, r.p1)))
        (perPage must beGreaterThan(12)) and (added === List(12)) and (changed.size === 1) and
          (unchanged.forall(page => split.get(page) == full.get(page)) must beTrue) and
          (full.values.count(_ == perPage) must beGreaterThanOrEqualTo(2)) and
          (waited must startWith("LOCK WAIT: connection ")) and
          (waited must contain("waits for X,GAP on ")) and
          (waited must contain(s".`vote` vote_page_jury_round_uidx (${r.p1}, ${r.jurors.head}, ${r.c})")) and
          (moved === Seq(r.b)) and (votes(sqls"vote", r.a, r.p1) === 2) and (votes(sqls"vote", r.b, r.p1) === 2)
      }
  }

  /** Rounds A, B and C, two jurors, the files with votes and a file with none, its page id the greatest. */
  private final case class ManyRounds(a: Long, b: Long, c: Long, jurors: Seq[Long], files: Seq[Long], fresh: Long) {
    def last: Long = files.last
  }

  /** `n` files with an unrated vote of both jurors in rounds B (open) and C (stopped), the last of them in round A
    * (stopped) too, and a file with no vote ([[Unique.pageIds]], ascending).
    */
  private def setUpMoveBack(n: Int): ManyRounds = {
    implicit val contest: ContestJury = newContest()
    val jurors = createUsers("jury", 1, 2).map(_.getId)
    val pages = Unique.pageIds(n + 1)
    val (files, fresh) = (pages.init, pages.last)
    TestData.insertImages(pages.map(p => Image(p, s"File:Image$p.jpg", None, None, 640, 480, None)))
    def round(number: Int, active: Boolean, of: Seq[Long]): Long = {
      val id = TestData.insertRound(Round(None, number, Some(s"R$number"), contest.getId, active = active)).getId
      TestData.insertVotes(for (p <- of; j <- jurors) yield Vote(p, j, id, 0))
      id
    }
    ManyRounds(round(1, active = false, Seq(files.last)), round(2, active = true, files),
      round(3, active = false, files), jurors, files, fresh)
  }

  // db practices §11 V12: a move back's INSERT … SELECT into vote holds vote's AUTO-INC lock to its statement's end,
  // also while it waits for a row lock; when the transaction it waits for then inserts a vote without an id, InnoDB
  // rolls that one back whole as the deadlock's victim, with error 1467, not 1213 (the lighter of the two: here the
  // transaction of one file's move, against the move of 30 files)
  "a move back of a round's files that waits, holding vote's AUTO-INC lock, for a transaction that then inserts a vote" should {

    "roll that transaction back as a deadlock's victim (1467) and run it again: both moves and the new vote in place" in
      withPool { implicit ec =>
        val r = setUpMoveBack(30)
        // round B's votes aside, their entries of the unique key purged: its move back inserts into the gaps
        DB.localTx { implicit s => RoundWrites.lock(Seq(r.b)); ImageJdbc.moveVotesAsideInRound(r.b, r.files) }
        purged()
        beforePurge {
          // the last file's votes of round A aside: their entries marked deleted, so that its move back checks for a
          // duplicate past them and locks the next entry, the file's vote in round C, and the gap before it
          DB.localTx(implicit s => aside(r.a, r.last))
          val ready = new CountDownLatch(1)
          val go = new CountDownLatch(1)
          val attempts = new AtomicInteger
          val mover = new LockWaits.Connection
          val holder = Future(PoolTxRunner.write { implicit s =>
            attempts.incrementAndGet()
            mover.record()
            try back(r.a, r.last)
            finally ready.countDown()
            go.await(30, TimeUnit.SECONDS)
            // a juror's add or a distribution's new vote, in the same transaction
            VoteJdbc.create(r.fresh, rate = 0, juryId = r.jurors.head, roundId = r.a).getId
          })
          try {
            ready.await(30, TimeUnit.SECONDS)
            // round B's files back: the other files' rows first, then the last file's, into the gap the holder locks
            val other = Future(DB.localTx { implicit s =>
              RoundWrites.lock(Seq(r.b)); ImageJdbc.moveVotesBackInRound(r.b, r.files)
            })
            val waited = LockWaits.waitsFor(mover, "vote", "X", other)
            go.countDown()
            val created = Try(Await.result(holder, 30.seconds))
            (waited === "LOCK WAIT") and (created must beSuccessfulTry) and (attempts.get === 2) and
              (Await.result(other, 30.seconds) === Seq(r.b)) and (count(sqls"vote", r.b) === 60) and
              (count(sqls"vote_aside", r.b) === 0) and (votes(sqls"vote", r.a, r.last) === 2) and
              (votes(sqls"vote", r.a, r.fresh) === 1) and (count(sqls"vote_aside", r.a) === 0)
          } finally go.countDown()
        }
      }
  }

  "the check that a move held open blocks nothing" should {

    "not count another transaction's wait for a lock the move doesn't hold, which the server-wide check counts, and name a wait for one it holds" in
      withPool { implicit ec =>
        val r = setUp()
        val juror = r.jurors.head
        val asideB = voteId(r.b, r.p1, juror)
        // purge first: with the two below open it didn't end before the waiting one's lock wait timeout (10 s)
        purged()
        // two transactions of their own, as InnoDB's or a spec's before: one holds round C, the other waits for it
        val others = Executors.newFixedThreadPool(2)
        val release = new CountDownLatch(1)
        val held = new CountDownLatch(1)
        try {
          val otherEc = ExecutionContext.fromExecutor(others)
          def lockC()(
              implicit s: DBSession) = sql"SELECT id FROM round WHERE id = ${r.c} FOR UPDATE".map(_.long(1)).single()
          val first = Future(DB.localTx { implicit s =>
            lockC(); held.countDown(); release.await(30, TimeUnit.SECONDS)
          })(otherEc)
          held.await(30, TimeUnit.SECONDS)
          val second = Future(DB.localTx(implicit s => lockC()))(otherEc)
          val waitsForC = LockWaits.rowLockWaits("round", r.c, Seq("X"), second)
          val serverWide = LockWaits.lockWait(Future.unit)
          // the move of round A's file blocks no juror's vote of round B; then that of round B's file blocks a lock of
          // its row moved aside
          val (notBlocked, voted) =
            beside(aside(r.a, r.p1)(_), purge = false)(VoteJdbc.rateIfOpen(r.p1, juror, r.b, 1, PageRates))
          val (blocked, locked) = beside(aside(r.b, r.p1)(_), purge = false)(lockRow(sqls"vote_aside", asideB))
          release.countDown()
          Await.result(first, 30.seconds)
          (waitsForC === "LOCK WAIT") and (serverWide === "LOCK WAIT") and
            (notBlocked must startWith(NotBlocked)) and (voted === Right(1)) and
            (blocked must startWith("LOCK WAIT: connection ")) and (blocked must contain(".`vote_aside` ")) and
            (locked must beSome(asideB)) and (Await.result(second, 30.seconds) must beSome(r.c))
        } finally { release.countDown(); others.shutdown() }
      }
  }
}
