package testkit

import db.scalikejdbc.PlayTestDb
import play.api.test.PlaySpecification

/** The base of a spec that uses Play's test helpers (`FakeRequest`, `status`, `contentAsString`, the
  * HTTP verbs): a view's render, a form, a controller on stubbed components; with `PlayTestDb`, a spec
  * through the Play app whose examples must not run one after another (else [[AppDbSpec]]).
  *
  * An abstract class rather than the `PlaySpecification` trait mixed into each spec: a trait's
  * members get forwarders in every class that mixes it in, and `PlaySpecification` brings specs2's
  * `SpecificationLike` and ten Play traits, so the compiler generated them in each of the 197
  * specs; through this class they are generated once (plan 2026-11-30-test-framework-evaluation.md
  * §3 H1, §5.1's base classes). specs2's own `mutable.Specification` is such a class already.
  */
abstract class AppSpec extends PlaySpecification

/** The base of a spec through a Play app on the shared test database: [[PlayTestDb]]'s
  * `testDbApp { implicit app => }` (the shared app; the tables cleaned once per JVM, testing practices §2.1a) and the DAO accessors of
  * `TestDb`. Its examples run one after another (`sequential`): they share the app and the database.
  * A spec that must not be sequential extends `AppSpec with PlayTestDb` instead.
  */
abstract class AppDbSpec extends AppSpec with PlayTestDb {
  sequential
}
