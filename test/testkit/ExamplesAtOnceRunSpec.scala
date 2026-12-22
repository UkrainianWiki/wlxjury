package testkit

import org.specs2.mutable.Specification

import java.util.concurrent.{CyclicBarrier, TimeUnit}

/** A spec that says neither `sequential` nor anything the build adds runs its examples at once: its two examples wait
  * for each other, so each passes only when specs2 runs them together. Play's sbt plugin gave every spec specs2's
  * `sequential true`, which the build drops (`Test / testOptions`; the explicit-sessions plan's `parallel-specs`,
  * `play-sequential`): with it back, the examples run one after another and the first one times out.
  */
class ExamplesAtOnceRunSpec extends Specification with ExamplesAtOnce with SerialGroup {

  override protected def parallelReason: String = "its two examples wait for each other: they pass only at once"

  override protected def serialReason: String = "its examples wait for each other at a barrier"

  private val both = new CyclicBarrier(2)

  private def meet(): Int = both.await(10, TimeUnit.SECONDS)

  "two examples of a spec that doesn't say sequential" should {
    "run at once: this one" in { meet() must be_>=(0) }
    "run at once: that one" in { meet() must be_>=(0) }
  }
}
