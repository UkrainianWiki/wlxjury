package testkit

import db.scalikejdbc.{AutoRollbackMunitDb, PlayTestDb, Round, ScreenProfileJdbc, SeriesJdbc, SharedTestDb}
import munit.FunSuite
import play.api.inject.bind
import play.api.inject.guice.{GuiceApplicationBuilder, GuiceApplicationLoader}
import play.api.test.{TestServer, WithApplication}
import play.api.{Application, DefaultApplication, Play}
import scalikejdbc.{DBSession, SQL, sqls}
import services.LocalImageCacheService
import services.jobs.JobScheduler

import java.sql.DriverManager

/** Code that [[SerialGroupSpec]]'s scan must flag, or must not, each in a class of its own: compiled, never run, and
  * no spec (sbt runs none of them).
  */
object SerialGroupProbes {

  class StartsScopedScheduler {
    def run(): Unit = new JobScheduler(Nil, JobScheduler.Settings(), claimContests = Some(Set(1L))).start()
  }

  class StartsUnscopedScheduler {
    def run(): Unit = new JobScheduler(Nil, JobScheduler.Settings()).start()
  }

  class MakesUnscopedScheduler {
    def run(): JobScheduler = new JobScheduler(Nil, JobScheduler.Settings())
  }

  class OpensConnection {
    def run(): Unit = DriverManager.getConnection("jdbc:probe").close()
  }

  object Cleanup {
    def reset(): Unit = SharedTestDb.truncateAll()
  }

  class TruncatesInHelper {
    def run(): Unit = Cleanup.reset()
  }

  class SwapsPoolInLambda {
    def run(): Unit = Seq(1).foreach(_ => SharedTestDb.reregisterDefault())
  }

  class Worker extends Thread

  class MakesThreadClass {
    def run()(implicit session: DBSession): Unit = { val _ = new Worker; session.close() }
  }

  /** Threads of its own in code that never reaches the database: its executors wait on nothing another spec holds. */
  class ThreadsWithoutDatabase {
    def run(): Unit = { val _ = new Worker }
  }

  /** Threads of its own, and a call into a shared fixture on an app and the database ([[CsrfTestApp]]'s). */
  class ThreadsThroughSharedFixture {
    def run(): Unit = { val _ = new Worker; CsrfTestApp.withCsrfApp(_ => ()) }
  }

  /** Threads of its own, and an app service whose code reaches the database two calls in
    * (`startDownloadForRound`, then `roundImages`).
    */
  class ThreadsThroughAppCode {
    def run(svc: LocalImageCacheService): Unit = { val _ = new Worker; svc.startDownloadForRound(1L, 2L) }
  }

  /** Threads of its own on a shared base (the app's, [[AppSpec]]), whose own code reaches no database API. */
  abstract class ThreadsOnSharedBase extends AppSpec {
    def run(): Unit = { val _ = new Worker }
  }

  /** Another request on a thread of its own ([[AnotherRequest]]), on a shared base on the database. */
  abstract class AnotherRequestOnDatabase extends DbSpec {
    def run(): Unit = AnotherRequest(())
  }

  /** Threads of its own and a cleanup inside an example, on a shared base on the database. */
  abstract class ThreadsAndCleanup extends DbSpec {
    def run(): Unit = { val _ = new Worker; Cleanup.reset() }
  }

  /** A check that no line of any thread names a value of the example's own ([[LogCapture.byValues]]). */
  class NamesOwnValues {
    def run(): Seq[String] = LogCapture.byValues.lines("probe")(())._2.naming("probe-value")
  }

  /** A check on every thread's lines ([[LogCapture.everyThread]]). */
  class ReadsEveryThread {
    def run(): Seq[String] = LogCapture.everyThread.lines("probe")(())._2
  }

  class RunsDdl {
    def run()(implicit session: DBSession): Unit = {
      val _ = SQL("ALTER TABLE probe ADD COLUMN probe_column INT").execute.apply()
    }
  }

  class ParsesDdl {
    def input: String = "CREATE TABLE probe (id INT NOT NULL)"
  }

  class SaysDropInText {
    def title: String = "drop the probe's rows, then create its table again"
  }

  class AppOfItsOwnConfig extends PlayTestDb {
    implicit val config: Map[String, String] = Map("probe.key" -> "on")
    def run(): Unit = testDbApp(_ => ())
  }

  class SharedApp extends PlayTestDb {
    def run(): Unit = testDbApp(_ => ())
  }

  /** An app of its own on the shared database, with a binding of its own. */
  class AppWithOverrides extends PlayTestDb {
    def run(): Unit = testDbAppWith(bind[String].toInstance("probe"))(_ => ())
  }

  /** Play's own builder: its start resets logback. */
  class PlaysBuilder {
    def run(): Unit = { val _ = new GuiceApplicationBuilder().build() }
  }

  /** Play's global start and stop. */
  class StartsPlay {
    def run(app: Application): Unit = { Play.start(app); Play.stop(app) }
  }

  /** Play's application loader. */
  class LoadsApp {
    def run(): Unit = { val _ = new GuiceApplicationLoader() }
  }

  /** An app's stop, typed as Play's default application. */
  class StopsDefaultApp {
    def run(app: DefaultApplication): Unit = { val _ = app.stop() }
  }

  /** specs2's helper that starts an app around an example (on the shared app: no builder of its own). */
  class WithApp {
    def run(app: Application): Unit = { val _ = new WithApplication(app) { override def running(): Unit = () } }
  }

  /** A shared database app served by Play's test server (Play's global start and stop, a port). */
  class ServedApp extends PlayTestDb {
    def run(): Unit = testDbApp { app =>
      val server = TestServer(0, app)
      server.start()
      server.stop()
    }
  }

  // abstract: sbt's munit runner would run a concrete suite
  abstract class MunitCleansEachTest extends FunSuite with AutoRollbackMunitDb {
    override protected def cleanTablesReason: Option[String] = Some("a probe's whole-table read")
  }

  abstract class MunitWithoutReason extends FunSuite with AutoRollbackMunitDb

  class Reasoned extends SerialGroup {
    override protected def serialReason: String = "runs DDL"
  }

  class ReasonComputed extends SerialGroup {
    override protected def serialReason: String = Seq("runs", "DDL").mkString(" ")
  }

  class ReasonOnTwoLines extends SerialGroup {
    override protected def serialReason: String = "runs DDL\nand locks tables"
  }

  class ReasonEmpty extends SerialGroup {
    override protected def serialReason: String = " "
  }

  /** A CRUD mapper's `findAll`, every round of the table mapped. */
  class ReadsWholeTable {
    def run()(implicit session: DBSession): Unit = { val _ = Round.findAll() }
  }

  /** The app's other `findAll()` of a list: every series. */
  class ReadsListOfWholeTable {
    def run()(implicit session: DBSession): Unit = { val _ = SeriesJdbc.findAll() }
  }

  /** A page of the whole table: its rows mapped as `findAll`'s are. */
  class ReadsPageOfWholeTable {
    def run()(implicit session: DBSession): Unit = { val _ = Round.findAllWithLimitOffset(10, 0) }
  }

  /** Rows read by their keys: a mapper's `findAllBy`, and a `findAll` of given accounts (a map). */
  class ReadsOwnRows {
    def run()(implicit session: DBSession): Unit = {
      val _ = (Round.findAllBy(sqls.eq(Round.r.contestId, 1L)), ScreenProfileJdbc.findAll(Seq(1L)))
    }
  }
}
