package testkit

import com.typesafe.config.ConfigFactory
import modules.{BlockingExecutionContext, VoteExecutionContext}
import org.apache.pekko.actor.ActorSystem

/** The `blocking-dispatcher` and the `vote-dispatcher` for a controller built by hand in a spec without an application
  * (a vote action runs its JDBC on the latter, as in production: conf/application.conf's dispatchers of those names).
  * One actor system for the JVM's specs, never terminated (daemon threads).
  */
object TestBlocking {

  private lazy val system = ActorSystem("test-blocking",
    ConfigFactory.parseString(
      """pekko.daemonic = on
      |blocking-dispatcher {
      |  type = Dispatcher
      |  executor = "thread-pool-executor"
      |  thread-pool-executor.fixed-pool-size = 8
      |  throughput = 1
      |}
      |vote-dispatcher {
      |  type = Dispatcher
      |  executor = "thread-pool-executor"
      |  thread-pool-executor.fixed-pool-size = 4
      |  throughput = 1
      |}""".stripMargin).withFallback(ConfigFactory.load()))

  lazy val ec: BlockingExecutionContext = new BlockingExecutionContext(system)

  lazy val votes: VoteExecutionContext = new VoteExecutionContext(system)
}
