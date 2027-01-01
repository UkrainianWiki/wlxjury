package db.scalikejdbc

import play.api.Logger
import testkit.RefusalRecord

/** The nesting guard's refusals (the explicit-sessions plan's `nesting-guard`; testing practices §2.4a): the tests'
  * pool ([[HikariTestPool]]) refuses a borrow from a thread inside a session of the runner ([[OpenSessions]]), a
  * second connection where a request would hold two of the pool's (db practices §5.1, §5.2). Each refusal throws
  * [[Refused]] and is recorded: an example that caught one (an error page, a job's error, a `Try`) fails at its end
  * ([[checked]]), as [[testkit.LiveWikimedia]]'s refusals do.
  *
  * Parallel runs: the record is kept by example scope ([[RefusalRecord]]), as [[testkit.LiveWikimedia]]'s is: a
  * refusal on an example's own thread fails that example only; one on a thread outside any scope fails every example
  * open at the moment. An example that provokes one on purpose takes it in [[expecting]].
  *
  * Nothing is let through: ScalikeJDBC's read of a mapper's column names (`SQLSyntaxSupport.columns`, on a connection
  * of its own), the one borrow let through until 2026-12-23 (`warm-columns`), is done before any example
  * ([[MapperColumns.load]], from `SharedTestDb`), so a mapper missing from [[MapperColumns.Mappers]] fails the first
  * example that meets it inside a session.
  */
object NestedBorrows {

  private val logger = Logger("db.scalikejdbc.NestedBorrows")

  /** What a refusal says. */
  val Message: String =
    "a second connection borrowed inside a session of the runner (a transaction or read of TxRunner, or an " +
      "example's own transaction): pass the caller's session on instead (db practices §5.1, §5.2)"

  final class Refused extends IllegalStateException(Message)

  /** The refusals kept for a scope's failure: the first ones; the rest are counted. */
  val Kept = 100

  /** The refusals, by example scope ([[RefusalRecord]]). */
  private val byScope = new RefusalRecord[Refused](Kept)

  /** Records the refusal of a borrow from the current thread, to be thrown. */
  def refusal(): Refused = {
    val r = new Refused
    byScope.record(r)
    logger.error(Message, r)
    r
  }

  /** `body`, an example's scope: fails once `body` returns if a borrow was refused while it ran, on its own thread or
    * on one outside any scope ([[RefusalRecord]]), caught or not, so its code (or another thread's) caught the
    * refusal. The first refusal is the cause, with its stack.
    */
  def checked[T](body: => T): T = {
    val (result, seen) = byScope.checked(body)
    if (!seen.isEmpty)
      throw new IllegalStateException(
        s"${seen.total} nested borrows refused (caught or not${seen.outsideNote}): $Message", seen.first.head.what)
    result
  }

  /** `body`, whose refusals the example expects (provokes on purpose, on its own thread): its result, and the
    * refusals in it, in order (the first [[Kept]]), which no scope around it sees.
    */
  def expecting[T](body: => T): (T, Seq[Refused]) = {
    val (result, seen) = byScope.expecting(body)
    (result, seen.first.map(_.what))
  }
}
