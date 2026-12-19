package testkit

import ch.qos.logback.classic.{Level, Logger}
import org.slf4j.LoggerFactory
import org.specs2.mutable.Specification

import scala.util.Try

/** [[LogCapture]] itself: an inner capture never raises a logger an outer one lowered, levels come back also when the
  * block throws, and an event's line shows its exception's causes.
  */
class LogCaptureSpec extends Specification {
  sequential

  private val Name = "testkit.LogCaptureSpec"
  private def log: Logger = LoggerFactory.getLogger(Name).asInstanceOf[Logger]

  "a capture" should {
    "nest: an inner INFO capture inside an outer DEBUG one keeps the logger at DEBUG and only its INFO lines" in {
      val (inner, outer) = LogCapture.lines(Name) {
        val (_, inner) = LogCapture.lines(Name, Level.INFO) {
          log.debug("debug-line")
          log.info("info-line")
        }
        inner
      }
      (inner === Seq("info-line")) and (outer === Seq("debug-line", "info-line"))
    }

    "restore the logger's own level after the block, also when it throws" in {
      val before = log.getLevel
      val thrown = Try(LogCapture.lines(Name)(throw new IllegalStateException("boom")))
      (thrown.isFailure must beTrue) and (log.getLevel === before) and
        (LogCapture.lines(Name, Level.INFO)(log.getLevel)._1 === Level.INFO) and (log.getLevel === before)
    }
  }

  "withException" should {
    "show the messages of the exception's causes, as the log pattern does" in {
      val (_, events) = LogCapture.events(Name) {
        log.error("failed", new RuntimeException("outer", new IllegalArgumentException("inner-cause")))
      }
      events.map(LogCapture.withException) must contain(contain("outer") and contain("inner-cause"))
    }
  }
}
