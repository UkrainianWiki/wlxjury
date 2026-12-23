package db.scalikejdbc

import scalikejdbc.ConnectionPool
import testkit.{ScopedDbSpec, SpecGate}
import wlxjury.build.TestForks

/** The shared pool's size (testing practices §2.4): specs2's threads for the specs in flight in the JVM (2N, at least 4)
  * plus 4, never below 8, so above the examples at once at every N; and the pool
  * `SharedTestDb` registers at that size for the JVM's specs in flight.
  */
class SharedPoolSizeSpec extends ScopedDbSpec {

  "the shared pool" should {

    "be 8 one spec at a time and 2 in flight, then twice the specs in flight plus 4" in {
      Seq(1, 2, 3, 4, 5, 8, 12).map(SharedTestDb.poolSize) must_== Seq(8, 8, 10, 12, 14, 20, 28)
    }

    "leave a connection free beside the most examples at once, specs2's threads less the one spec running" in {
      // each example may hold one connection and ask for a second (a mapper's first read of its column names): with
      // the pool above the examples at once, one always gets it
      (1 to 16).filterNot(n => SharedTestDb.poolSize(n) > TestForks.specs2Threads(n) - 1) must beEmpty
    }

    "be registered at that size for this JVM's specs in flight" in {
      ConnectionPool.get() match {
        case p: HikariTestPool => p.hikari.getMaximumPoolSize must_== SharedTestDb.poolSize(SpecGate.specsInFlight)
        case other             => ko(s"the default pool is not the shared one: $other")
      }
    }
  }
}
