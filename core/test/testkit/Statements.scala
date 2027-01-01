package testkit

import scalikejdbc.GlobalSettings

import java.lang.{Boolean => JBoolean}
import scala.collection.mutable.ListBuffer

/** The statements a block runs on its own thread, for a spec that counts them (testing practices §2.6a): ScalikeJDBC
  * tells each completed statement to the JVM's one listener (`GlobalSettings.queryCompletionListener`), on the thread
  * that ran it, so a count of the block's own thread is the block's alone while other specs run beside it
  * (`-Dwlxjury.test.specs-in-flight`, §8.5). For work that stays on that thread: a service's or a DAO's call, a job
  * run inline; not a request to an app, whose actions run on its dispatchers' threads: a spec that counts a request's
  * statements sets the listener itself and is in the serial group (§2.7, its guard holds it).
  *
  * The listener is set once, ahead of the one it finds, and set again if a spec or an app replaced it (an app that
  * puts back the one it found when it stops); a statement is counted once however often it is in the chain.
  */
object Statements {

  /** A statement as ScalikeJDBC ran it, with its bound values. */
  final case class Statement(sql: String, params: Seq[Any]) {

    /** The statement and its values, `sql [v1, v2]`. */
    def shown: String = sql + " " + params.mkString("[", ", ", "]")
  }

  /** `f`'s result and the statements it completed on this thread, in their order; nested blocks each get theirs. */
  def onThread[T](f: => T): (T, Seq[Statement]) = {
    install()
    val seen = ListBuffer.empty[Statement]
    open.set(seen :: open.get)
    try {
      val result = f
      (result, seen.toList)
    } finally open.set(open.get.filterNot(_ eq seen))
  }

  /** This thread's open blocks, innermost first. */
  private val open = ThreadLocal.withInitial[List[ListBuffer[Statement]]](() => Nil)

  /** Whether this thread is inside one of ours already, telling the statement once. */
  private val telling = ThreadLocal.withInitial[JBoolean](() => false)

  /** Ours, ahead of the listener it found. */
  private final class Counting(next: GlobalSettings.QueryCompletionListener)
      extends ((String, collection.Seq[Any], Long) => Unit) {
    def apply(sql: String, params: collection.Seq[Any], millis: Long): Unit =
      if (telling.get) next(sql, params, millis)
      else {
        telling.set(true)
        try {
          val blocks = open.get
          if (blocks.nonEmpty) {
            val s = Statement(sql, params.toSeq)
            blocks.foreach(_ += s)
          }
          next(sql, params, millis)
        } finally telling.set(false)
      }
  }

  private def install(): Unit = synchronized {
    GlobalSettings.queryCompletionListener match {
      case _: Counting =>
      case other       => GlobalSettings.queryCompletionListener = new Counting(other)
    }
  }
}
