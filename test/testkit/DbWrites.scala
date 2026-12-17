package testkit

import db.scalikejdbc.SharedTestDb

import java.sql.{Connection, DriverManager}

/** What the shared test database was written, for [[ReadOnlyFixtureSpec]]'s write check (testing
  * practices §2.1b): MariaDB's global handler counters, which count every row written by any
  * connection (the app's pool, the test thread's, a job's), and the tables' checksums, which name the
  * tables a write changed. Read on a connection of its own, outside the pools: one fork has its own
  * container, and its specs run one at a time, so the counters move only by this JVM's spec.
  */
object DbWrites {

  /** Rows inserted, updated and deleted (`Handler_write`, `Handler_update`, `Handler_delete`); a
    * row changed and rolled back counts too. MariaDB's internal temporary tables count apart
    * (`Handler_tmp_*`), so a read's sort or grouping moves none of these.
    */
  final case class Counters(write: Long, update: Long, delete: Long) {
    def -(o: Counters): Counters = Counters(write - o.write, update - o.update, delete - o.delete)
    def isZero: Boolean = write == 0 && update == 0 && delete == 0
    override def toString: String =
      Seq("Handler_write" -> write, "Handler_update" -> update, "Handler_delete" -> delete)
        .collect { case (n, v) if v != 0 => s"$n +$v" }.mkString(", ")
  }

  private var conn: Connection = _

  private def connection(): Connection = synchronized {
    if (conn == null || !conn.isValid(2))
      conn = DriverManager.getConnection(SharedTestDb.jdbcUrl, SharedTestDb.username, SharedTestDb.password)
    conn
  }

  private def query[T](sql: String)(row: java.sql.ResultSet => T): Seq[T] = synchronized {
    val st = connection().createStatement()
    try {
      val rs = st.executeQuery(sql)
      val b = Seq.newBuilder[T]
      while (rs.next()) b += row(rs)
      b.result()
    } finally st.close()
  }

  /** The server's counters now. */
  def counters(): Counters = {
    val v = query(
      """SELECT VARIABLE_NAME, VARIABLE_VALUE FROM information_schema.GLOBAL_STATUS
        |WHERE VARIABLE_NAME IN ('HANDLER_WRITE', 'HANDLER_UPDATE', 'HANDLER_DELETE')""".stripMargin
    )(r => r.getString(1).toUpperCase -> r.getLong(2)).toMap
    Counters(v("HANDLER_WRITE"), v("HANDLER_UPDATE"), v("HANDLER_DELETE"))
  }

  /** The schema's tables, read once. */
  private lazy val tables: Seq[String] =
    query("""SELECT TABLE_NAME FROM information_schema.TABLES
            |WHERE TABLE_SCHEMA = DATABASE() AND TABLE_TYPE = 'BASE TABLE' ORDER BY TABLE_NAME""".stripMargin)(
      _.getString(1))

  /** Every table's checksum (`CHECKSUM TABLE`), by name: a few milliseconds on the tests' small data. */
  def checksums(): Map[String, Long] =
    query(tables.map(t => s"`$t`").mkString("CHECKSUM TABLE ", ", ", ""))(r =>
      r.getString(1).split('.').last -> r.getLong(2)).toMap

  /** The tables whose checksum differs from `before`'s. */
  def changed(before: Map[String, Long]): Seq[String] = {
    val now = checksums()
    (before.keySet ++ now.keySet).toSeq.sorted.filter(t => before.get(t) != now.get(t))
  }
}
