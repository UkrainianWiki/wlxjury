package deployment

import db.scalikejdbc.{SharedPlayApp, SharedTestDb}
import org.specs2.mutable.Specification
import play.api.libs.json.Json
import scalikejdbc._
import services.ReadinessCheck
import testkit.SerialGroup

class ReadinessDatabaseSpec extends Specification with SerialGroup {
  override protected def serialReason: String =
    "runs DDL or locks tables and swaps the JVM's default pool"

  sequential
  "readiness using the actual application pool" should {
    "report the migrated version and refuse a failed Flyway entry" in {
      SharedPlayApp.init()
      implicit val session: DBSession = AutoSession
      val check = SharedPlayApp.app.injector.instanceOf[ReadinessCheck]
      val stream = getClass.getClassLoader.getResourceAsStream("wlxjury-build.json")
      val expected = try (Json.parse(stream) \ "schemaVersion").as[String]
      finally stream.close()
      check.schemaVersion() must beSome(expected)
      // the pool's level, from the tests' config as from production's (W1)
      check.isolation() === ReadinessCheck.RequiredIsolation
      val rank = sql"SELECT MAX(installed_rank) FROM flyway_schema_history".map(_.int(1)).single.apply().get + 1
      try {
        sql"""INSERT INTO flyway_schema_history (installed_rank, version, description, type, script,
          installed_by, execution_time, success) VALUES ($rank, '999', 'test failure', 'SQL',
          'V999__test_failure.sql', 'test', 0, 0)""".update.apply()
        check.schemaVersion() must beNone
      } finally {
        sql"DELETE FROM flyway_schema_history WHERE installed_rank = $rank".update.apply()
        SharedTestDb.reregisterDefault()
      }
    }
    "find the indexes the vote moves name, and name one that is missing" in {
      SharedPlayApp.init()
      implicit val session: DBSession = AutoSession
      val check = SharedPlayApp.app.injector.instanceOf[ReadinessCheck]
      val present = check.missingMoveIndexes()
      // a schema without one of them (renamed, as a migration that forgot the statements would leave it)
      sql"ALTER TABLE vote_aside RENAME INDEX vote_aside_round_page_rate_idx TO vote_aside_round_page_rate_gone".update.apply()
      val missing =
        try check.missingMoveIndexes()
        finally {
          sql"ALTER TABLE vote_aside RENAME INDEX vote_aside_round_page_rate_gone TO vote_aside_round_page_rate_idx".update.apply()
          SharedTestDb.reregisterDefault()
        }
      (present must beEmpty) and (missing === Seq("vote_aside.vote_aside_round_page_rate_idx")) and
        (check.missingMoveIndexes() must beEmpty)
    }
    "name an index of the vote moves that is there under its name with other columns, with what it has and what is expected" in {
      SharedPlayApp.init()
      implicit val session: DBSession = AutoSession
      val check = SharedPlayApp.app.injector.instanceOf[ReadinessCheck]
      // rebuilt without the file: a move by round and file would read the whole round through it
      sql"""ALTER TABLE vote_aside DROP INDEX vote_aside_round_page_rate_idx,
              ADD INDEX vote_aside_round_page_rate_idx (round_id, rate)""".update.apply()
      val wrong =
        try check.missingMoveIndexes()
        finally {
          sql"""ALTER TABLE vote_aside DROP INDEX vote_aside_round_page_rate_idx,
                  ADD INDEX vote_aside_round_page_rate_idx (round_id, page_id, rate)""".update.apply()
          SharedTestDb.reregisterDefault()
        }
      (wrong === Seq(
        "vote_aside.vote_aside_round_page_rate_idx (has round_id, rate; expected round_id, page_id, rate)")) and
        (check.missingMoveIndexes() must beEmpty)
    }
  }
}
