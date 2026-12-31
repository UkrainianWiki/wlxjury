package testkit

/** A specs2 spec, or a base of specs, whose examples run at once: it doesn't say `sequential`, and says why its
  * examples may overlap in [[parallelReason]], one line, a string literal (testing practices §2.7a;
  * `ExamplesAtOnceSpec` reads it from the compiled class). specs2 runs a spec's examples at once unless the spec or a
  * base says `sequential` (the build no longer passes Play's `sequential true` to every spec: the explicit-sessions
  * plan's `parallel-specs`, `play-sequential`). Today the bases say `sequential` and a spec outside them says it
  * itself, unless it is shown to share no mutable state between its examples (a pure spec of values).
  *
  * When a package's specs are converted (their fixtures the example's own, the explicit-sessions plan's §7), their
  * base drops `sequential` and gives this reason for its specs; a spec under it that still needs its examples one at a
  * time says `sequential` with a [[SequentialExamples.sequentialReason]].
  */
trait ExamplesAtOnce {

  /** Why the spec's examples may run at once, in one line. */
  protected def parallelReason: String
}

/** A spec that says `sequential` under a base whose examples run at once ([[ExamplesAtOnce]]): its examples depend on
  * each other's state in order, share a fixture that they change, or lock and wait on purpose. It says why in
  * [[sequentialReason]], one line, a string literal. A spec of the serial group ([[SerialGroup.serialReason]]) or one
  * that cleans the tables before each example ([[CleanTablesEachExample.cleanTablesReason]]) has its reason already.
  */
trait SequentialExamples {

  /** Why the spec's examples run one after another, in one line. */
  protected def sequentialReason: String
}
