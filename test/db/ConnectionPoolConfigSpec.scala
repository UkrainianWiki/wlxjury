package db

import _root_.scalikejdbc.{ConnectionPool, GlobalSettings, LoggingSQLAndTimeSettings}
import com.typesafe.config.{ConfigFactory, ConfigResolveOptions}
import com.zaxxer.hikari.HikariDataSource
import db.scalikejdbc.{HikariTestPool, SharedDbApp, SharedTestDb}
import org.specs2.mutable.Specification
import play.api.db.DBApi
import play.api.inject.guice.GuiceApplicationBuilder
import testkit.{SerialGroup, SpecGate}

import java.io.File
import javax.sql.DataSource
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

/** The production config (conf/application.conf) gives ScalikeJDBC one pool: Play's
  * HikariCP pool with the configured size. The old BoneCP-style keys were silently
  * ignored, and scalikejdbc.PlayModule and then scalikejdbc.PlayFixtureModule started
  * PlayInitializer, which registered a commons-dbcp2 pool of 8 connections as "default"
  * too: whichever module started last won. commons-dbcp2 has since left the build; the
  * tests' own pool (SharedTestDb, without a Play app) is HikariCP too, db.scalikejdbc.HikariTestPool.
  */
class ConnectionPoolConfigSpec extends Specification with SerialGroup {
  override protected def serialReason: String =
    "swaps the JVM's default pool and builds and stops a Play app of its own"

  // the examples change ScalikeJDBC's global default pool
  sequential

  private val prod = ConfigFactory
    .parseFile(new File("conf/application.conf"))
    .withFallback(ConfigFactory.defaultReference())
    .resolve(ConfigResolveOptions.defaults().setAllowUnresolved(true))

  "conf/application.conf" should {

    "not enable the modules that start ScalikeJDBC's own pool (PlayInitializer)" in {
      val modules = prod.getStringList("play.modules.enabled").asScala
      (modules must contain("scalikejdbc.PlayDBApiAdapterModule")) and
        (modules must not(contain("scalikejdbc.PlayModule"))) and
        (modules must not(contain("scalikejdbc.PlayFixtureModule")))
    }

    "give Play's HikariCP pool, ScalikeJDBC's default pool, the configured size" in {
      SharedTestDb.init()
      val hikari = prod.getConfig("db.default.hikaricp")
      val app = new GuiceApplicationBuilder()
        .configure(Map[String, Any](
          "db.default.driver" -> SharedTestDb.driverClassName,
          "db.default.username" -> SharedTestDb.username,
          "db.default.password" -> SharedTestDb.password,
          "db.default.url" -> SharedTestDb.jdbcUrl,
          "play.modules.enabled" -> prod.getStringList("play.modules.enabled").asScala.toSeq
        ) ++ hikari.entrySet().asScala.map(e => s"db.default.hikaricp.${e.getKey}" -> e.getValue.unwrapped()))
        .build()
      try {
        // the pool ScalikeJDBC code uses (DB.readOnly, autoSession, ...), right after the
        // start: Play's HikariCP pool itself, as PlayDBApiAdapterModule registers it
        val default = ConnectionPool.get().dataSource
        val play = app.injector.instanceOf[DBApi].database("default").dataSource
        (default must beTheSameAs(play)) and (default must beLike {
          case ds: HikariDataSource =>
            (ds.getMaximumPoolSize must_== 30) and (ds.getMinimumIdle must_== 10) and
              (ds.getConnectionTimeout must_== 30000L)
        })
      } finally {
        Await.result(app.stop(), 30.seconds)
        SharedTestDb.reregisterDefault()
      }
    }
  }

  "the tests' own pool (SharedTestDb)" should {

    "be HikariCP, as production's, kept while it is the default, and closed when registered again" in {
      SharedTestDb.init()
      SharedTestDb.reregisterDefault()
      val first = ConnectionPool.get()
      // still the default: not registered again (each registration sleeps 100 ms)
      SharedTestDb.reregisterDefault()
      val kept = ConnectionPool.get() eq first
      // a spec's own pool replaces it, as RoundCountsSpec's does: registered again after it
      ConnectionPool.singleton(HikariTestPool(SharedTestDb.jdbcUrl, SharedTestDb.username, SharedTestDb.password,
        name = "replacing", minimumIdle = 0, maximumPoolSize = 1, refuseNested = true))
      val replacing = ConnectionPool.get().dataSource
      SharedTestDb.reregisterDefault()
      val second = ConnectionPool.get().dataSource
      // ScalikeJDBC closes a replaced pool asynchronously once it has no active connections
      def isClosed(ds: DataSource) = ds match { case h: HikariDataSource => h.isClosed; case _ => false }
      def closed = isClosed(first.dataSource) && isClosed(replacing)
      val deadline = System.currentTimeMillis() + 10000
      while (!closed && System.currentTimeMillis() < deadline) Thread.sleep(50)
      (kept must beTrue) and (first.dataSource must beAnInstanceOf[HikariDataSource]) and (second must beLike {
        case h: HikariDataSource =>
          (h.isClosed must beFalse) and
            // the JVM's size, 8 one spec at a time, more with specs in flight (testing practices §2.4)
            (h.getMaximumPoolSize must_== SharedTestDb.poolSize(SpecGate.specsInFlight)) and
            (h.getTransactionIsolation must_== "TRANSACTION_READ_COMMITTED") and (h.isAutoCommit must beTrue)
      }) and (closed must beTrue) and (SharedTestDb.isDefault must beTrue)
    }

    "stay the default through the start and stop of an app on the shared database (SharedDbApp)" in {
      SharedTestDb.init()
      SharedTestDb.reregisterDefault()
      val before = ConnectionPool.get()
      // the scalikejdbc.global settings are still the app's, as PlayDBApiAdapterModule loads them
      GlobalSettings.loggingSQLAndTime = LoggingSQLAndTimeSettings()
      val app = SharedDbApp.builder().build()
      val (during, logLevel, playPool) =
        try (ConnectionPool.get(), GlobalSettings.loggingSQLAndTime.logLevel,
            app.injector.instanceOf[DBApi].database("default").dataSource)
        finally Await.result(app.stop(), 30.seconds)
      (during must beTheSameAs(before)) and (ConnectionPool.get() must beTheSameAs(before)) and
        (SharedTestDb.isDefault must beTrue) and (logLevel === "info") and
        // the app's own Play pool, for what injects DBApi, is another one, closed with the app
        (playPool must not(beTheSameAs(before.dataSource))) and (playPool must beLike {
          case h: HikariDataSource => h.isClosed must beTrue
        })
    }
  }
}
