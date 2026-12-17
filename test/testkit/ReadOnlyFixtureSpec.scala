package testkit

import db.scalikejdbc.{SharedPlayApp, SharedTestDb}
import org.specs2.execute.{AsResult, Failure, Result}
import org.specs2.specification.{AroundEach, BeforeAll}
import play.api.Application
import play.api.inject.guice.GuiceableModule

/** The base of a spec through the shared Play app whose examples only read (testing practices
  * §2.1b): the tables cleaned once and the fixture (`F`) built once, before the first example
  * ([[buildFixture]]), instead of a cleanup and a build in each. The examples run on the shared app
  * as the fixture left it ([[readApp]]), each with the caches a cleanup resets reset
  * (`SharedTestDb.resetCaches`), and read the fixture as [[fixture]].
  *
  * Each example runs under the [[WriteCheck]]: a row written, updated or deleted by anything (the
  * app's request, the test's own code, a thread left running) fails the example, naming MariaDB's
  * counters and the tables that changed, and the fixture is built again before the next example, so
  * that a writing example fails alone. An example that writes belongs in a spec that cleans per
  * example ([[AppDbSpec]]): a spec that mixes the two splits in two. Page GETs write nothing (the
  * contest switch and `last_seen` are the cookie); a Bearer request (`api_token.last_used_at`) or an
  * OAuth sign-in writes.
  *
  * `testDbApp` and its variants clean the tables, so here they refuse.
  */
abstract class ReadOnlyFixtureSpec[F] extends AppDbSpec with BeforeAll with AroundEach {

  /** The spec's fixture, built once after the cleanup, with the shared app. */
  protected def buildFixture(app: Application): F

  @volatile private var built: Option[F] = None

  private val check = new WriteCheck(() => setUp())

  /** The fixture [[buildFixture]] built. */
  protected final def fixture: F =
    built.getOrElse(throw new IllegalStateException("the fixture is built in beforeAll, before the first example"))

  override def beforeAll(): Unit = setUp()

  private def setUp(): Unit = {
    SharedPlayApp.init()
    SharedPlayApp.truncateAll()
    built = Some(buildFixture(SharedPlayApp.app))
    check.reset()
  }

  /** `body` with the shared app, its tables as the fixture left them. */
  protected final def readApp[T](body: Application => T): T = body(SharedPlayApp.app)

  /** [[readApp]] with the shared app's Commons, monument lists and category files answering from
    * `fakes` for this example (testing practices §2.6), reset when `body` ends, with the app's caches
    * of their answers.
    */
  protected final def readAppFaking[T](fakes: SharedWikimedia.Fakes)(body: Application => T): T = {
    SharedWikimedia.set(fakes)
    try body(SharedPlayApp.app)
    finally SharedTestDb.resetCaches()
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

  override protected def around[R: AsResult](r: => R): Result = check { SharedTestDb.resetCaches(); r }
}

/** [[ReadOnlyFixtureSpec]]'s write check: MariaDB's global write counters ([[DbWrites]]) read before
  * and after each example, and the tables' checksums to name what changed. A write since the last
  * check (between examples: a thread left running) or in the example fails the example, and
  * `rebuild` runs (the cleanup and the fixture again, which ends in [[reset]]): before the example
  * for a write before it, after it for one in it.
  */
final class WriteCheck(rebuild: () => Unit) {

  @volatile private var last: DbWrites.Counters = _
  @volatile private var sums: Map[String, Long] = Map.empty

  /** The counters and checksums now are the baseline: after the fixture's build. */
  def reset(): Unit = {
    sums = DbWrites.checksums()
    last = DbWrites.counters()
  }

  def apply[R: AsResult](r: => R): Result = {
    require(last != null, "the write check's baseline is taken after the fixture's build (reset)")
    val before = writes("since the last check, before this example")
    before.foreach(_ => rebuild())
    val result = AsResult(r)
    val during = writes("in this example")
    during.foreach(_ => rebuild())
    val found = before.toSeq ++ during
    if (found.isEmpty) result
    else Failure(((if (result.isSuccess) Nil else Seq(result.message)) ++ found).mkString("; "))
  }

  /** A failure's message if the counters moved since `last` (then the baseline moves on). */
  private def writes(when: String): Option[String] = {
    val now = DbWrites.counters()
    val moved = now - last
    last = now
    Option.when(!moved.isZero) {
      val tables = DbWrites.changed(sums)
      val where =
        if (tables.isEmpty) "no table's checksum changed: a write rolled back or undone"
        else s"tables changed: ${tables.mkString(", ")}"
      s"the database was written $when ($moved; $where): a ReadOnlyFixtureSpec's examples only read, " +
        "an example that writes goes to a spec that cleans per example (testing practices §2.1b)"
    }
  }
}
