package testkit

import controllers.Secured
import db.scalikejdbc.{ApiTokenJdbc, ContestJuryJdbc, SharedPlayApp, SharedTestDb, User}
import org.specs2.execute.{AsResult, Result}
import play.api.Application
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import play.api.test.Helpers
import scalikejdbc._
import testkit.TestData._

import scala.annotation.tailrec
import scala.util.Try

/** The write check of [[ReadOnlyFixtureSpec]] ([[WriteCheck]], testing practices §2.1b): what a
  * write changes fails the example, naming the tables, and has the fixture built again (an insert,
  * an update a row count would miss, a delete, a `TRUNCATE`, an index added, a foreign key dropped, a
  * table created or dropped, two rows changed alike in a table with a generated column, a write
  * committed implicitly, a transaction left open; a write between examples fails the next before it
  * runs; a schema change stops the examples after it); what changes nothing passes (page GETs, DAO
  * reads, a window function's read, which moves `Handler_update`, a write rolled back), and the
  * check's own reads move no counter. The base itself, through [[ReadOnlyFixtureProbe]]: a cleanup in
  * an example refused, a schema change every later example's error, a failed build every example's
  * error with its own cause. Its examples write, beside the rows of the examples before them (the cleanup runs
  * once per JVM, testing practices §2.1a); a probe's build adds its own rows, as the base's does.
  */
class WriteCheckSpec extends AppDbSpec with SerialGroup {
  override protected def serialReason: String =
    "runs DDL or locks tables, builds and stops a Play app of its own, reads the whole server's state as root and empties the tables inside an example or a fixture"

  /** `body` under a check whose baseline is taken now, and how often it asked for the fixture again. */
  private def checked[R: AsResult](body: => R): (Result, Int) = {
    var rebuilt = 0
    val check = new WriteCheck(() => { rebuilt += 1; None })
    check.reset()
    (check(body), rebuilt)
  }

  private def token(user: User): Long =
    ApiTokenJdbc.create(user.getId, "t", s"hash-t${Unique.tag()}", "pt", None)

  private def page(app: Application, viewer: User, path: String): Int =
    Helpers.status(Helpers.route(app,
      FakeRequest(Helpers.GET, path).withSession(Secured.UserName -> viewer.email).withCSRFToken).get)

  private def execute(statement: SQL[Nothing, NoExtractor]): Unit = { statement.execute.apply(); () }

  /** A probe of the base whose fixture is one contest, by its id. */
  private def probe(): ReadOnlyFixtureProbe[Long] = new ReadOnlyFixtureProbe[Long] {
    override protected def buildFixture(app: Application): Long = createContest().getId
    override protected def fixtureRows(f: Long): FixtureRows.Roots = FixtureRows.Roots(contests = Set(f))
  }

  /** How often the check's own reads are measured, at most, while only the redo log moves in them. */
  private val ReadsMeasured = 5

  "the write check" should {

    "read the state and the open transactions without moving the counters" in testDbApp { _ =>
      createContest()
      def readsMoved(): DbWrites.Counters = {
        val before = DbWrites.counters()
        DbWrites.openWrites(fresh = false)
        DbWrites.state()
        DbWrites.state().changedSince(DbWrites.state())
        DbWrites.counters() - before
      }
      // InnoDB's background work (purge, statistics) moves the redo log on its own after a commit (the
      // cleanup's, createContest's), on its one-second timer, a second or two long: a measurement that
      // only the redo log moved in is taken again, up to ReadsMeasured; any other counter moved fails it
      @tailrec def measure(left: Int, earlier: List[DbWrites.Counters]): List[DbWrites.Counters] = {
        val moved = readsMoved()
        if (moved.copy(lsn = 0) != DbWrites.Counters.Zero || moved.isZero || left <= 1) moved :: earlier
        else measure(left - 1, moved :: earlier)
      }
      val moved = measure(ReadsMeasured, Nil)
      moved.head aka s"what the check's own reads moved (measurement ${moved.size} of $ReadsMeasured; " +
        s"earlier: ${moved.tail.reverse.mkString("; ")})" must beEqualTo(DbWrites.Counters.Zero)
    }

    "fail an insert, naming the table and Handler_write, and have the fixture built again" in testDbApp { _ =>
      val user = createUser("Juror", "jury", None)
      val (result, rebuilt) = checked { token(user); ok }
      (result.isFailure must beTrue) and
        (result.message must contain("written in this example")) and
        (result.message must contain("tables changed: api_token;")) and
        (result.message must contain("Handler_write +1")) and
        (rebuilt === 1)
    }

    "fail an update a row count would miss (ApiTokenJdbc.touch), naming Handler_update" in testDbApp { _ =>
      val id = token(createUser("Juror", "jury", None))
      val (result, rebuilt) = checked { ApiTokenJdbc.touch(id); ok }
      (result.isFailure must beTrue) and
        (result.message must contain("tables changed: api_token;")) and
        (result.message must contain("Handler_update +1")) and
        (result.message must not(contain("Handler_write"))) and
        (rebuilt === 1)
    }

    "fail a delete, naming the table and Handler_delete" in testDbApp { _ =>
      val contest = createContest()
      val juror = createUser("Juror", "jury", contest.id)
      val round = createRound(contest, 1, "Round 1")
      addJurors(round, juror)
      val (result, rebuilt) = checked { TestData.removeRoundUser(round, juror); ok }
      (result.isFailure must beTrue) and
        (result.message must contain("tables changed: round_user;")) and
        (result.message must contain("Handler_delete +1")) and
        (rebuilt === 1)
    }

    "fail a TRUNCATE, which moves no handler counter, only DDL's" in testDbApp { _ =>
      token(createUser("Juror", "jury", None))
      // TRUNCATE sets the table's ids back: the counter restored after, so ids never come back (testing practices
      // §2.1a)
      val next = sql"""SELECT AUTO_INCREMENT FROM information_schema.TABLES
                       WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'api_token'""".map(_.long(1)).single.apply()
      val (result, rebuilt) =
        try checked { execute(sql"TRUNCATE TABLE api_token"); ok }
        finally next.foreach(id => execute(SQL(s"ALTER TABLE api_token AUTO_INCREMENT = $id")))
      (result.isFailure must beTrue) and
        (result.message must contain("tables changed: api_token; DDL statements +1")) and
        (rebuilt === 1)
    }

    "fail an index added, which changes no row, and stop the examples after it, building nothing again" in
      testDbApp { _ =>
        createContest()
        try {
          var rebuilt = 0
          val check = new WriteCheck(() => { rebuilt += 1; None })
          check.reset()
          val first = check { execute(sql"ALTER TABLE api_token ADD INDEX write_check_probe (name)"); ok }
          val next = check(ok)
          (first.isFailure must beTrue) and
            (first.message must contain("tables changed: api_token (its definition)")) and
            (next.isError must beTrue) and
            (next.message must contain(
              "example 1 of this spec (in the order run) changed the schema in this example")) and
            (next.message must contain("api_token (its definition)")) and
            (rebuilt === 0)
        } finally execute(sql"ALTER TABLE api_token DROP INDEX IF EXISTS write_check_probe")
      }

    "fail a foreign key dropped, which changes no row and no index" in testDbApp { _ =>
      createContest()
      try {
        execute(sql"CREATE TABLE write_check_parent (id INT PRIMARY KEY)")
        execute(sql"""CREATE TABLE write_check_child (id INT PRIMARY KEY, parent_id INT, KEY (parent_id),
                      CONSTRAINT write_check_fk FOREIGN KEY (parent_id) REFERENCES write_check_parent (id))""")
        val (result, _) = checked { execute(sql"ALTER TABLE write_check_child DROP FOREIGN KEY write_check_fk"); ok }
        (result.isFailure must beTrue) and
          (result.message must contain("tables changed: write_check_child (its definition)"))
      } finally {
        execute(sql"DROP TABLE IF EXISTS write_check_child")
        execute(sql"DROP TABLE IF EXISTS write_check_parent")
      }
    }

    "fail a table created, and one dropped" in testDbApp { _ =>
      createContest()
      try {
        val (created, _) = checked { execute(sql"CREATE TABLE write_check_probe (id INT PRIMARY KEY)"); ok }
        val (dropped, _) = checked { execute(sql"DROP TABLE write_check_probe"); ok }
        (created.message must contain("tables changed: write_check_probe (created)")) and
          (dropped.message must contain("tables changed: write_check_probe (dropped)"))
      } finally execute(sql"DROP TABLE IF EXISTS write_check_probe")
    }

    "fail two rows of a table with a generated column changed the same way, which an XOR of CRC32s misses" in
      testDbApp { _ =>
        createContest()
        def xor(): Long =
          sql"SELECT BIT_XOR(CRC32(CONCAT_WS('|', HEX(id), HEX(v)))) FROM write_check_gen".map(_.long(1)).single
            .apply().getOrElse(0L)
        try {
          execute(sql"""CREATE TABLE write_check_gen (id INT PRIMARY KEY, v VARCHAR(8),
                        g VARCHAR(8) AS (UPPER(v)) STORED)""")
          execute(sql"INSERT INTO write_check_gen (id, v) VALUES (1, 'a'), (2, 'a')")
          val xorBefore = xor()
          val (result, _) = checked { execute(sql"UPDATE write_check_gen SET v = 'b'"); ok }
          (xor() === xorBefore) and (result.isFailure must beTrue) and
            (result.message must contain("tables changed: write_check_gen;"))
        } finally execute(sql"DROP TABLE IF EXISTS write_check_gen")
      }

    "fail a write committed implicitly (SET autocommit=1), which moves only the redo log" in testDbApp { _ =>
      val user = createUser("Juror", "jury", None)
      val check = new WriteCheck(() => None)
      check.reset()
      val db = DB(ConnectionPool.borrow())
      try {
        db.begin()
        db.withinTx { implicit s => ApiTokenJdbc.create(user.getId, "t", s"hash-t${Unique.tag()}", "pt", None) }
        check(ok) // sees the open transaction, or the counters of its insert and the tables unchanged
        val before = DbWrites.counters()
        db.conn.setAutoCommit(true) // ends the transaction: its row now committed
        val moved = DbWrites.counters() - before
        val result = check(ok)
        (moved.write + moved.update + moved.delete + moved.ended + moved.ddl === 0L) and
          (moved.lsn must beGreaterThan(0L)) and
          (result.isFailure must beTrue) and (result.message must contain("tables changed: api_token;"))
      } finally db.close()
    }

    "pass a window function's read, though it moves Handler_update" in testDbApp { _ =>
      val contest = createContest()
      val ids = (1 to 6).map(i => createUser(s"Juror $i", "jury", contest.id).getId)
      val before = DbWrites.counters()
      val (result, rebuilt) = checked {
        // the example's accounts: other examples' rows stay (testing practices §2.1a)
        sql"SELECT id, ROW_NUMBER() OVER (ORDER BY fullname DESC) FROM users WHERE id IN ($ids)".map(_.long(2))
          .list.apply() must haveSize(6)
      }
      (result.isSuccess must beTrue) and (rebuilt === 0) and
        ((DbWrites.counters() - before).update must beGreaterThan(0L))
    }

    "pass a write rolled back: the tables as they were" in testDbApp { _ =>
      val user = createUser("Juror", "jury", None)
      val (result, rebuilt) = checked {
        Try(DB.localTx { implicit s =>
          ApiTokenJdbc.create(user.getId, "t", s"hash-t${Unique.tag()}", "pt", None)
          throw new IllegalStateException("undo")
        }).isFailure must beTrue
      }
      (result.isSuccess must beTrue) and (rebuilt === 0)
    }

    "fail a transaction left open with rows written, and refuse a baseline while one is open" in testDbApp { _ =>
      val user = createUser("Juror", "jury", None)
      lazy val check: WriteCheck = new WriteCheck(() => None)
      check.reset()
      val db = DB(ConnectionPool.borrow())
      try {
        db.begin()
        db.withinTx { implicit s => ApiTokenJdbc.create(user.getId, "t", s"hash-t${Unique.tag()}", "pt", None) }
        Thread.sleep(110) // INNODB_TRX's cache, filled again 100 ms after the check's last read
        val result = check(ok)
        (result.isFailure must beTrue) and
          (result.message must contain("a transaction left open with rows written: connection ")) and
          (Try(check.reset()).failed.toOption.map(_.getMessage) must beSome(contain("transactions open: connection ")))
      } finally {
        db.rollbackIfActive()
        db.close()
      }
    }

    "fail a write before the example (a thread left running), with the fixture built again before it runs" in
      testDbApp { _ =>
        val user = createUser("Juror", "jury", None)
        var rebuilt = 0
        lazy val check: WriteCheck = new WriteCheck(() => { rebuilt += 1; check.reset(); None })
        check.reset()
        token(user)
        var rebuiltBefore = -1
        val result = check { rebuiltBefore = rebuilt; ok }
        (result.isFailure must beTrue) and
          (result.message must contain("since the last check, before this example")) and
          (rebuiltBefore === 1) and (rebuilt === 1)
      }

    "keep the example's own failure beside the write" in testDbApp { _ =>
      val user = createUser("Juror", "jury", None)
      val (result, _) = checked { token(user); ko("the example's own") }
      (result.message must contain("the example's own")) and (result.message must contain("api_token"))
    }

    "pass page GETs and DAO reads, asking for no new fixture" in testDbApp { app =>
      val contest = createContest()
      val organizer = createUser("Organizer", "organizer", contest.id)
      val juror = createUser("Juror", "jury", contest.id)
      val round = createRound(contest, 1, "Round 1")
      addJurors(round, juror)
      val (result, rebuilt) = checked {
        (page(app, organizer, s"/roundstat/${round.getId}") === 200) and
          (page(app, juror, s"/gallery/round/${round.getId}/user/${juror.getId}/page/1") === 200) and
          (User.findById(juror.getId).map(_.getId) must beSome(juror.getId)) and
          (ApiTokenJdbc.findByUser(juror.getId) must beEmpty)
      }
      (result.isSuccess must beTrue) and (rebuilt === 0)
    }
  }

  "a ReadOnlyFixtureSpec's example" should {

    "refuse a cleanup (SharedTestDb's, SharedPlayApp's), the fixture kept" in
      testDbApp { _ =>
        val p = probe()
        p.beforeAll()
        def refused(cleanup: => Any) =
          Try(cleanup).failed.toOption.map(_.getMessage) must beSome(contain("would take the fixture away"))
        val result = p.example {
          refused(SharedTestDb.truncateAll()) and refused(SharedPlayApp.truncateAll())
        }
        (result.isSuccess must beTrue) and (ContestJuryJdbc.findById(p.current) must beSome) and
          (SharedTestDb.truncateAll() must not(throwAn[Exception]))
      }

    "stop after an example that created a table: each later one an error naming it" in testDbApp { _ =>
      val p = probe()
      p.beforeAll()
      try {
        val first = p.example { execute(sql"CREATE TABLE write_check_probe (id INT PRIMARY KEY)"); ok }
        val later = Seq(p.example(ok), p.example(ok))
        (first.isFailure must beTrue) and forall(later) { r =>
          (r.isError must beTrue) and
            (r.message must contain("example 1 of this spec (in the order run) changed the schema")) and
            (r.message must contain("write_check_probe (created)"))
        }
      } finally execute(sql"DROP TABLE IF EXISTS write_check_probe")
    }

    "report a failed build as each example's error, with the build's own cause" in testDbApp { _ =>
      val p = new ReadOnlyFixtureProbe[Unit] {
        override protected def buildFixture(app: Application): Unit =
          throw new IllegalStateException("the build's own cause")
        override protected def fixtureRows(f: Unit): FixtureRows.Roots = FixtureRows.Roots()
      }
      p.beforeAll()
      forall(Seq(p.example(ok), p.example(ok))) { r =>
        (r.isError must beTrue) and (r.message must contain("the build's own cause"))
      }
    }
  }
}

/** [[ReadOnlyFixtureSpec]] with its examples' wrapping (`around`) callable from [[WriteCheckSpec]]:
  * abstract, so that no runner finds it as a spec; an instance is an anonymous class.
  */
abstract class ReadOnlyFixtureProbe[F] extends ReadOnlyFixtureSpec[F] {
  def example[R: AsResult](r: => R): Result = around(r)
  def current: F = fixture
}
