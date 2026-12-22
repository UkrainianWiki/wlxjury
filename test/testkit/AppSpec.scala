package testkit

import db.scalikejdbc.PlayTestDb
import play.api.test.PlaySpecification

/** The base of a spec that uses Play's test helpers (`FakeRequest`, `status`, `contentAsString`, the
  * HTTP verbs): a view's render, a form, a controller on stubbed components; with `PlayTestDb`, a spec
  * through the Play app that needs no more of [[AppDbSpec]]. Its examples run one after another (`sequential`):
  * Play's sbt plugin gave every spec `sequential true` until the build dropped it (the explicit-sessions plan's
  * `parallel-specs`, `play-sequential`), and the bases now say it themselves until their packages are converted
  * (testing practices §2.7a).
  *
  * An abstract class rather than the `PlaySpecification` trait mixed into each spec: a trait's
  * members get forwarders in every class that mixes it in, and `PlaySpecification` brings specs2's
  * `SpecificationLike` and ten Play traits, so the compiler generated them in each of the 197
  * specs; through this class they are generated once (plan 2026-11-30-test-framework-evaluation.md
  * §3 H1, §5.1's base classes). specs2's own `mutable.Specification` is such a class already.
  */
abstract class AppSpec extends PlaySpecification {
  sequential
}

/** The base of a spec through a Play app on the shared test database: [[PlayTestDb]]'s
  * `testDbApp { implicit app => }` (the shared app; the tables cleaned once per JVM, testing practices §2.1a) and the DAO accessors of
  * `TestDb`. Its examples run one after another (`sequential`, said here as well as in [[AppSpec]], so that either
  * base's package can be converted first): they share the app and the database.
  */
abstract class AppDbSpec extends AppSpec with PlayTestDb {
  sequential
}
