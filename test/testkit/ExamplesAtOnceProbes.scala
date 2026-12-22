package testkit

import org.specs2.mutable.Specification

/** Specs that [[ExamplesAtOnceSpec]]'s scan must flag, or must not, each a class of its own: compiled, never run (sbt
  * runs only top-level specs, and these are nested), for today's bases (sequential) and a converted one
  * ([[ExamplesAtOnceProbes.ConvertedBase]]).
  */
object ExamplesAtOnceProbes {

  class AtOnce extends Specification {
    "a" >> ok
  }

  class SaysSequential extends Specification {
    sequential
    "a" >> ok
  }

  /** A spec written as an `object`: specs2 runs those too. */
  object AtOnceObject extends Specification {
    "a" >> ok
  }

  object SequentialObject extends Specification {
    sequential
    "a" >> ok
  }

  /** `sequential` in a method of its own, which nothing calls: its examples run at once. */
  class SequentialOnlyInAMethod extends Specification {
    def never(): Unit = { val _ = sequential }
    "a" >> ok
  }

  abstract class SequentialBase extends Specification {
    sequential
  }

  class OnSequentialBase extends SequentialBase {
    "a" >> ok
  }

  class WithReason extends Specification with ExamplesAtOnce {
    override protected def parallelReason: String = "pure: its examples share nothing"
    "a" >> ok
  }

  class ReasonComputed extends Specification with ExamplesAtOnce {
    override protected def parallelReason: String = Seq("pure", "values").mkString(" ")
    "a" >> ok
  }

  class ReasonOnTwoLines extends Specification with ExamplesAtOnce {
    override protected def parallelReason: String = "pure\nvalues"
    "a" >> ok
  }

  class ReasonEmpty extends Specification with ExamplesAtOnce {
    override protected def parallelReason: String = " "
    "a" >> ok
  }

  trait PureValues extends ExamplesAtOnce {
    override protected def parallelReason: String = "pure: its examples share nothing"
  }

  class ReasonFromTrait extends Specification with PureValues {
    "a" >> ok
  }

  /** A base converted to examples at once: no `sequential`, a reason for its specs. */
  abstract class ConvertedBase extends Specification with ExamplesAtOnce {
    override protected def parallelReason: String = "each example's rows are its own"
  }

  class OnConvertedBase extends ConvertedBase {
    "a" >> ok
  }

  class KeepsSequentialNoReason extends ConvertedBase {
    sequential
    "a" >> ok
  }

  class KeepsSequentialWithReason extends ConvertedBase with SequentialExamples {
    sequential
    override protected def sequentialReason: String = "its examples change one shared fixture in order"
    "a" >> ok
  }

  class KeepsSequentialAsSerial extends ConvertedBase with SerialGroup {
    sequential
    override protected def serialReason: String = "waits for a lock as root"
    "a" >> ok
  }

  class KeepsSequentialComputed extends ConvertedBase with SequentialExamples {
    sequential
    override protected def sequentialReason: String = Seq("in", "order").mkString(" ")
    "a" >> ok
  }
}
