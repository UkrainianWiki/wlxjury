package db.scalikejdbc
package locking

import org.intracer.wmua.{ContestJury, Image, Vote}
import scalikejdbc._
import services.imports.DeletedFiles
import testkit.TestData
import testkit.Unique
import testkit.{DbSpec, SerialGroup}

import java.sql.{Connection, DriverManager}
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/** The vote moves ([[ImageJdbc.moveVotesAsideInRound]], [[ImageJdbc.moveVotesBackInRound]], the archive of files
  * deleted on Commons and its restore) read and lock the rows of their own round and files only (db practices §7.1,
  * §7.3a): while a move of round A's file is held open in its transaction, the writers of the same file's rows in
  * another round are not blocked, nor, by a move of 1,200 files, the rows of other files. Each of those examples ends
  * with `done without waiting` ([[LockWaits.lockWait]]: no transaction of the server waited for a lock before the
  * other writer was done), the opposite of the other lock specs' `LOCK WAIT`.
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
  */
class VoteMovesLockSpec extends DbSpec with SerialGroup {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root, opens a connection outside the pools and runs its work on threads of its own"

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

  /** `other` run while `move` is held open in its transaction: whether a transaction had to wait for a lock before
    * `other` was done ([[LockWaits.lockWait]]), then `move` committed and `other`'s result.
    */
  private def beside[A](move: DBSession => Any)(other: => A)(implicit ec: ExecutionContext): (String, A) = {
    purged()
    val ready = new CountDownLatch(1)
    val go = new CountDownLatch(1)
    val holder = Future(DB.localTx { implicit s =>
      try move(s)
      finally ready.countDown()
      go.await(30, TimeUnit.SECONDS)
    })
    try {
      ready.await(30, TimeUnit.SECONDS)
      val waiter = Future(other)
      val waited = LockWaits.lockWait(waiter)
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
            val voted = LockWaits.lockWait(vote)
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
}
