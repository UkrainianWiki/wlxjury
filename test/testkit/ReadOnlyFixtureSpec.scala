package testkit

import db.scalikejdbc.{SharedPlayApp, SharedTestDb}
import org.specs2.execute.{AsResult, Error, Failure, Result}
import org.specs2.specification.{AroundEach, BeforeAll}
import play.api.Application
import play.api.inject.guice.GuiceableModule

import scala.annotation.tailrec
import scala.util.Try

/** The base of a spec through the shared Play app whose examples only read (testing practices
  * §2.1b): the fixture (`F`) built once, before the first example ([[buildFixture]]), beside the rows of other
  * examples and specs, instead of a build in each. The examples run on the shared app as the fixture left it
  * ([[readApp]]), each with the caches a cleanup resets reset (`SharedTestDb.resetCaches`), and read the fixture as
  * [[fixture]]. The spec names the fixture's roots ([[fixtureRows]]), from which its rows follow ([[FixtureRows]]).
  *
  * Each example runs under the [[WriteCheck]]: a table whose rows or definition differ from the
  * fixture's after the example (a row written, a `TRUNCATE`, an `ALTER`, by the app's request, the
  * test's own code or a thread left running) fails it, naming the tables, and the fixture's rows are deleted and it
  * is built again before the next example, so that a writing example fails alone. Alone in the JVM (one spec in
  * flight, as on CI) the check reads every table, and the build fails if it made a row its roots don't reach; beside
  * other specs it reads only the fixture's rows, so its specs are not in the serial group. An example that writes
  * belongs in an [[AppDbSpec]]: a spec that mixes the two splits in
  * two. Page GETs write nothing (the contest switch and `last_seen` are the cookie); a Bearer request
  * (`api_token.last_used_at`) or an OAuth sign-in writes.
  *
  * `testDbApp` and its variants are a writing spec's, so here they refuse, and so does every cleanup in
  * an example (`SharedTestDb.truncateAll`): it ends in `SharedTestDb.refusingCleanups`'s error. A failed build is every example's error, with its
  * own cause.
  */
abstract class ReadOnlyFixtureSpec[F] extends AppDbSpec with BeforeAll with AroundEach {

  /** The spec's fixture, built with the shared app, once, and again after an example wrote. */
  protected def buildFixture(app: Application): F

  /** The fixture's roots ([[FixtureRows.Roots]]): its contests, and the accounts, rounds and files of none of them.
    * The rest of its rows follows from them; alone in the JVM the build fails if it made a row they don't reach.
    */
  protected def fixtureRows(fixture: F): FixtureRows.Roots

  @volatile private var built: Option[F] = None

  /** The keys of [[built]]'s rows, for the scoped check and for its removal. */
  @volatile private var keys: Option[FixtureRows.Keys] = None

  /** Why the last build failed, if it did: each example's error until a build succeeds. */
  @volatile private var buildError: Option[Throwable] = None

  /** A spec of the serial group for another reason (a capture of every thread's lines, ScalikeJDBC's listener) runs
    * alone: it keeps the cleanup before each build and the whole server's check, as before.
    */
  private val alone = this.isInstanceOf[SerialGroup]

  /** Whether the JVM runs one spec at a time ([[ReadOnlyFixtureSpec.oneInFlight]]); a probe of the base sets it. */
  protected def oneSpecInFlight: Boolean = ReadOnlyFixtureSpec.oneInFlight

  /** Whether the write check reads the whole server's state: alone, or when the JVM runs one spec at a time. */
  private def whole = alone || oneSpecInFlight

  private val check = new WriteCheck(() => setUp(), () => if (whole) None else keys)

  /** The fixture [[buildFixture]] built. */
  protected final def fixture: F =
    built.getOrElse(throw new IllegalStateException("the fixture is built in beforeAll, before the first example"))

  override def beforeAll(): Unit = { val _ = setUp() }

  /** The build (after the last build's rows removed: a build again) and the write check's baseline; the error that
    * stopped them, if one did.
    */
  private def setUp(): Option[Throwable] = {
    val last = built
    val lastKeys = keys
    built = None
    keys = None
    buildError = Try {
      SharedPlayApp.init()
      // the last build's keys too: an example may have cut a row off them (a membership deleted)
      if (alone) SharedPlayApp.truncateAll() else last.foreach(f => FixtureRows.remove(fixtureRows(f), lastKeys))
      val census = Option.when(whole)(FixtureRows.census())
      val f = buildFixture(SharedPlayApp.app)
      val k = FixtureRows.keys(fixtureRows(f))
      census.foreach(FixtureRows.requireComplete(_, k))
      built = Some(f)
      keys = Some(k)
      check.reset()
    }.failed.toOption
    buildError
  }

  /** `body` with the shared app, its tables as the fixture left them. */
  protected final def readApp[T](body: Application => T): T = ExampleScope.checked(body(SharedPlayApp.app))

  /** [[readApp]] with the shared app's Commons, monument lists and category files answering from
    * `fakes` the keys they own (testing practices §2.6), until `body` ends, with what the app keeps of
    * their answers for those keys.
    */
  protected final def readAppFaking[T](fakes: SharedWikimedia.Fakes)(body: Application => T): T =
    ExampleScope.checked(SharedWikimedia.faking(fakes)(body(SharedPlayApp.app)))

  private def refuse(what: String): Nothing = throw new UnsupportedOperationException(
    s"$what is a writing spec's, and a ReadOnlyFixtureSpec builds its fixture once: use readApp, or an AppDbSpec")

  override def testDbApp[T](body: Application => T)(implicit additionalConfig: Map[String, String]): T =
    refuse("testDbApp")

  override def testDbAppFaking[T](fakes: SharedWikimedia.Fakes)(body: Application => T): T =
    refuse("testDbAppFaking")

  override def testDbAppWith[T](overrides: GuiceableModule*)(body: Application => T)(implicit
      additionalConfig: Map[String, String]
  ): T = refuse("testDbAppWith")

  override protected def around[R: AsResult](r: => R): Result = buildError match {
    case Some(e) => ReadOnlyFixtureSpec.buildFailed(e)
    case None    =>
      check {
        SharedTestDb.resetCaches()
        SharedTestDb.refusingCleanups(
          "a cleanup in a ReadOnlyFixtureSpec's example would take the fixture away (truncateAll): an example " +
            "that needs one goes to a spec that cleans per example (testing practices §2.1b)"
        )(r)
      }
  }
}

private[testkit] object ReadOnlyFixtureSpec {

  /** Whether this JVM runs one spec at a time (CI's runs, a recycled one), so that nothing but the spec writes: the
    * write check then reads the whole server's state; beside other specs, only the fixture's rows ([[FixtureRows]]).
    */
  def oneInFlight: Boolean = SpecGate.jvm.inFlight == 1

  /** An example's error when the fixture's build failed: the build's own exception and message. */
  def buildFailed(e: Throwable): Result = Error(s"the fixture's build failed: $e", e)
}

/** [[ReadOnlyFixtureSpec]]'s write check: the database's state ([[DbWrites.State]], the tables'
  * checksums and definitions; with `scope`, the checksums of the fixture's rows alone, [[FixtureRows]], and no
  * other connection's transactions) after each example against its baseline, taken after the fixture's
  * build, and before each example, for a write between two (a thread left running). A table that
  * differs fails the example, naming it, and so does a transaction of another connection left open
  * with rows written ([[DbWrites.openWrites]], waited for a moment first; `INNODB_TRX`'s cache, so
  * one opened within 100 ms may not show), whose rows would show or go when it ends. The state is
  * read only when MariaDB's counters ([[DbWrites.Counters]], InnoDB's redo log among them) moved since the last check, its
  * definitions only when DDL ran: without, nothing could have changed. The counters decide nothing
  * else (a read can move them) and are detail in the message. On a failure `rebuild` runs (the
  * cleanup and the fixture again, which ends in [[reset]], or the error that stopped it): before the
  * example for a change before it, after it for one in it. A rebuild restores rows, not a schema:
  * after a definition changed or a table came or went, no rebuild runs and every remaining example
  * is an error naming the change and the example that made it.
  */
final class WriteCheck(rebuild: () => Option[Throwable], scope: () => Option[FixtureRows.Keys] = () => None) {
  import WriteCheck._

  @volatile private var base: DbWrites.State = _
  @volatile private var counters: DbWrites.Counters = _

  /** The state now is the baseline: after the fixture's build. Taken when nothing writes: no other
    * connection's transaction open with rows written (one the build left would commit or roll back
    * later; read fresh, up to 100 ms after the last read), and the counters the same before and
    * after the state is read. Taken again while either holds, up to [[Tries]] times, then refused
    * (the build's error, every example's).
    */
  def reset(): Unit = scope() match {
    case Some(k) => resetScoped(k)
    case None    => resetWhole()
  }

  /** [[reset]] beside other specs, whose writes move the counters and whose transactions are open: the fixture's rows
    * the same in two reads in a row, and the counters' baseline read before the second, so that a commit after it
    * opens the next check's gate.
    */
  private def resetScoped(k: FixtureRows.Keys): Unit = {
    @tailrec def take(left: Int, last: DbWrites.State): Unit = {
      // the counters before the state: a commit between the two then moves them past the baseline, opening the gate
      val c = DbWrites.counters()
      val s = DbWrites.state(scope = Some(k))
      if (s == last) { base = s; counters = c }
      else if (left > 1) { Thread.sleep(PauseMs); take(left - 1, s) }
      else throw new IllegalStateException(
        "the fixture's rows were still written while the write check took its baseline after the fixture's build " +
          s"(tables changed: ${s.changedSince(last).mkString(", ")}): something the build started still writes")
    }
    take(Tries, DbWrites.state(scope = Some(k)))
  }

  private def resetWhole(): Unit = {
    @tailrec def take(left: Int): Unit = {
      val c0 = DbWrites.counters()
      val open = DbWrites.openWrites(fresh = true)
      val s = DbWrites.state()
      val c1 = DbWrites.counters()
      if (c1 == c0 && open.isEmpty) { base = s; counters = c1 }
      else if (left > 1) { Thread.sleep(PauseMs); take(left - 1) }
      else throw new IllegalStateException(
        "the database was still written while the write check took its baseline after the fixture's build (" +
          (Option.when(c1 != c0)((c1 - c0).toString) ++ Option.when(open.nonEmpty)(
            open.mkString("transactions open: ", ", ", ""))).mkString("; ") +
          "): something the build started still writes")
    }
    take(Tries)
  }

  /** The examples checked so far, to name the one that changed the schema. */
  @volatile private var examples = 0

  /** Why the remaining examples can't run: an example changed the schema, which a rebuild (the
    * cleanup and the fixture, rows only) doesn't restore.
    */
  @volatile private var broken: Option[String] = None

  def apply[R: AsResult](r: => R): Result = {
    if (base == null) return Error("the write check has no baseline: the fixture's build ends in reset()")
    broken match {
      case Some(b) => return Error(b)
      case None    => ()
    }
    examples += 1
    val before = changes("since the last check, before this example")
    before.filterNot(_.schema).flatMap(_ => rebuild()) match {
      case Some(e) => Error(s"${before.fold("")(_.message)}; the fixture's build again failed: $e", e)
      case None if before.exists(_.schema) => Failure(before.fold("")(_.message))
      case None                            =>
        val result = AsResult(r)
        val during = changes("in this example")
        during.filterNot(_.schema).foreach(_ => rebuild())
        val found = (before.toSeq ++ during).map(_.message)
        if (found.isEmpty) result
        else Failure(((if (result.isSuccess) Nil else Seq(result.message)) ++ found).mkString("; "))
    }
  }

  /** What a check found: its message, and whether a definition changed or a table came or went. */
  private final case class Change(message: String, schema: Boolean)

  /** What changed since the baseline, if anything: a table, or a transaction left open with rows
    * written; the counters' baseline moves on. A schema change also stops the remaining examples
    * ([[broken]]): the rebuild would take the changed schema as its baseline.
    */
  private def changes(when: String): Option[Change] = {
    @tailrec def open(left: Int): Seq[String] = {
      val o = DbWrites.openWrites(fresh = false)
      if (o.isEmpty || left <= 1) o else { Thread.sleep(PauseMs); open(left - 1) }
    }
    val keys = scope()
    // beside other specs, their transactions are open too: a scoped check doesn't read them
    val left = if (keys.isEmpty) open(Tries) else Nil
    val now = DbWrites.counters()
    val moved = now - counters
    counters = now
    // a scoped read of a table an example renamed or dropped fails: the schema changed all the same
    val state =
      try Option.when(!moved.isZero)(DbWrites.state(Option.when(moved.ddl == 0)(base), keys))
      catch {
        case e: Exception if moved.ddl != 0 =>
          broken = Some(s"example $examples of this spec (in the order run) changed the schema $when: its fixture's " +
            s"rows could not be read ($e): a ReadOnlyFixtureSpec rebuilds rows, not a schema, so its remaining " +
            "examples don't run; that example goes to a spec that cleans per example (testing practices §2.1b)")
          throw e
      }
    val tables = state.fold(Seq.empty[String])(_.changedSince(base))
    val schema = state.exists(_.definitions != base.definitions)
    val found = Option.when(tables.nonEmpty)(s"tables changed: ${tables.mkString(", ")}; $moved").toSeq ++
      Option.when(left.nonEmpty)(left.mkString("a transaction left open with rows written: ", ", ", ""))
    if (schema)
      broken = Some(
        s"example $examples of this spec (in the order run) changed the schema $when (tables changed: " +
          s"${tables.mkString(", ")}): a ReadOnlyFixtureSpec rebuilds rows, not a schema, so its remaining " +
          "examples don't run; that example goes to a spec that cleans per example (testing practices §2.1b)")
    Option.when(found.nonEmpty) {
      Change(
        s"the database was written $when (${found.mkString("; ")}): a ReadOnlyFixtureSpec's examples only read, " +
          "an example that writes goes to a spec that cleans per example (testing practices §2.1b)" +
          (if (schema) "; the schema changed, so the spec's remaining examples don't run" else ""),
        schema)
    }
  }
}

object WriteCheck {

  /** How often the check looks again while something still writes, and its pause between. */
  val Tries = 5
  val PauseMs = 50L
}
