package controllers

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.ActorSystem

/** The `blocking-dispatcher` for a controller built by hand in a spec without an application (a vote action runs its
  * JDBC on it, as in production: conf/application.conf's dispatcher of that name). One actor system for the JVM's
  * specs, never terminated (a daemon thread pool).
  */
object TestBlocking {

  private lazy val system = ActorSystem("test-blocking", ConfigFactory.parseString(
    """pekko.daemonic = on
      |blocking-dispatcher {
      |  type = Dispatcher
      |  executor = "thread-pool-executor"
      |  thread-pool-executor.fixed-pool-size = 8
      |  throughput = 1
      |}""".stripMargin).withFallback(ConfigFactory.load()))

  lazy val ec: modules.BlockingExecutionContext = new modules.BlockingExecutionContext(system)
}
