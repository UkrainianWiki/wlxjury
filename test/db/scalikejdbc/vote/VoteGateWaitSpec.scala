package db.scalikejdbc
package vote

import com.typesafe.config.{Config, ConfigFactory}
import testkit.{AppDbSpec, SerialGroup}

import java.io.File

/** The vote gate's wait (`wlxjury.votes.gateWaitSeconds`, [[Round.VoteGateWait]]): 3 s in production's
  * conf/application.conf and when unset, refused at the start outside 1 to 10 s or when it is not a whole number of
  * seconds; the app's start sets the wait of the JVM's gate (the tests' config a short one, testing practices §7.2a).
  */
class VoteGateWaitSpec extends AppDbSpec with SerialGroup {
  override protected def serialReason: String =
    "builds apps that set the JVM's vote gate wait (Round.VoteGateWait)"

  private def hocon(text: String): Config = ConfigFactory.parseString(text)
  private val Key = Round.VoteGateWait.Key

  /** The cause chain of `e`, `e` first. */
  private def causes(e: Throwable): List[Throwable] = Iterator.iterate(e)(_.getCause).takeWhile(_ != null).toList

  "the vote gate's wait" should {

    "be 3 s when unset, and the seconds given from 1 to 10" in {
      (Round.VoteGateWait.from(ConfigFactory.empty()) === 3) and
        (Round.VoteGateWait.from(hocon(s"$Key = 1")) === 1) and
        (Round.VoteGateWait.from(hocon(s"$Key = 10")) === 10) and
        (Round.VoteGateWait.from(hocon(s"""$Key = "2"""")) === 2)
    }

    "refuse a wait out of its bounds and one that is not a whole number of seconds" in {
      // 0 would make the statement NOWAIT; more than 10 s would hold the votes' threads
      forall(Seq("0", "-1", "11", "3 seconds", "1.5", "\"three\"")) { v =>
        Round.VoteGateWait.from(hocon(s"$Key = $v")) must throwA[RuntimeException]
      }
    }

    "be 3 s in the application's own configuration" in {
      Round.VoteGateWait.from(
        ConfigFactory.parseFile(new File("conf/application.conf")).withOnlyPath("wlxjury.votes").resolve()) === 3
    }

    "be set by the app's start from its configuration, and an app with a wait out of bounds not start" in {
      val configured = Round.VoteGateWait.seconds
      try {
        val started = testDbApp(_ => Round.VoteGateWait.seconds)(Map(Key -> "2"))
        val refused =
          try { testDbApp(_ => ())(Map(Key -> "0")); None }
          catch { case e: Throwable => Some(e) }
        (started === 2) and
          (refused.exists(e => causes(e).exists(_.isInstanceOf[IllegalArgumentException])) must beTrue)
      } finally Round.VoteGateWait.install(configured)
    }
  }
}
