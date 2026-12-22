package db.scalikejdbc

import scalikejdbc.ConnectionPool
import testkit.{DbSpec, SpecGate}

/** The shared pool's size (testing practices §2.4): the specs in flight in the JVM plus 4, never below 8, and the pool
  * `SharedTestDb` registers at that size for the JVM's specs in flight.
  */
class SharedPoolSizeSpec extends DbSpec {

  "the shared pool" should {

    "be 8 one spec at a time and up to 4 in flight, then the specs in flight plus 4" in {
      Seq(1, 2, 4, 5, 8, 12).map(SharedTestDb.poolSize) must_== Seq(8, 8, 8, 9, 12, 16)
    }

    "be registered at that size for this JVM's specs in flight" in {
      ConnectionPool.get() match {
        case p: HikariTestPool => p.hikari.getMaximumPoolSize must_== SharedTestDb.poolSize(SpecGate.specsInFlight)
        case other             => ko(s"the default pool is not the shared one: $other")
      }
    }
  }
}
