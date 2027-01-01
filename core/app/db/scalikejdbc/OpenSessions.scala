package db.scalikejdbc

/** Whether the current thread is inside a session of the runner ([[PoolTxRunner]]'s transactions, reads and
  * auto-commit sessions): the mark the tests' pool checks (`HikariTestPool` refuses a borrow from a marked
  * thread), so that a test fails where a request would hold two of the pool's connections (db practices §5.1,
  * §5.2; the explicit-sessions plan's `nesting-guard`). Production's pool doesn't read it.
  *
  * The mark is the thread's: work handed to another thread inside a session (a Future, an executor) is not
  * marked, and its borrow is not caught.
  *
  * Its cost in production is one `ThreadLocal.get` and an increment and decrement of the thread's own counter
  * per session, a few nanoseconds beside the session's own round trips to the database (a transaction's
  * `set autocommit`, its statements and its `COMMIT`, each tens of microseconds or more): not measurable, so it
  * runs unconditionally rather than behind a test flag that production would have to read anyway.
  */
object OpenSessions {

  // a counter, not a flag: production doesn't refuse a nested session, so an inner one must not clear the mark
  private val depth: ThreadLocal[Array[Int]] = ThreadLocal.withInitial(() => new Array[Int](1))

  /** Whether the current thread is inside a session of the runner. */
  def isOpen: Boolean = depth.get()(0) > 0

  /** `body` with the current thread marked as inside a session: a runner's session, borrowed before the call,
    * and the tests' own example transactions (`AutoRollbackDb`, `dbTest`).
    */
  def within[A](body: => A): A = {
    val d = depth.get()
    d(0) += 1
    try body
    finally d(0) -= 1
  }
}
