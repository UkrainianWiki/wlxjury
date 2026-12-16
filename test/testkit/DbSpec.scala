package testkit

import db.scalikejdbc.{SharedTestDb, TestDb}
import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAll, BeforeEach}

/** The base of a spec on the shared test database without a Play app, through services or
  * `autoSession`: the container and the migrations before the first example
  * (`SharedTestDb.init()`), every table truncated before each example
  * (`SharedTestDb.truncateAll()`, testing practices §2.1), the examples one after another
  * (`sequential`), and the DAO accessors and fixtures of [[TestDb]].
  *
  * A spec that needs more before each example overrides `before` and calls `super.before`; one
  * whose examples roll back instead (`new AutoRollbackDb { }`) extends [[RollbackDbSpec]]. An
  * abstract class, so that the traits' forwarders are generated once, not in each spec (plan
  * 2026-11-30-test-framework-evaluation.md §5.1's base classes).
  */
abstract class DbSpec extends Specification with TestDb with BeforeAll with BeforeEach {
  sequential

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()
}

/** The base of a DAO spec on the shared test database whose examples clean up after themselves:
  * each rolls back (`new AutoRollbackDb { }`, which empties the tables before it opens its
  * transaction) or reads only the schema. The container and the migrations before the first
  * example (`SharedTestDb.init()`) and the DAO accessors and fixtures of [[TestDb]]; no truncation
  * before each example, and not `sequential`: a spec whose examples must not overlap says
  * `sequential` itself. A spec that reads committed data (a DAO method on `autoSession`) extends
  * [[DbSpec]] instead: a rolled-back transaction is invisible to it (testing practices §2.1).
  */
abstract class RollbackDbSpec extends Specification with TestDb with BeforeAll {
  override def beforeAll(): Unit = SharedTestDb.init()
}
