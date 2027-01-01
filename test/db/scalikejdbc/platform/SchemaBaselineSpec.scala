package db.scalikejdbc
package platform

import com.dimafeng.testcontainers.MariaDBContainer
import db.{TestDbAddress, TestDocker}
import org.specs2.mutable.Specification
import org.testcontainers.utility.DockerImageName
import play.api.inject.guice.GuiceApplicationBuilder
import play.api.test.Helpers.running
import testkit.{LiveWikimedia, SerialGroup}

import java.io.File
import java.nio.file.Files

/** Dumps the schema a fresh database reaches (every migration) to target/schema-baseline.sql,
  * as a starting point for a baseline script. It is not a migration: a baseline is cut, checked
  * against replaying the migrations and wired in deliberately (docs/plans/2026-11-03-flyway.md);
  * the B44__Baseline.sql this once wrote into conf/db/migration/default never ran anywhere.
  */
class SchemaBaselineSpec extends Specification with SerialGroup {
  sequential

  override protected def serialReason: String =
    "starts a container or a database of its own, swaps the JVM's default pool, builds and stops a Play app of its own, opens a connection outside the pools and runs its work on threads of its own"

  "schema baseline generator" should {
    "dump the migrated schema" in {
      if (sys.props.get("generate.baseline").isEmpty)
        skipped("Pass -Dgenerate.baseline=true to regenerate the baseline")
      // its app is built without SharedTestDb.init: the bots that refuse the live Wikimedia first (testing §5.3)
      LiveWikimedia.guardBots()

      val container = SharedTestDb.forTests(MariaDBContainer(
        dockerImageName = DockerImageName.parse(SharedTestDb.Image),
        dbName = "wlxjury",
        dbUsername = "WLXJURY_DB_USER",
        dbPassword = "WLXJURY_DB_PASSWORD"
      ))

      TestDocker.start("the baseline database", container)
      try {
        val url = TestDbAddress.jdbcUrl("the baseline database", container)
        val app = new GuiceApplicationBuilder()
          .configure(Map(
            "db.default.driver" -> container.driverClassName,
            "db.default.username" -> container.username,
            "db.default.password" -> container.password,
            "db.default.url" -> url
          ))
          .build()

        // stopping the app closes its pool, which PlayDBApiAdapterModule made ScalikeJDBC's
        // default: give the shared test database's back to the specs after this one
        try {
          running(app) {
            val result = container.container.execInContainer(
              "mysqldump",
              "--no-data",
              "--skip-lock-tables",
              "--skip-add-drop-table",
              "--no-tablespaces",
              "--ignore-table=wlxjury.flyway_schema_history",
              "-u", "WLXJURY_DB_USER",
              "-pWLXJURY_DB_PASSWORD",
              "wlxjury"
            )

            val sql = result.getStdout
            val outputFile = new File("target/schema-baseline.sql")
            Files.createDirectories(outputFile.toPath.getParent)
            Files.writeString(outputFile.toPath, sql)

            sql must not(beEmpty[String])
          }
        } finally {
          if (SharedTestDb.isStarted) SharedTestDb.reregisterDefault()
        }
      } finally {
        container.stop()
      }
    }
  }
}
