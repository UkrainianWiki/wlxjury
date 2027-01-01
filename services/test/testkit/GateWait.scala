package testkit

import com.typesafe.config.ConfigFactory
import db.scalikejdbc.Round

import java.io.File

/** The vote gate's wait of the JVM ([[Round.VoteGateWait]]) for a spec of the serial group: the tests' config sets
  * 1 s, so that the examples that wait the gate out take a second (testing practices §7.2a); an example whose vote
  * waits at the gate for a holder it then releases, and must not time out there, runs at production's wait or longer.
  */
object GateWait {

  /** Production's wait: conf/application.conf's `wlxjury.votes.gateWaitSeconds`. */
  lazy val ProductionSeconds: Int =
    Round.VoteGateWait.from(
      ConfigFactory.parseFile(new File("conf/application.conf")).withOnlyPath("wlxjury.votes").resolve())

  /** `body` with the JVM's gate waiting `seconds`, then the wait it had again. Only alone in the JVM (a spec of the
    * serial group, testing practices §2.7): the value is the JVM's, and a spec beside it would vote at it.
    */
  def withGateWait[A](seconds: Int)(body: => A): A = {
    require(SpecGate.jvm.heldShared == 0,
      "the vote gate's wait is the JVM's: set it only in a spec of the serial group (testing practices §2.7)")
    val configured = Round.VoteGateWait.seconds
    Round.VoteGateWait.install(seconds)
    try body
    finally Round.VoteGateWait.install(configured)
  }
}
