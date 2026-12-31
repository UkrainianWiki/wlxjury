package db.scalikejdbc
package platform

import scalikejdbc._
import testkit.Unique

import java.sql.DriverManager
import scala.util.Using

/** An example's own titles in `category`, written through the runner and read committed on a connection of their
  * own, for [[TxRunnerSpec]] and [[TxRunnerQuietLogSpec]]. Each example makes its own (`TxRunnerTitles()`), whose
  * titles carry a suffix of its own ([[suffix]]), and reads only those (testing practices §2.1a): examples at once
  * share none.
  */
final class TxRunnerTitles private (val suffix: String) {

  def add(title: String)(implicit s: DBSession): Int =
    sql"INSERT INTO category (title) VALUES (${title + suffix})".update.apply()

  /** The example's titles in `rows`, without its suffix. */
  private def own(rows: List[String]): List[String] =
    rows.filter(_.endsWith(suffix)).map(_.dropRight(suffix.length))

  /** The example's own titles, read in SQL by its suffix (`LIKE`, the suffix's `\`, `%` and `_` escaped): never
    * every row of the shared table (testing practices §2.1a).
    */
  def ownTitles()(implicit s: DBSession): List[String] = {
    val escaped = suffix.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    own(sql"SELECT title FROM category WHERE title LIKE ${"%" + escaped}".map(_.string(1)).list.apply())
  }

  /** The example's titles committed, read on a connection of their own, outside the pool: inside a session of the
    * runner the pool refuses a second connection (testing practices §2.4a). Its reads are consistent reads, which
    * take no lock and wait on none.
    */
  def titles(): Set[String] =
    Using.resource(DriverManager.getConnection(SharedTestDb.jdbcUrl, SharedTestDb.username, SharedTestDb.password)) {
      c => DB(c).readOnly(implicit s => ownTitles().toSet)
    }
}

object TxRunnerTitles {

  /** An example's titles, under a suffix of its own (a category's title is a unique key). */
  def apply(): TxRunnerTitles = new TxRunnerTitles(Unique.tag())
}
