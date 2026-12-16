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
  * that rolls back instead (`new AutoRollbackDb { }`), or that must not truncate, extends
  * `Specification` with what it needs. An abstract class, so that the traits' forwarders are
  * generated once, not in each spec (plan 2026-11-30-test-framework-evaluation.md §5.1's base
  * classes).
  */
abstract class DbSpec extends Specification with TestDb with BeforeAll with BeforeEach {
  sequential

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()
}
