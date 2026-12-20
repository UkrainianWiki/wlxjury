package testkit

import db.scalikejdbc.{SharedTestDb, TestDb}
import org.specs2.execute.{AsResult, Result}
import org.specs2.mutable.Specification
import org.specs2.specification.{AroundEach, BeforeAll, BeforeEach}
import scalikejdbc.{AutoSession, DBSession}

/** The base of a spec on the shared test database without a Play app, through services or
  * `autoSession`: the container and the migrations before the first example
  * (`SharedTestDb.init()`), every table truncated before each example
  * (`SharedTestDb.truncateAll()`, testing practices §2.1), the examples one after another
  * (`sequential`), each a scope of [[LiveWikimedia.checked]] (a refusal of the live Wikimedia caught by the
  * example's code fails it, testing practices §5.3), and the DAO accessors and fixtures of [[TestDb]].
  *
  * A spec that needs more before each example overrides `before` and calls `super.before`; one
  * whose examples roll back instead (`new AutoRollbackDb { }`) extends [[RollbackDbSpec]]. An
  * abstract class, so that the traits' forwarders are generated once, not in each spec (plan
  * 2026-11-30-test-framework-evaluation.md §5.1's base classes).
  */
abstract class DbSpec extends Specification with TestDb with BeforeAll with BeforeEach with AroundEach {
  sequential

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()
  override protected def around[R: AsResult](r: => R): Result = LiveWikimedia.checked(AsResult(r))

  /** The session of the spec's own reads and writes outside a transaction: the auto session, which each
    * DAO method once defaulted to (the explicit-sessions plan's `readers-no-default`: the app's methods take
    * the caller's session, a spec passes this one; the maintainer's decision of 2026-12-19). Named `s`, as
    * the specs' own transactions name theirs (`DB.localTx { implicit s => }`): a local `s` shadows this one,
    * where another name would make the two ambiguous.
    */
  protected implicit val s: DBSession = AutoSession
}

/** The base of a DAO spec on the shared test database whose examples clean up after themselves:
  * each rolls back (`new AutoRollbackDb { }`, which empties the tables before it opens its
  * transaction) or reads only the schema. The container and the migrations before the first
  * example (`SharedTestDb.init()`) and the DAO accessors and fixtures of [[TestDb]]; no truncation
  * before each example, and not `sequential`: a spec whose examples must not overlap says
  * `sequential` itself. A spec that reads committed data (a DAO method on `autoSession`) extends
  * [[DbSpec]] instead: a rolled-back transaction is invisible to it (testing practices §2.1). Each example is
  * a scope of [[LiveWikimedia.checked]], as [[DbSpec]]'s (its record is JVM-wide: for a spec whose examples
  * overlap, a caught refusal may fail another of them).
  */
abstract class RollbackDbSpec extends Specification with TestDb with BeforeAll with AroundEach {
  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def around[R: AsResult](r: => R): Result = LiveWikimedia.checked(AsResult(r))

  /** The session of the spec's own reads outside an example's transaction: the auto session, which each
    * DAO method once defaulted to (the explicit-sessions plan's `readers-no-default`; the maintainer's
    * decision of 2026-12-19). Named `session`, as `AutoRollbackDb`'s is: inside `new AutoRollbackDb { }`
    * the example's own transaction shadows this one.
    */
  protected implicit val session: DBSession = AutoSession
}
