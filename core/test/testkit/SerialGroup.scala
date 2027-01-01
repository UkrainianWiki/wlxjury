package testkit

/** A spec of the serial group (testing practices §2.7): one that must run alone in its fork, with no other spec of
  * the fork beside it, once specs run at once (the explicit-sessions plan's §7, `parallel-specs`). It locks rows or
  * tables, runs DDL, opens a second connection or a root one, starts threads, swaps the JVM's default pool, builds or
  * stops a Play app of its own, empties the tables inside an example or a fixture, or reads or writes the whole
  * server's state.
  *
  * The build sees the marker (`Test / testGrouping`, from the compile's analysis) and runs each fork's serial specs
  * first, one after another, before the fork's other specs. `testkit.SerialGroupSpec` keeps the list in step with the
  * code: a spec whose code reaches a facility only a serial spec may use fails without the marker, and a marked spec
  * that reaches none fails unless the guard lists it with what the scan can't see.
  *
  * A spec overrides [[serialReason]] with one line, a string literal: what it does that another spec must not see
  * (the guard reads it from the compiled class, without running the spec).
  */
trait SerialGroup {

  /** Why the spec runs alone in its fork, in one line. */
  protected def serialReason: String
}
