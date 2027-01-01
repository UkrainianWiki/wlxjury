package db.scalikejdbc
package platform

import scalikejdbc.DB
import testkit.{DbSpec, SerialGroup, Unique}

import java.sql.DriverManager
import scala.util.Using

/** A mapper's column names come from the current database only. ScalikeJDBC reads them with
  * `getColumns(null, null, table, "%")` (`DBConnection.getColumnNames`), and MariaDB Connector/J takes a null database
  * as every database on the server unless the URL says `nullDatabaseMeansCurrent=true`: another database with a table
  * of the same name (a migration spec's scratch database, a restored copy) would add its columns to the mapper's, for
  * an account whose grants reach that database. The tests' URL says it (`SharedTestDb`), and so do production's
  * (`conf/wlxjury/production.conf`) and the release default (`ProductionConfigSpec`; db practices §5.6a).
  */
class CurrentDatabaseColumnsSpec extends DbSpec with SerialGroup {
  override protected def serialReason: String =
    "creates a database of its own beside the shared one, with a table named as one of the app's"

  private def asRoot(sqls: String*): Unit =
    Using.resource(DriverManager.getConnection(SharedTestDb.jdbcUrl, "root", SharedTestDb.password)) { c =>
      Using.resource(c.createStatement())(st => sqls.foreach(st.execute))
    }

  "a mapper's column names" should {
    "come from the current database only, not from another database's table of the same name" in {
      val other = "columns_other" + Unique.tag().replace('-', '_')
      asRoot(s"CREATE DATABASE $other", s"CREATE TABLE $other.round (id BIGINT, other_database_column INT)")
      try {
        // the read ScalikeJDBC makes for a mapper, on the tests' URL, as root: the tests' account sees only its own
        // database's tables (its grants), an account whose grants reach the other database would see both
        val read = Using.resource(DriverManager.getConnection(SharedTestDb.jdbcUrl, "root", SharedTestDb.password))(c =>
          DB(c).getColumnNames("round"))
        (read must contain("contest_id")) and (read must not(contain(beEqualTo("other_database_column"))))
      } finally asRoot(s"DROP DATABASE IF EXISTS $other")
    }
  }
}
