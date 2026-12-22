package testkit

import db.scalikejdbc.{SharedPlayApp, SharedTestDb}
import org.specs2.execute.{AsResult, Error, Failure, Result}
import org.specs2.specification.{AroundEach, BeforeAll}
import play.api.Application
import play.api.inject.guice.GuiceableModule

import scala.annotation.tailrec
import scala.util.Try

/** The base of a spec through the shared Play app whose examples only read (testing practices
  * §2.1b): the tables cleaned once and the fixture (`F`) built once, before the first example
  * ([[buildFixture]]), instead of a cleanup and a build in each. The examples run on the shared app
  * as the fixture left it ([[readApp]]), each with the caches a cleanup resets reset
  * (`SharedTestDb.resetCaches`), and read the fixture as [[fixture]].
  *
  * Each example runs under the [[WriteCheck]]: a table whose rows or definition differ from the
  * fixture's after the example (a row written, a `TRUNCATE`, an `ALTER`, by the app's request, the
  * test's own code or a thread left running) fails it, naming the tables, and the fixture is built
  * again before the next example, so that a writing example fails alone. An example that writes
  * belongs in a spec that cleans per example ([[AppDbSpec]]): a spec that mixes the two splits in
  * two. Page GETs write nothing (the contest switch and `last_seen` are the cookie); a Bearer request
  * (`api_token.last_used_at`) or an OAuth sign-in writes.
  *
  * `testDbApp` and its variants clean the tables, so here they refuse, and so does every cleanup in
  * an example (`SharedTestDb.truncateAll`, `withCsrfApp`, `ProductionFilters.withSharedApp`): they
  * end in `SharedTestDb.refusingCleanups`'s error. A failed build is every example's error, with its
  * own cause.
  */
abstract class ReadOnlyFixtureSpec[F] extends AppDbSpec with BeforeAll with AroundEach with SerialGroup {

  /** Each of its specs: the write check reads the whole server's state as root ([[DbWrites]]), so another spec's
    * write beside it would fail its example (testing practices §2.7).
    */
  override protected def serialReason: String =
    "its write check reads the whole server's state as root, which another spec's write would change"

  /** The spec's fixture, built once after the cleanup, with the shared app. */
  protected def buildFixture(app: Application): F

  @volatile private var built: Option[F] = None

  /** Why the last build failed, if it did: each example's error until a build succeeds. */
  @volatile private var buildError: Option[Throwable] = None

  private val check = new WriteCheck(() => setUp())

  /** The fixture [[buildFixture]] built. */
  protected final def fixture: F =
    built.getOrElse(throw new IllegalStateException("the fixture is built in beforeAll, before the first example"))

  override def beforeAll(): Unit = { val _ = setUp() }

  /** The cleanup, the build and the write check's baseline; the error that stopped them, if one did. */
  private def setUp(): Option[Throwable] = {
    built = None
    buildError = Try {
      SharedPlayApp.init()
      SharedPlayApp.truncateAll()
      built = Some(buildFixture(SharedPlayApp.app))
      check.reset()
    }.failed.toOption
    buildError
  }

  /** `body` with the shared app, its tables as the fixture left them. */
  protected final def readApp[T](body: Application => T): T = ExampleScope.checked(body(SharedPlayApp.app))

  /** [[readApp]] with the shared app's Commons, monument lists and category files answering from
    * `fakes` for this example (testing practices §2.6), reset when `body` ends, with the app's caches
    * of their answers.
    */
  protected final def readAppFaking[T](fakes: SharedWikimedia.Fakes)(body: Application => T): T = {
    ExampleScope.checked {
      SharedWikimedia.set(fakes)
      try body(SharedPlayApp.app)
      finally SharedTestDb.resetCaches()
    }
  }

  private def refuse(what: String): Nothing = throw new UnsupportedOperationException(
    s"$what cleans the tables, and a ReadOnlyFixtureSpec builds its fixture once: use readApp, or an AppDbSpec")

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
          "a cleanup in a ReadOnlyFixtureSpec's example would take the fixture away (truncateAll, withCsrfApp, " +
            "withSharedApp): an example that needs one goes to a spec that cleans per example (testing practices §2.1b)"
        )(r)
      }
  }
}

private[testkit] object ReadOnlyFixtureSpec {

  /** An example's error when the fixture's build failed: the build's own exception and message. */
  def buildFailed(e: Throwable): Result = Error(s"the fixture's build failed: $e", e)
}

/** [[ReadOnlyFixtureSpec]]'s write check: the database's state ([[DbWrites.State]], the tables'
  * checksums and definitions) after each example against its baseline, taken after the fixture's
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
final class WriteCheck(rebuild: () => Option[Throwable]) {
  import WriteCheck._

  @volatile private var base: DbWrites.State = _
  @volatile private var counters: DbWrites.Counters = _

  /** The state now is the baseline: after the fixture's build. Taken when nothing writes: no other
    * connection's transaction open with rows written (one the build left would commit or roll back
    * later; read fresh, up to 100 ms after the last read), and the counters the same before and
    * after the state is read. Taken again while either holds, up to [[Tries]] times, then refused
    * (the build's error, every example's).
    */
  def reset(): Unit = {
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
    broken.foreach(b => return Error(b))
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
    val left = open(Tries)
    val now = DbWrites.counters()
    val moved = now - counters
    counters = now
    val state = Option.when(!moved.isZero)(DbWrites.state(Option.when(moved.ddl == 0)(base)))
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
