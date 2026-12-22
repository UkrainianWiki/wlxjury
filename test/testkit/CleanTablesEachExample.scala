package testkit

import db.scalikejdbc.SharedTestDb
import org.specs2.data.AlwaysTag
import org.specs2.mutable.SpecificationLike
import org.specs2.specification.BeforeEach
import org.specs2.specification.core.{Fragments, SpecificationStructure}
import org.specs2.specification.create.FragmentsFactory

/** A spec whose examples still need empty tables before each: the cleanup (`SharedTestDb.truncateAll()`,
  * testing practices §2.1a) before each of its examples, where the others run beside the rows of the examples
  * before them (the cleanup runs once per JVM). For a spec whose point is the whole table (a root-wide view of
  * every row, a check that nothing at all was written) and so can't scope its assertions to its own rows; each
  * says why in [[cleanTablesReason]]. Such a spec runs one at a time (the serial group, the explicit-sessions
  * plan's §7): its cleanup deletes the rows of any example beside it.
  *
  * The cleanup runs once more after its last example (a step, run even when an example failed; not when none
  * started the database): such a spec writes what the whole table keys on (a root-wide job left running, a fixed
  * category title, an empty installation's first account), which the specs after it in the JVM don't expect.
  *
  * Its examples run one at a time (`sequential`, declared here, not left to the base).
  *
  * Mixed into [[DbSpec]] (after it: its `before` replaces the base's, the cleanup resetting what that one
  * does) or a spec through the Play app ([[AppDbSpec]]), whose `testDbApp` then runs on the emptied tables.
  */
trait CleanTablesEachExample extends SpecificationStructure with BeforeEach with FragmentsFactory {
  this: SpecificationLike =>

  // one example at a time, whatever the base says: a cleanup deletes the rows of an example beside it
  sequential

  /** Why the spec's examples need empty tables: the whole-table assertion or write that can't be scoped. */
  protected def cleanTablesReason: String

  override protected def before: Any = {
    require(cleanTablesReason.trim.nonEmpty, "a spec that cleans the tables before each example says why")
    SharedTestDb.init()
    SharedTestDb.truncateAll()
  }

  override def map(fs: => Fragments): Fragments =
    super.map(fs).append(
      Seq(fragmentFactory.step(if (SharedTestDb.isStarted) SharedTestDb.truncateAll()), fragmentFactory.markAs(AlwaysTag)))
}
