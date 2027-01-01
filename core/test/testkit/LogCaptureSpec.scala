package testkit

import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.classic.{Level, Logger, LoggerContext}
import org.slf4j.LoggerFactory
import org.specs2.execute.{Typecheck, TypecheckError}
import org.specs2.mutable.Specification

import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.util.Try

/** [[LogCapture]] itself: whose lines each capture keeps (two captures on threads of their own, each with its own ids'
  * lines; a line without an id; the thread's own lines; every thread's), the levels of overlapping captures, the
  * statement lines on every thread's capture only, the ids a line names ([[LogIds]]), a capture kept through a reset
  * of logback, and an event's exception.
  */
class LogCaptureSpec extends Specification with SerialGroup {
  sequential

  override protected def serialReason: String = "runs its captures on threads of its own and resets logback"

  private val Name = "testkit.LogCaptureSpec"
  private def log: Logger = LoggerFactory.getLogger(Name).asInstanceOf[Logger]

  /** `f` on a thread of its own, waited for. */
  private def onAnother(f: => Unit): Unit = {
    val t = new Thread(() => f, "log-capture-spec")
    t.start()
    t.join(10000)
  }

  private def waitFor(latch: CountDownLatch): Unit = { latch.await(10, TimeUnit.SECONDS); () }

  "a capture by ids" should {

    "keep the lines that name its own ids from any thread, not another capture's: two captures on two threads" in {
      val (opened, logged) = (new CountDownLatch(2), new CountDownLatch(1))
      def capture(contest: Long, account: Long): Seq[String] =
        LogCapture.ids(contests = Seq(contest), accounts = Seq(account)).lines(Name) {
          opened.countDown()
          waitFor(logged)
        }._2
      var first, second = Seq.empty[String]
      val a = new Thread(() => first = capture(11, 21))
      val b = new Thread(() => second = capture(12, 22))
      a.start(); b.start()
      waitFor(opened)
      // a third thread, as an app's dispatcher: each line names one capture's ids, or neither's
      onAnother {
        log.info("event contestId=11 accountId=99")
        log.info("event contestId=12 accountId=99")
        log.info("event accountId=21")
        log.info("event byAccountId=22")
        log.info("event contestId=13 accountId=23")
      }
      logged.countDown()
      a.join(10000); b.join(10000)
      (first === Seq("event contestId=11 accountId=99", "event accountId=21")) and
        (second === Seq("event contestId=12 accountId=99", "event byAccountId=22"))
    }

    "keep its own thread's lines with no id, and drop another thread's that name none of its ids" in {
      val (_, lines) = LogCapture.ids(rounds = Seq(31)).lines(Name) {
        log.info("own line, no id")
        onAnother(log.info("another thread's line, no id"))
        onAnother(log.info("another thread's line roundId=31"))
        onAnother(log.info("another thread's line roundId=32 contestId=31 accountId=31"))
      }
      lines === Seq("own line, no id", "another thread's line roundId=31")
    }

    "refuse no ids" in {
      LogCapture.ids() must throwA[IllegalArgumentException]
    }
  }

  "the thread's own capture" should {
    "keep only its own thread's lines, whatever ids they name" in {
      val (_, lines) = LogCapture.onThread.lines(Name) {
        log.info("own contestId=41")
        onAnother(log.info("another's contestId=41"))
        log.info("own again")
      }
      lines === Seq("own contestId=41", "own again")
    }
  }

  "a capture of every thread" should {
    "keep every thread's lines" in {
      val (_, lines) = LogCapture.everyThread.lines(Name) {
        log.info("own")
        onAnother(log.info("another's"))
      }
      lines === Seq("own", "another's")
    }
  }

  "a capture by values" should {
    "give every thread's lines that name one of the values, an exception's text too, and no other line" in {
      val (_, lines) = LogCapture.byValues.lines(Name) {
        log.info("own names value-a-1")
        onAnother(log.warn("another's names value-b-2"))
        onAnother(log.info("another's names neither, accountId=5"))
        onAnother(log.error("failed", new RuntimeException("cause value-a-1")))
      }
      (lines.naming("value-a-1", "value-b-2") must beLike { case Seq(own, another, failed) =>
        (own === "INFO own names value-a-1") and (another === "WARN another's names value-b-2") and
          (failed must startWith("ERROR failed java.lang.RuntimeException: cause value-a-1"))
      }) and (lines.naming("value-c-3") must beEmpty)
    }

    "refuse no values, or an empty one" in {
      val (_, lines) = LogCapture.byValues.lines(Name)(log.info("a line"))
      (lines.naming() must throwA[IllegalArgumentException]) and (lines.naming("") must throwA[IllegalArgumentException])
    }

    "refuse a value too short to be the example's own, and take one of the shortest length" in {
      val (_, lines) = LogCapture.byValues.lines(Name)(log.info("a line names value-8 and @ and Same"))
      (lines.naming("@") must throwA[IllegalArgumentException]) and
        (lines.naming("Same") must throwA[IllegalArgumentException]) and
        (lines.naming("value-8", "  value-8  ") must throwA[IllegalArgumentException]) and
        (lines.naming("s value-8") === Seq("INFO a line names value-8 and @ and Same"))
    }
  }

  "the levels of captures" should {

    "nest: an inner INFO capture inside an outer DEBUG one gets its INFO lines, the outer one every line" in {
      val (inner, outer) = LogCapture.onThread.lines(Name) {
        val (_, inner) = LogCapture.onThread.lines(Name, Level.INFO) {
          log.debug("debug-line")
          log.info("info-line")
        }
        inner
      }
      (inner === Seq("info-line")) and (outer === Seq("debug-line", "info-line"))
    }

    "pass DEBUG while any capture of the logger at DEBUG is open, by its own level after the last ends, never set" in {
      val before = log.getLevel
      val (opened, firstEnded) = (new CountDownLatch(2), new CountDownLatch(1))
      var duringSecond: (Boolean, Seq[String]) = (false, Nil)
      val first = new Thread(() => { LogCapture.onThread.lines(Name) { opened.countDown(); waitFor(opened) }; () })
      val second = new Thread(() =>
        duringSecond = LogCapture.onThread.lines(Name) {
          opened.countDown()
          waitFor(firstEnded)
          // the first capture, opened before this one, has ended: this one still lowers the logger
          val enabled = log.isDebugEnabled
          if (log.isDebugEnabled) log.debug("guarded-debug")
          enabled
        })
      first.start(); second.start()
      first.join(10000)
      firstEnded.countDown()
      second.join(10000)
      (duringSecond === (true -> Seq("guarded-debug"))) and (log.isDebugEnabled must beFalse) and
        (log.getLevel === before)
    }

    "leave the logger's level as it was when the block throws" in {
      val before = log.getLevel
      val thrown = Try(LogCapture.onThread.lines(Name)(throw new IllegalStateException("boom")))
      (thrown.isFailure must beTrue) and (log.getLevel === before) and (log.isDebugEnabled must beFalse)
    }

    "take on all() what the loggers' own levels pass, and the debug loggers' DEBUG lines" in {
      val other = LoggerFactory.getLogger("testkit.LogCaptureSpecOther")
      val (_, events) = LogCapture.onThread.all(Name) {
        log.debug("debug-named")
        LoggerFactory.getLogger(s"$Name.below").debug("debug-below")
        other.debug("debug-other")
        other.warn("warn-other")
      }
      events.map(_.getFormattedMessage) === Seq("debug-named", "debug-below", "warn-other")
    }
  }

  "a reset of logback (a Play app's start)" should {
    "leave an open capture its lines, and the levels as the configuration gives them" in {
      val ctx = LoggerFactory.getILoggerFactory.asInstanceOf[LoggerContext]
      val coi = ctx.getLogger("coi").getLevel
      val (_, lines) = LogCapture.onThread.lines(Name) {
        log.debug("before")
        ctx.synchronized {
          ctx.reset()
          val joran = new JoranConfigurator
          joran.setContext(ctx)
          joran.doConfigure(getClass.getClassLoader.getResource("logback-test.xml"))
        }
        log.debug("after")
      }
      (lines === Seq("before", "after")) and (ctx.getLogger("coi").getLevel === coi) and
        (log.isDebugEnabled must beFalse)
    }
  }

  "ScalikeJDBC's statement lines" should {
    "be taken by every thread's capture only, since sql sets the JVM's settings" in {
      (Typecheck.typecheck("LogCapture.everyThread.sql(1)").isSuccess must beTrue) and
        (Typecheck.typecheck("LogCapture.onThread.sql(1)").result must beLike { case TypecheckError(m) =>
          m must contain("sql")
        }) and
        (Typecheck.typecheck("LogCapture.ids(accounts = Seq(1L)).sql(1)").result must beLike { case TypecheckError(m) =>
          m must contain("sql")
        })
    }
  }

  "the ids a line names" should {
    import LogIds.{Account, Contest, Round, Token}

    "be its fields' ids by their keys' kind, lists too" in {
      LogIds.fields("authorization_denied ref=ab12 accountId=5 currentContestId=6 targetContestId=none " +
        "roundId=7 byRoundId=8 byAccountId=9 jurorId=10,11 by=12 contest=13 round=14 tokenId=15") ===
        Seq(Account -> 5L, Contest -> 6L, Round -> 7L, Round -> 8L, Account -> 9L, Account -> 10L, Account -> 11L,
          Account -> 12L, Contest -> 13L, Round -> 14L, Token -> 15L)
    }

    "never match a number of another kind or one outside an id's field" in {
      val ids = LogIds(contests = Set(12), rounds = Set.empty, accounts = Set.empty)
      (ids.named("event contestId=12") must beTrue) and (ids.named("contestId=12") must beTrue) and
        (ids.named("event (contestId=12)") must beTrue) and
        (ids.named("event roundId=12 accountId=12") must beFalse) and
        (ids.named("event contestId=123 contestId=112") must beFalse) and
        (ids.named("""event path="/contest/12/rounds" count=12 jobId=12 pageId=12""") must beFalse) and
        (ids.named("event contestId=12.5 contestId=12a contestId=12:3") must beFalse) and
        (ids.named("event files=12:12:jury,12:13:jury from=12 to=12") must beFalse) and
        (ids.named("api_token_refused reason=revoked tokenId=12") must beFalse) and
        (LogIds(Set.empty, Set.empty, Set.empty, tokens = Set(12)).named("api_token_refused tokenId=12") must beTrue)
    }
  }

  "withException" should {
    "show the messages of the exception's causes, as the log pattern does" in {
      val (_, events) = LogCapture.onThread.events(Name) {
        log.error("failed", new RuntimeException("outer", new IllegalArgumentException("inner-cause")))
      }
      events.map(LogCapture.withException) must contain(contain("outer") and contain("inner-cause"))
    }
  }
}
