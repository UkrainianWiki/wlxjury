package testkit

import org.specs2.mutable.Specification
import testkit.RefusalRecord.{Refusal, Seen}

import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, Promise}
import scala.util.Try

/** The refusal record by example scope ([[RefusalRecord]]), as [[LiveWikimedia]] and the nesting guard keep it
  * (testing practices §2.4a, §5.3): a refusal on a scope's own thread reaches that scope only (and those it is nested
  * in), one on a thread outside any scope reaches every scope open then, an expected one stays in its own scope, and
  * nothing is cleared. Each example has a record of its own, never the JVM-wide ones.
  */
class RefusalRecordSpec extends Specification with SerialGroup {
  sequential

  override protected def serialReason: String = "runs the record's scopes on threads of its own, with latches"

  /** Runs `body` on a thread of its own, named `name`; its result, once it ends. */
  private def onThread[T](name: String)(body: => T): () => T = {
    val result = Promise[T]()
    val thread = new Thread(() => result.complete(Try(body)), name)
    thread.start()
    () => Await.result(result.future, 10.seconds)
  }

  private def await(latch: CountDownLatch): Unit =
    if (!latch.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("a latch of the example timed out")

  private def own(what: String*): Seen[String] = Seen(what.map(Refusal(_, None)), what.size.toLong, 0L)

  "a refusal record" should {

    "fail each scope only on the refusals of its own thread, while both are open" in {
      val record = new RefusalRecord[String](10)
      val bothOpen = new CountDownLatch(2)
      val bothRecorded = new CountDownLatch(2)
      def example(what: String) = record.checked {
        bothOpen.countDown()
        await(bothOpen)
        record.record(what)
        bothRecorded.countDown()
        await(bothRecorded)
      }._2
      val a = onThread("example-a")(example("a"))
      val b = onThread("example-b")(example("b"))
      (a() === own("a")) and (b() === own("b"))
    }

    "fail every scope open on a refusal recorded on a thread outside any scope, naming that thread" in {
      val record = new RefusalRecord[String](10)
      val bothOpen = new CountDownLatch(2)
      val recorded = new CountDownLatch(1)
      def example() = record.checked {
        bothOpen.countDown()
        await(recorded)
      }._2
      val a = onThread("example-a")(example())
      val b = onThread("example-b")(example())
      await(bothOpen)
      // this example's thread is in no scope of the record
      onThread("dispatcher-1")(record.record("x"))()
      recorded.countDown()
      val outside = Seen(Seq(Refusal("x", Some("dispatcher-1"))), 1L, 1L)
      (a() === outside) and (b() === outside) and
        (outside.outsideNote must contain("(dispatcher-1): an example running at the same time may have caused them"))
    }

    "clear nothing: a scope keeps its refusals when another opens, and sees none from before it opened" in {
      val record = new RefusalRecord[String](10)
      // before any scope: counted, and seen by none
      record.record("before")
      val aRecorded = new CountDownLatch(1)
      val bOpened = new CountDownLatch(1)
      val a = onThread("example-a")(record.checked {
        record.record("a")
        aRecorded.countDown()
        await(bOpened)
      }._2)
      await(aRecorded)
      val b = onThread("example-b")(record.checked(bOpened.countDown())._2)
      (b() === own()) and (a() === own("a")) and (record.recorded === 2L)
    }

    "fail the scopes a refusal's scope is nested in on its thread, also when the inner one's failure was caught" in {
      val record = new RefusalRecord[String](10)
      val (inner, outer) = record.checked {
        val (_, inner) = record.checked(record.record("nested"))
        inner
      }
      (inner === own("nested")) and (outer === own("nested"))
    }

    "keep an expected refusal in its own scope, out of the scope around it" in {
      val record = new RefusalRecord[String](10)
      val ((nested, expected), outer) = record.checked {
        val ((_, nested), expected) = record.expecting {
          // a scope nested in the expected one: it sees the refusal too
          record.checked(record.record("expected"))
        }
        record.record("after")
        (nested, expected)
      }
      (nested === own("expected")) and (expected === own("expected")) and (outer === own("after"))
    }

    "not take a refusal of a thread outside any scope as expected" in {
      val record = new RefusalRecord[String](10)
      val (expected, outer) = record.checked {
        record.expecting(onThread("dispatcher-1")(record.record("x"))())._2
      }
      (expected === own()) and (outer === Seen(Seq(Refusal("x", Some("dispatcher-1"))), 1L, 1L))
    }

    "keep a scope's first refusals and count the rest" in {
      val record = new RefusalRecord[String](2)
      record.checked(Seq("1", "2", "3").foreach(record.record))._2 === Seen(own("1", "2").first, 3L, 0L)
    }

    "count every refusal outside any scope in its note, also past the ones it keeps" in {
      val record = new RefusalRecord[String](1)
      val seen = record.checked(onThread("dispatcher-1")(Seq("x", "y", "z").foreach(record.record))())._2
      (seen.first must haveSize(1)) and (seen.outsideNote must startWith("; 3 of them on a thread outside"))
    }

    "leave the thread outside any scope once a scope's body has thrown" in {
      val record = new RefusalRecord[String](10)
      val thrown = Try(record.checked(throw new IllegalStateException("the body's")))
      (thrown.isFailure must beTrue) and (record.inScope must beFalse)
    }
  }
}
