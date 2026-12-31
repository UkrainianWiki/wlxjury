package modules

import com.google.inject.matcher.Matchers
import com.google.inject.spi.InjectionPoint
import com.google.inject.spi.ProvisionListener
import com.google.inject.{AbstractModule, Key}
import db.scalikejdbc.{SharedDbApp, SharedTestDb}
import org.specs2.mutable.Specification
import play.api.inject.guice.GuiceApplicationBuilder
import play.api.{Application, Mode}
import scalikejdbc.{LoadedColumns, SQLSyntaxSupport}
import services.jobs.JobScheduler
import testkit.{SerialGroup, TestLogging}

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

/** The migrations, and the read of the mappers' column names after them (`db.scalikejdbc.MapperColumns`), finish
  * before anything that uses the database at the start begins: the job
  * scheduler (its provider starts it, and it takes over requeued jobs), the legacy password
  * timer and the round counts' timer (P2a). Guice doesn't order eager singletons by module (an eager provider binding is built
  * before an earlier module's eager singleton, and in Prod's PRODUCTION stage Play builds the
  * router, its controllers and so the scheduler early): the constructor dependency on
  * [[DatabaseMigrations]] is what orders them. Checked in Prod mode (Guice's PRODUCTION stage)
  * with background jobs, as production runs, recording every provision's start and end, and
  * structurally: each constructor takes [[DatabaseMigrations]].
  */
class MigrationOrderSpec extends Specification with SerialGroup {
  override protected def serialReason: String =
    "swaps the JVM's default pool and builds and stops a Play app of its own"

  sequential

  private val events = new ConcurrentLinkedQueue[String]()

  private class Recording extends AbstractModule {
    override def configure(): Unit =
      bindListener(Matchers.any(),
        new ProvisionListener {
          def onProvision[T](provision: ProvisionListener.ProvisionInvocation[T]): Unit = {
            val name = provision.getBinding.getKey.getTypeLiteral.getRawType.getName
            events.add(s"start $name")
            provision.provision()
            events.add(s"end $name")
            ()
          }
        })
  }

  /** The DB users bound eagerly or started at construction, which must come after the migrations. */
  private val dbUsers =
    Seq(classOf[JobSchedulerProvider], classOf[JobScheduler], classOf[LegacyPasswordRetirementTask],
      classOf[RoundCountsTask], classOf[PasswordUseStartupReport])

  /** The mappers' tables, ImageJdbc's "images" read by ImageDbNew (ImageJdbc names its columns itself). */
  private val mapperTables = Seq("category", "category_members", "comment", "contest_jury", "criteria_rate", "images",
    "monument", "round", "round_user", "users", "user_contest", "user_identity", "vote")

  "the app's start in Prod mode" should {
    "finish the migrations and read the mappers' column names before the job scheduler and the timers are built" in {
      SharedTestDb.init()
      // the cache emptied and the app built inside the try: whatever fails, the finally's reregisterDefault reads the
      // column names again, else every later example of the fork meeting a mapper inside a session would be refused
      var app: Option[Application] = None
      val (ordered, loadedAtStart, logging) = try {
        // ScalikeJDBC's cache of the column names emptied (this spec runs alone, the serial group): the app reads them
        SQLSyntaxSupport.clearAllLoadedColumns()
        app = Some(new GuiceApplicationBuilder()
          // Prod mode on the tests' environment: Play's builder would load production's logback.xml (testing §2.7)
          .in(SharedDbApp.environment.copy(mode = Mode.Prod))
          .configure(Map[String, Any](
            "db.default.driver" -> SharedTestDb.driverClassName,
            "db.default.username" -> SharedTestDb.username,
            "db.default.password" -> SharedTestDb.password,
            "db.default.url" -> SharedTestDb.jdbcUrl,
            "db.default.migration.auto" -> true,
            "play.http.secret.key" -> "a-test-signing-key-of-at-least-thirty-two-bytes",
            "wlxjury.allowedHosts" -> "localhost",
            "jobs.mode" -> "background",
            // started, but its first poll and heartbeat come only after the spec: it can't claim
            // a job an earlier spec left in the shared database
            "jobs.pollInterval" -> "1 hour",
            "jobs.heartbeatInterval" -> "1 hour",
            "wlxjury.legacyPasswords.retire" -> true,
            "wlxjury.legacyPasswords.firstCheck" -> "1 hour",
            // a timer too, whose first tick comes only after the spec
            "roundCounts.mode" -> "background",
            "roundCounts.interval" -> "1 hour"
          ))
          .bindings(new Recording)
          .build())
        // the app in Prod mode left the tests' logging as it was (the gate's restore after the spec would hide it)
        val logging = (TestLogging.configured, TestLogging.rootAppenders)
        val loadedAtStart = LoadedColumns.tables()
        val seen = events.asScala.toList
        val migrated = seen.indexOf(s"end ${classOf[DatabaseMigrations].getName}")
        migrated must be_>=(0)
        // A provision's "start" comes before its dependencies are provisioned (they nest in
        // it), its constructor body (and the provider's get, which starts the scheduler) runs
        // just before its "end": the migrations must have ended before that. Without the
        // constructor dependency the three were provisioned first (their starts at events 38,
        // 66 and 434, the migrations' end at 525).
        (
          foreach(dbUsers) { c =>
            val built = seen.indexOf(s"end ${c.getName}")
            (built must be_>=(0)) and (built must be_>(migrated))
          },
          loadedAtStart,
          logging)
      } finally {
        // PlayDBApiAdapter empties the cache at the app's stop: reregisterDefault reads the column names again
        app.foreach(a => Await.result(a.stop(), 30.seconds))
        SharedTestDb.reregisterDefault()
      }
      ordered and (loadedAtStart must contain(allOf(mapperTables: _*))) and
        (LoadedColumns.tables() must contain(allOf(mapperTables: _*))) and (logging must_== ((true, Seq("ASYNCSTDOUT"))))
    }

    "have each of them depend on the migrations by its constructor" in {
      // the structural guarantee, independent of the order Guice happened to take
      foreach(Seq(classOf[JobSchedulerProvider], classOf[LegacyPasswordRetirementTask], classOf[RoundCountsTask],
        classOf[PasswordUseStartupReport])) { c =>
        val deps = InjectionPoint.forConstructorOf(c).getDependencies.asScala.map(_.getKey)
        deps must contain(Key.get(classOf[DatabaseMigrations]))
      }
    }
  }
}
