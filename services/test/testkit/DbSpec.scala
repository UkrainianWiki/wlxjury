package testkit

import db.scalikejdbc.{SharedTestDb, TestDb}
import org.specs2.execute.{AsResult, Result}
import org.specs2.mutable.Specification
import org.specs2.specification.{AroundEach, BeforeAll, BeforeEach}
import scalikejdbc.{AutoSession, DBSession}

/** What [[DbSpec]] and [[ScopedDbSpec]] share: a spec on the shared test database without a Play app, through
  * services or `autoSession`: the container and the migrations before the first example (`SharedTestDb.init()`,
  * which empties the tables once per JVM), the id-keyed caches reset before each example
  * (`SharedTestDb.beforeExample()`; the examples run beside the rows of the examples before them, isolated by the
  * ids the database assigns: testing practices §2.1a, §1.9a), each example a scope of [[LiveWikimedia.checked]] (a
  * refusal of the live Wikimedia caught by the example's code fails it, testing practices §5.3), and the DAO
  * accessors and fixtures of [[TestDb]]. It says neither `sequential` nor why its examples may run at once: a spec
  * extends one of the two, which say it.
  */
abstract class DbSpecBase extends Specification with TestDb with BeforeAll with BeforeEach with AroundEach {

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.beforeExample()
  override protected def around[R: AsResult](r: => R): Result = ExampleScope.checked(AsResult(r))

  /** The session of the spec's own reads and writes outside a transaction: the auto session, which each
    * DAO method once defaulted to (the explicit-sessions plan's `readers-no-default`: the app's methods take
    * the caller's session, a spec passes this one; the maintainer's decision of 2026-12-19). Named `s`, as
    * the specs' own transactions name theirs (`DB.localTx { implicit s => }`): a local `s` shadows this one,
    * where another name would make the two ambiguous.
    */
  protected implicit val s: DBSession = AutoSession
}

/** The base of a spec on the shared test database without a Play app, through services or `autoSession`
  * ([[DbSpecBase]]), whose examples run one after another (`sequential`) until its package's fixtures are
  * converted (the explicit-sessions plan's `parallel-specs`): then it extends [[ScopedDbSpec]].
  *
  * A spec that needs more before each example overrides `before` and calls `super.before`; one
  * that still needs empty tables before each example mixes in [[CleanTablesEachExample]] with its reason; one
  * whose examples roll back instead (`AutoRollbackDb { implicit session => }`) extends [[RollbackDbSpec]] or [[ScopedRollbackDbSpec]]. An
  * abstract class, so that the traits' forwarders are generated once, not in each spec (plan
  * 2026-11-30-test-framework-evaluation.md §5.1's base classes).
  */
abstract class DbSpec extends DbSpecBase {
  sequential
}

/** [[DbSpec]] with its examples at once: the base of a converted spec (the explicit-sessions plan's
  * `parallel-specs`, testing practices §2.7a), whose every example builds its own rows (the ids the database assigns,
  * [[Unique]] values) and reads and writes only them (no whole-table count, `findAll` without a filter, or `DELETE`
  * or `UPDATE` without its ids), and whose examples share no mutable state. specs2 runs them on its own pool
  * (`specs2ThreadsNb`: 2N for N specs in flight, at least 4, also at the default, so at most 3 examples at once
  * there; testing practices §8.5). A spec under it whose examples must still run
  * in order says `sequential` with a [[SequentialExamples.sequentialReason]] (`ExamplesAtOnceSpec`). When every spec
  * on [[DbSpec]] is converted, `DbSpec` drops its `sequential` and gives this reason, and this base goes.
  */
abstract class ScopedDbSpec extends DbSpecBase with ExamplesAtOnce {
  override protected def parallelReason: String =
    "each example's rows are its own (database-assigned ids, Unique values), read and written by their ids alone"
}

/** What [[RollbackDbSpec]] and [[ScopedRollbackDbSpec]] share: a DAO spec on the shared test database whose examples
  * clean up after themselves: each rolls back (`AutoRollbackDb { implicit session => }`) or reads only the schema; the rows the
  * examples before it committed stay (the cleanup runs once per JVM, testing practices §2.1a). The container and the
  * migrations before the first example (`SharedTestDb.init()`) and the DAO accessors and fixtures of [[TestDb]]; no
  * truncation before each example. A spec that reads committed data (a DAO method on `autoSession`) extends
  * [[DbSpec]] instead: a rolled-back transaction is invisible to it (testing practices §2.1). Each example is a scope
  * of [[LiveWikimedia.checked]], as [[DbSpec]]'s (kept by scope, [[RefusalRecord]]: a refusal on an example's own
  * thread fails only that example). It says neither `sequential` nor why its examples may run at once: a spec
  * extends one of the two, which say it.
  */
abstract class RollbackDbSpecBase extends Specification with TestDb with BeforeAll with AroundEach {

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def around[R: AsResult](r: => R): Result = ExampleScope.checked(AsResult(r))

  /** The session of the spec's own reads outside an example's transaction: the auto session, which each
    * DAO method once defaulted to (the explicit-sessions plan's `readers-no-default`; the maintainer's
    * decision of 2026-12-19). Named `session`, as `AutoRollbackDb`'s is: inside `AutoRollbackDb { implicit session => }`
    * the example's own transaction shadows this one.
    */
  protected implicit val session: DBSession = AutoSession
}

/** The base of a DAO spec whose examples roll back ([[RollbackDbSpecBase]]) and run one after another
  * (`sequential`): a rolled-back example still takes InnoDB's locks on the keys it inserts, so examples of fixed ids
  * or keys at once wait for each other or deadlock (the parallel spike, the test-cost plan's §12). The specs whose
  * examples' keys are their own extend [[ScopedRollbackDbSpec]] (the explicit-sessions plan's `parallel-specs`,
  * package 2); this base is left to the serial group's specs and to those of later packages (`db.ColumnLengthSpec`).
  */
abstract class RollbackDbSpec extends RollbackDbSpecBase {
  sequential
}

/** [[RollbackDbSpec]] with its examples at once: the base of a converted rollback spec (the explicit-sessions plan's
  * `parallel-specs`, package 2; testing practices §2.7a). Its examples' rows are invisible to each other until they
  * roll back (READ COMMITTED), but their locks are not: every key an example inserts or locks is its own (the ids
  * the database assigns, [[Unique]] values, page ids and monument ids), so no two examples write the same key, and
  * its examples share no mutable state. One may still wait a moment for another's rollback: InnoDB also locks the
  * record next to a key a statement looks for, which with interleaved ids is often another example's (testing
  * practices §2.7a). specs2 runs them on its own pool, as [[ScopedDbSpec]]'s (testing
  * practices §8.5). A spec under it whose examples must still run in order says `sequential` with a
  * [[SequentialExamples.sequentialReason]] (`ExamplesAtOnceSpec`). When every spec on [[RollbackDbSpec]] is
  * converted, `RollbackDbSpec` drops its `sequential` and gives this reason, and this base goes.
  */
abstract class ScopedRollbackDbSpec extends RollbackDbSpecBase with ExamplesAtOnce {
  override protected def parallelReason: String =
    "each example's keys are its own (database-assigned ids, Unique values) and its rows roll back with it"
}
