package testkit

import wlxjury.build.TestForks

import java.util.concurrent.Semaphore
import java.util.concurrent.locks.ReentrantReadWriteLock

/** The specs in flight in a test JVM and the serial group's gate (testing practices §2.7, §8.5): at most [[inFlight]]
  * specs run at once, and a spec of the serial group ([[SerialGroup]]) runs alone, every other spec beside it held
  * back.
  *
  * Two parts, taken in this order and given back in the reverse:
  *  - '''a slot''', one of [[inFlight]] (a fair semaphore): the bound on the specs in flight. sbt's forked runner
  *    (`sbt.ForkMain`) runs a JVM's specs on a pool of `Runtime.availableProcessors` threads once
  *    `Test / testForkedParallel` is on; the slots bound that without changing what the JVM reports as its
  *    processors (which also sizes its GC, JIT and ForkJoin threads, Play's and Pekko's dispatchers and specs2's
  *    pools). So the bound is at most the cores' number; the build caps the setting there;
  *  - '''the gate''', a fair read-write lock: a serial spec takes it exclusively for its whole run, every other spec
  *    shared. Fair, so a serial spec waiting for the specs in flight to end holds back those that come after it (no
  *    starving it), and they go in when it is done; it holds the serial specs alone in whatever order they come.
  *
  * A spec takes them on the runner's thread, around its whole run ([[GatedFramework]]'s task), never on a thread of
  * specs2's executor: a spec waiting here holds none of the threads the specs in flight run their examples on, so
  * it starves no other, whatever specs2's pool's size. A spec that holds the gate never waits for a slot (it took
  * its slot first), so the two can't wait on each other.
  *
  * At the default (one spec in flight; sbt's runner then has one thread) neither is ever contended.
  */
final class SpecGate(val inFlight: Int) {
  require(inFlight >= 1, s"at least one spec in flight, not $inFlight")

  private val slots = new Semaphore(inFlight, true)
  private val lock = new ReentrantReadWriteLock(true)

  /** Runs `body`, a spec's whole run, in a slot and through the gate: alone if `serial`, else beside the others. */
  def run[A](serial: Boolean)(body: => A): A = {
    slots.acquire()
    try {
      val held = if (serial) lock.writeLock() else lock.readLock()
      held.lock()
      try body
      finally held.unlock()
    } finally slots.release()
  }

  /** The specs waiting for a slot or the gate, about: for the tests and a stall's report. */
  def waiting: Int = slots.getQueueLength + lock.getQueueLength

  /** Whether a serial spec holds the gate. */
  def heldAlone: Boolean = lock.isWriteLocked

  /** The specs in flight beside one another (holding the gate shared). */
  def heldShared: Int = lock.getReadLockCount
}

object SpecGate {

  /** The JVM's gate, sized by `-Dwlxjury.test.specs-in-flight=N` (the build passes it to the forks, capped at the
    * cores' number; [[TestForks.specsInFlight]]): 1 by default.
    */
  lazy val jvm: SpecGate = new SpecGate(specsInFlight)

  /** The specs in flight in this JVM, by the property the build passes to the forks: 1 without it (the build passes
    * the run's number above 1, its default included, [[TestForks.defaultSpecsInFlight]]).
    */
  lazy val specsInFlight: Int =
    TestForks.specsInFlight(sys.props.get(TestForks.SpecsInFlightProperty), unset = 1).fold(
      m => throw new IllegalArgumentException(m), identity)
}
