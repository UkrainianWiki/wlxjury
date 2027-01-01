package testkit

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** A test guard's record of its refusals, by example scope: [[LiveWikimedia]]'s (testing practices §5.3) and the
  * nesting guard's ([[db.scalikejdbc.NestedBorrows]], §2.4a). An example's scope ([[checked]]) sees the refusals
  * recorded while it is open, and only those that may be its own, so that examples running at once in one JVM
  * (`-Dwlxjury.test.specs-in-flight`, §8.5) don't fail on each other's refusals or lose their own:
  *   - **on a thread inside a scope** (the example's own thread: `checked` marks it, a thread-local stack of its
  *     scopes): the refusal goes to that thread's scopes only, each of them while nested (an outer scope fails on a
  *     refusal in an inner one too, also when the inner one's failure was caught);
  *   - **on a thread outside any scope** (Play's dispatchers, a job's executor, a `Future`, an example's thread
  *     outside a scope): it can't be attributed, so it goes to every scope open at that moment, marked with its
  *     thread, and the failure says that a concurrent example may have caused it. Such a refusal is a real missing
  *     fake (or a nested borrow) of some example; at one spec at a time it is usually the example's own, but work an
  *     earlier example left running (a job, a `Future`) that is refused once the next example's scope is open fails
  *     that next example, as before;
  *   - **an expected refusal** (an example that provokes one on purpose, to test the guard or a page's error) is taken
  *     on the example's own thread inside [[expecting]], a scope whose refusals stay in it: no scope around it, and
  *     no other example's, sees them. One that the example's code provokes on another thread can't be taken so.
  *
  * Nothing is cleared: a scope sees what was recorded after it opened, never what came before, and its end forgets
  * nothing of another scope's. A refusal recorded while no scope is open is counted ([[recorded]]) and goes nowhere.
  * Each scope keeps the first `kept` refusals and counts the rest.
  */
final class RefusalRecord[R](kept: Int) {

  /** A scope's refusals: added from any thread until it is closed, and read once, as it closes, under the same lock,
    * so that the count and the refusals kept agree and nothing is added after the scope's last read.
    */
  private final class Scope(val expecting: Boolean) {
    private val first = Vector.newBuilder[RefusalRecord.Refusal[R]]
    private var count = 0L
    private var outsideCount = 0L
    private var closed = false

    def add(r: RefusalRecord.Refusal[R]): Unit = synchronized {
      if (!closed) {
        count += 1
        if (r.outside.nonEmpty) outsideCount += 1
        if (count <= kept) first += r
      }
    }

    def close(): RefusalRecord.Seen[R] = synchronized {
      closed = true
      RefusalRecord.Seen(first.result(), count, outsideCount)
    }
  }

  /** The [[checked]] scopes open now, on every thread: an unattributed refusal goes to each. */
  private val open = ConcurrentHashMap.newKeySet[Scope]()

  /** This thread's scopes, innermost first. */
  private val scopes = ThreadLocal.withInitial[List[Scope]](() => Nil)

  private val recordedCount = new AtomicLong

  /** The refusals recorded in this record since the JVM started, in a scope or not. */
  def recorded: Long = recordedCount.get

  /** Whether the current thread is inside a scope of this record. */
  def inScope: Boolean = scopes.get.nonEmpty

  /** Records `refusal`: in the current thread's scopes, as far as the innermost [[expecting]] one; on a thread outside
    * any scope, in every [[checked]] scope open now.
    */
  def record(refusal: R): Unit = {
    recordedCount.incrementAndGet()
    scopes.get match {
      case Nil =>
        val r = RefusalRecord.Refusal(refusal, Some(Thread.currentThread.getName))
        open.forEach(_.add(r))
      case own =>
        val r = RefusalRecord.Refusal(refusal, None)
        val (inner, fromExpecting) = own.span(!_.expecting)
        (inner ++ fromExpecting.take(1)).foreach(_.add(r))
    }
  }

  /** `body` in an example's scope on the current thread: its result, and the refusals the scope saw. */
  def checked[T](body: => T): (T, RefusalRecord.Seen[R]) = within(new Scope(expecting = false), body)

  /** `body` in a scope whose refusals stay in it (an example's expected ones): its result, and the refusals recorded
    * on the current thread in it.
    */
  def expecting[T](body: => T): (T, RefusalRecord.Seen[R]) = within(new Scope(expecting = true), body)

  private def within[T](scope: Scope, body: => T): (T, RefusalRecord.Seen[R]) = {
    val outer = scopes.get
    scopes.set(scope :: outer)
    if (!scope.expecting) open.add(scope)
    val result =
      try body
      finally {
        open.remove(scope)
        scopes.set(outer)
      }
    // after it left `open` and its thread: a refusal from a thread outside any scope that reaches it later is dropped,
    // the scope having ended
    (result, scope.close())
  }
}

object RefusalRecord {

  /** A refusal as a scope saw it: `outside`, the name of the thread it was recorded on when that was outside any
    * scope (then any example open at the time may have caused it).
    */
  final case class Refusal[R](what: R, outside: Option[String])

  /** The refusals a scope saw: the first ones, how many in all, and how many of those on a thread outside any scope. */
  final case class Seen[R](first: Seq[Refusal[R]], total: Long, outsideTotal: Long) {
    def isEmpty: Boolean = total == 0

    /** What a failure adds for the refusals recorded outside any scope: their threads, and that a concurrent example
      * may have caused them. Empty when every one was the scope's own.
      */
    def outsideNote: String = {
      val outside = first.flatMap(_.outside)
      if (outsideTotal == 0) ""
      else
        s"; $outsideTotal of them on a thread outside any example's scope (${outside.distinct.mkString(", ")}): " +
          "an example running at the same time may have caused them"
    }
  }
}
