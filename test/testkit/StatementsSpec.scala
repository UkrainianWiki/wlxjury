package testkit

import org.specs2.mutable.Specification
import scalikejdbc.GlobalSettings

import java.util.concurrent.{CountDownLatch, TimeUnit}

/** [[Statements]] itself: a block counts its own thread's statements, not another thread's beside it, nested blocks
  * each get theirs, and a statement is counted once when a listener another spec or an app set is ahead of ours or
  * has replaced it. The statements are told to the JVM's listener as ScalikeJDBC tells them, on the thread that ran
  * them.
  */
class StatementsSpec extends Specification with SerialGroup {
  sequential

  override protected def serialReason: String = "runs its statements on threads of its own"

  private def run(sql: String): Unit = GlobalSettings.queryCompletionListener(sql, Seq(1), 0L)

  "a block" should {

    "count its own thread's statements, not another's beside it: two blocks on two threads" in {
      val (opened, ran) = (new CountDownLatch(2), new CountDownLatch(2))
      def block(name: String): Seq[String] = Statements.onThread {
        opened.countDown()
        opened.await(10, TimeUnit.SECONDS)
        run(s"select $name")
        ran.countDown()
        ran.await(10, TimeUnit.SECONDS)
        run(s"update $name")
      }._2.map(_.shown)
      var first, second = Seq.empty[String]
      val a = new Thread(() => first = block("a"))
      val b = new Thread(() => second = block("b"))
      a.start(); b.start(); a.join(10000); b.join(10000)
      (first === Seq("select a [1]", "update a [1]")) and (second === Seq("select b [1]", "update b [1]"))
    }

    "count nested blocks' statements in each, and none outside a block" in {
      run("before")
      val (inner, outer) = Statements.onThread {
        run("outer")
        Statements.onThread(run("inner"))._2.map(_.sql)
      }
      run("after")
      (inner === Seq("inner")) and (outer.map(_.sql) === Seq("outer", "inner"))
    }

    "count a statement once with a listener set ahead of ours, and again after ours was replaced" in {
      Statements.onThread(())
      val ours = GlobalSettings.queryCompletionListener
      var told = 0
      // a spec's or an app's listener, ahead of the one it found (ours), which it calls
      GlobalSettings.queryCompletionListener = (sql, params, ms) => { told += 1; ours(sql, params, ms) }
      val ahead = try Statements.onThread(run("ahead"))._2.map(_.sql)
      finally GlobalSettings.queryCompletionListener = ours
      // an app's stop that puts back the listener it found before ours
      GlobalSettings.queryCompletionListener = (_, _, _) => ()
      val replaced = try Statements.onThread(run("replaced"))._2.map(_.sql)
      finally GlobalSettings.queryCompletionListener = ours
      (ahead === Seq("ahead")) and (told === 1) and (replaced === Seq("replaced"))
    }
  }
}
