package db.scalikejdbc

import play.api.Logger

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import scala.jdk.CollectionConverters._

/** The nesting guard's refusals (the explicit-sessions plan's `nesting-guard`; testing practices §2.4a): the tests'
  * pool ([[HikariTestPool]]) refuses a borrow from a thread inside a session of the runner ([[OpenSessions]]), a
  * second connection where a request would hold two of the pool's (db practices §5.1, §5.2). Each refusal throws
  * [[Refused]] and is recorded: an example that caught one (an error page, a job's error, a `Try`) fails at its end
  * ([[checked]]), as [[testkit.LiveWikimedia]]'s refusals do.
  *
  * Parallel runs: the record is JVM-wide, as [[testkit.LiveWikimedia]]'s is; a refusal fails its own example where
  * it is thrown, and may fail an example running at once beside it where it is caught.
  */
object NestedBorrows {

  private val logger = Logger("db.scalikejdbc.NestedBorrows")

  /** What a refusal says. */
  val Message: String =
    "a second connection borrowed inside a session of the runner (a transaction or read of TxRunner, or an " +
      "example's own transaction): pass the caller's session on instead (db practices §5.1, §5.2)"

  final class Refused extends IllegalStateException(Message)

  /** The borrows allowed inside a session, each by a method on the borrowing thread's stack (`class.method`), with
    * its reason. An allowance only shrinks: a hit is fixed (the caller's session passed on), not listed, unless it is
    * the library's and not the code's.
    */
  val Allowed: Seq[(String, String)] = Seq(
    "scalikejdbc.SQLSyntaxSupportFeature$SQLSyntaxSupport.columns" ->
      ("ScalikeJDBC reads a DAO's column names from the table's metadata once per JVM, at its first query, on a " +
        "connection of its own (SQLSyntaxSupport.columns, cached), whichever session the query runs in; in " +
        "production too, once a table after a start. Not the code's session: which example meets it depends on " +
        "the specs' order")
  )

  private val allowedFrames: Set[String] = Allowed.map(_._1).toSet

  private val allowedCount = new AtomicLong

  /** Whether the current thread's stack holds a method of [[Allowed]] (counted in [[allowed]]). Walked only for a
    * borrow that would be refused.
    */
  def allowedHere: Boolean = {
    val yes =
      StackWalker.getInstance().walk(frames => frames.anyMatch(f => allowedFrames(f.getClassName + "." + f.getMethodName)))
    if (yes) allowedCount.incrementAndGet()
    yes
  }

  /** The borrows let through by [[Allowed]] in this JVM. */
  def allowed: Long = allowedCount.get

  /** The refusals kept for a scope's failure: the first ones; the rest are counted. */
  val Kept = 100

  private val refused = new ConcurrentLinkedQueue[Refused]
  private val refusedCount = new AtomicLong

  /** Records the refusal of a borrow from the current thread, to be thrown. */
  def refusal(): Refused = {
    val r = new Refused
    if (refusedCount.incrementAndGet() <= Kept) refused.add(r)
    logger.error(Message, r)
    r
  }

  /** The refusals since the last [[forget]], in order: the first [[Kept]]. */
  def refusals: Seq[Refused] = refused.asScala.toSeq

  /** Forgets the refusals: the start of a [[checked]] scope; and an example that expects its own. */
  def forget(): Unit = synchronized {
    refused.clear()
    refusedCount.set(0)
  }

  private var depth = 0

  /** `body`, an example's scope: the refusals forgotten when the outermost scope starts, and [[requireNoneRefused]]
    * once `body` returns.
    */
  def checked[T](body: => T): T = {
    synchronized {
      depth += 1
      if (depth == 1) forget()
    }
    try {
      val result = body
      requireNoneRefused()
      result
    } finally synchronized { depth -= 1 }
  }

  /** Fails if a borrow was refused since the last [[forget]], caught or not: at the end of a [[checked]] scope that
    * returned, so its code caught the refusal (or another thread's code did). The first refusal is the cause, with
    * its stack.
    */
  def requireNoneRefused(): Unit = {
    val all = refusals
    if (all.nonEmpty)
      throw new IllegalStateException(s"${refusedCount.get} nested borrows refused (caught or not): $Message", all.head)
  }
}
