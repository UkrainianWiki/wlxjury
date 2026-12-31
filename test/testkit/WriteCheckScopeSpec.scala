package testkit

import db.scalikejdbc.{Round, User}
import org.specs2.execute.Result
import play.api.Application
import scalikejdbc._
import testkit.TestData._
import ua.org.wikimedia.wlx.jury.ContestJury

import scala.util.Try

/** What the write check scoped to a fixture's rows ([[FixtureRows]], a [[ReadOnlyFixtureSpec]]'s beside other specs)
  * sees of a write, against the whole server's check (testing practices §2.1b): each write below under both, a
  * baseline each taken just before it, the fixture one contest with its juror, round, file and vote. The scoped check
  * sees a write to the fixture's rows (its contest's, its round's, its accounts' and its files', also in another
  * contest) and a definition changed; it misses one to another contest's rows, to a row of no contest of the fixture
  * (a new account, a file, a category, a job, a criterion), to the unscoped tables and a transaction left open. And
  * the fixture's removal (by its baseline's keys too) and the stop after a table renamed, which its read can't follow.
  */
class WriteCheckScopeSpec extends DbSpec with SerialGroup {
  override protected def serialReason: String =
    "reads the whole server's state as root, runs DDL and moves the server's legacy password retirement"

  private final case class World(own: ContestJury, ownRound: Round, ownJuror: User, ownFile: Long, spareFile: Long,
      other: ContestJury, otherRound: Round, otherJuror: User, otherFile: Long)

  private def world(): World = {
    val own = createContest()
    val other = createContest("WLE")
    val ownJuror = createUser("Juror", "jury", own.id)
    val otherJuror = createUser("Other juror", "jury", other.id)
    val ownRound = createRound(own, 1, "Own")
    val otherRound = createRound(other, 1, "Other")
    addJurors(ownRound, ownJuror)
    addJurors(otherRound, otherJuror)
    val files = newFiles(3)(n => s"80-361-$n").map(_.pageId)
    insertVote(files(0), 1, ownJuror.getId, ownRound.getId)
    insertVote(files(2), 1, otherJuror.getId, otherRound.getId)
    // the spare file is the fixture's by its contest: not yet in a round
    sql"UPDATE images SET contest = ${own.getId} WHERE page_id = ${files(1)}".update.apply()
    World(own, ownRound, ownJuror, files(0), files(1), other, otherRound, otherJuror, files(2))
  }

  /** Whether each check failed `write`: the whole server's, and the one scoped to `w`'s own contest. */
  private def seen(w: World)(write: => Unit): (Boolean, Boolean) = {
    val keys = FixtureRows.keys(FixtureRows.Roots(contests = Set(w.own.getId)))
    val whole = new WriteCheck(() => None)
    val scoped = new WriteCheck(() => None, () => Some(keys))
    scoped.reset()
    whole.reset()
    var inner: Result = ok
    val outer = whole { inner = scoped { write; ok }; ok }
    (outer.isFailure, inner.isFailure)
  }

  private def job(contest: Option[Long]): Unit = {
    sql"""INSERT INTO job (kind, status, params, state, contest_id)
          VALUES ('write-check-probe', 'done', '{}', '{}', $contest)""".update.apply()
    ()
  }

  /** Each write: its name, whether the whole check sees it, whether the scoped one does. */
  private def writes(w: World): Seq[(String, Boolean, Boolean, () => Unit)] = Seq(
    // (a) the fixture's own rows
    ("its contest's name", true, true,
      () => { sql"UPDATE contest_jury SET name = CONCAT(name, '+') WHERE id = ${w.own.getId}".update.apply(); () }),
    ("a vote in its round", true, true, () => { insertVote(w.spareFile, 1, w.ownJuror.getId, w.ownRound.getId); () }),
    ("its juror taken off its round", true, true, () => removeRoundUser(w.ownRound, w.ownJuror)),
    ("its juror's account", true, true,
      () => { sql"UPDATE users SET lang = 'uk' WHERE id = ${w.ownJuror.getId}".update.apply(); () }),
    ("an API token of its juror (a Bearer request's write)", true, true,
      () => { createApiToken(w.ownJuror.getId, s"probe${Unique.tag()}", None); () }),
    ("a job of its contest", true, true, () => job(w.own.id)),
    ("its file's width", true, true,
      () => { sql"UPDATE images SET width = width + 1 WHERE page_id = ${w.ownFile}".update.apply(); () }),
    ("its juror's vote in another contest's round", true, true,
      () => { insertVote(w.otherFile, -1, w.ownJuror.getId, w.otherRound.getId); () }),
    ("an index added", true, true, () => { sql"ALTER TABLE category ADD INDEX write_scope_probe (title)".execute.apply(); () }),
    // (b) another contest's rows
    ("another contest's name", true, false,
      () => { sql"UPDATE contest_jury SET name = CONCAT(name, '+') WHERE id = ${w.other.getId}".update.apply(); () }),
    ("a vote in another contest's round", true, false,
      () => {
        sql"UPDATE vote SET rate = rate + 1 WHERE round_id = ${w.otherRound.getId} AND jury_id = ${w.otherJuror.getId}"
          .update.apply();
        ()
      }),
    ("another contest's juror's account", true, false,
      () => { sql"UPDATE users SET lang = 'uk' WHERE id = ${w.otherJuror.getId}".update.apply(); () }),
    ("a change log row of another contest", true, false,
      () => {
        sql"""INSERT INTO contest_change (contest_id, actor_id, kind)
            VALUES (${w.other.getId}, ${w.otherJuror.getId}, 'identity')""".update.apply(); ()
      }),
    // (c) a row of no fixture's key
    ("an account of no contest", true, false, () => { createUser("Nobody", "jury", None); () }),
    ("a file of no contest", true, false, () => { newFiles(1)(_ => "80-361-9"); () }),
    ("a category", true, false,
      () => { sql"INSERT INTO category (title) VALUES (${"Probe" + Unique.tag()})".update.apply(); () }),
    ("a job of no contest", true, false, () => job(None)),
    ("a criterion", true, false,
      () => {
        sql"INSERT INTO criterion (message_key, fallback_name) VALUES ('probe', ${"Probe" + Unique.tag()})".update
          .apply();
        ()
      }),
    ("the server's legacy password retirement (an unscoped table)", true, false,
      () => { sql"UPDATE legacy_password_retirement SET retire_at = retire_at + INTERVAL 1 DAY".update.apply(); () })
  )

  "a write" should {

    "be seen by the whole server's check, and by the scoped one only on the fixture's rows" in {
      val w = world()
      val retireAt = sql"SELECT CAST(retire_at AS CHAR) FROM legacy_password_retirement".map(_.stringOpt(1)).list.apply()
      try {
        val found = writes(w).map { case (name, _, _, write) => name -> seen(w)(write()) }
        found === writes(w).map { case (name, whole, scoped, _) => name -> (whole -> scoped) }
      } finally {
        sql"ALTER TABLE category DROP INDEX IF EXISTS write_scope_probe".execute.apply()
        retireAt.foreach(at => sql"UPDATE legacy_password_retirement SET retire_at = $at".update.apply())
      }
    }

    "left open in a transaction, be seen by the whole server's check alone" in {
      val w = world()
      val keys = FixtureRows.keys(FixtureRows.Roots(contests = Set(w.own.getId)))
      val whole = new WriteCheck(() => None)
      val scoped = new WriteCheck(() => None, () => Some(keys))
      scoped.reset()
      whole.reset()
      val db = DB(ConnectionPool.borrow())
      try {
        var inner: Result = ok
        val outer = whole {
          inner = scoped {
            db.begin()
            db.withinTx { implicit s =>
              sql"UPDATE contest_jury SET name = CONCAT(name, '+') WHERE id = ${w.own.getId}".update.apply()
            }
            Thread.sleep(110) // INNODB_TRX's cache, filled again 100 ms after the check's last read
            ok
          }
          ok
        }
        (outer.isFailure must beTrue) and (outer.message must contain("a transaction left open")) and
          (inner.isFailure must beFalse)
      } finally {
        db.rollbackIfActive()
        db.close()
      }
    }

    "be removed with the rows an example cut off the fixture's roots, by the keys of its baseline" in {
      val w = world()
      val roots = FixtureRows.Roots(contests = Set(w.own.getId))
      val before = FixtureRows.keys(roots)
      // the juror's memberships deleted: no longer a member of the fixture's contest or round
      sql"DELETE FROM user_contest WHERE user_id = ${w.ownJuror.getId}".update.apply()
      sql"DELETE FROM round_user WHERE user_id = ${w.ownJuror.getId}".update.apply()
      (FixtureRows.keys(roots).accounts must not(contain(w.ownJuror.getId))) and {
        FixtureRows.remove(roots, Some(before))
        sql"SELECT COUNT(*) FROM users WHERE id = ${w.ownJuror.getId}".map(_.long(1)).single.apply() must beSome(0L)
      }
    }

    "after a table renamed, stop the examples after it, though its fixture's rows can't be read" in {
      val w = world()
      val keys = FixtureRows.keys(FixtureRows.Roots(contests = Set(w.own.getId)))
      val scoped = new WriteCheck(() => None, () => Some(keys))
      scoped.reset()
      try {
        // the scoped read of the renamed table fails in the check after the example
        val renamed = Try(scoped { sql"RENAME TABLE screen_profile TO write_scope_probe".execute.apply(); ok })
        val next = scoped(ok)
        (renamed.toOption.exists(_.isSuccess) must beFalse) and (next.isError must beTrue) and
          (next.message must contain("example 1 of this spec (in the order run) changed the schema"))
      } finally sql"RENAME TABLE IF EXISTS write_scope_probe TO screen_profile".execute.apply()
    }

    "be removed with the fixture's rows, and leave another contest's" in {
      val w = world()
      val roots = FixtureRows.Roots(contests = Set(w.own.getId))
      FixtureRows.remove(roots)
      (FixtureRows.counts(FixtureRows.keys(roots)) must beEmpty) and
        (FixtureRows.counts(FixtureRows.keys(FixtureRows.Roots(contests = Set(w.other.getId)))) must
          havePairs("contest_jury" -> 1L, "round" -> 1L, "vote" -> 1L, "round_user" -> 1L, "users" -> 1L))
    }
  }

  /** A probe of the base, one spec in flight or not as given, whose build makes a contest it names, the contest's
    * juror and what `more` makes, its roots the contest alone.
    */
  private def probe(alone: Boolean, more: () => Unit = () => ()): ReadOnlyFixtureProbe[(Long, Long)] =
    new ReadOnlyFixtureProbe[(Long, Long)] {
      override protected def oneSpecInFlight: Boolean = alone
      override protected def buildFixture(app: Application): (Long, Long) = {
        val c = createContest()
        val juror = createUser("Juror", "jury", c.id)
        more()
        (c.getId, juror.getId)
      }
      override protected def fixtureRows(f: (Long, Long)): FixtureRows.Roots = FixtureRows.Roots(contests = Set(f._1))
    }

  private def accounts(id: Long): Option[Long] =
    sql"SELECT COUNT(*) FROM users WHERE id = $id".map(_.long(1)).single.apply()

  "a ReadOnlyFixtureSpec's build" should {

    "fail, one spec in flight, when it made rows its roots don't reach: each table named with its count" in {
      val p = probe(alone = true, () => { createContest("WLE"); createUser("Nobody", "jury", None); () })
      p.beforeAll()
      val result = p.example(ok)
      (result.isError must beTrue) and (result.message must contain("rows its roots don't reach")) and
        (result.message must endWith("contest_jury: 1, users: 1"))
    }

    "pass, one spec in flight, when its roots reach every row it made" in {
      val p = probe(alone = true)
      p.beforeAll()
      p.example(ok).isSuccess must beTrue
    }

    "read the whole server one spec in flight, and the fixture's rows beside others" in {
      val other = createContest("WLE")
      def renamed(alone: Boolean) = {
        val p = probe(alone)
        p.beforeAll()
        p.example { sql"UPDATE contest_jury SET name = CONCAT(name, '+') WHERE id = ${other.getId}".update.apply(); ok }
      }
      (renamed(alone = true).isFailure must beTrue) and (renamed(alone = false).isSuccess must beTrue)
    }

    "built again after a write, remove the old build's rows by its baseline's keys, an account cut off them too" in {
      val p = probe(alone = false)
      p.beforeAll()
      val (_, juror) = p.current
      // the juror's membership deleted: a write, so the fixture is built again, and the juror no longer reached
      val result = p.example { sql"DELETE FROM user_contest WHERE user_id = $juror".update.apply(); ok }
      (result.isFailure must beTrue) and (p.current._2 must not(beEqualTo(juror))) and (accounts(juror) must beSome(0L))
    }
  }

}
