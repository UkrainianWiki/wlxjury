package testkit

import db.scalikejdbc.SharedTestDb

import java.sql.ResultSet
import java.sql.{Connection, DriverManager}

/** What the shared test database holds and what was written to it, for [[ReadOnlyFixtureSpec]]'s
  * write check (testing practices §2.1b), read on a connection of its own as root, outside the pools.
  *
  * What decides is the [[State]]: every table's checksum and its definition, the tables listed when
  * it is read, so a row inserted, updated or deleted, a `TRUNCATE` of a table with rows, a table
  * created or dropped and an `ALTER` (a column, an index, a foreign key) all change it. MariaDB's
  * global [[Counters]] say when it need not be read: no committed row and no definition changes
  * without InnoDB's redo log moving (`Innodb_lsn_current`: the change itself, and the end of the
  * transaction that made it, an implicit end too), so with none of them moved nothing changed.
  * Moved, they decide nothing: a read moves the handler counters too (a window function,
  * `ROW_NUMBER() OVER`, counts about one `Handler_update` a row), InnoDB's background work the redo
  * log, so the state is read and they are detail for the failure's message.
  */
object DbWrites {

  /** The DDL statements counted in [[Counters.ddl]] (`Com_<name>`): those that change a table's
    * definition or its rows without a handler counter.
    */
  private val DdlStatements = Seq("truncate", "alter_table", "create_table", "drop_table", "rename_table",
    "create_index", "drop_index", "create_view", "drop_view", "alter_db", "create_db", "drop_db")

  /** MariaDB's global counters, of every connection: rows written, also rolled back, and some reads'
    * (`Handler_write`, `Handler_update`, `Handler_delete`; a window function moves `Handler_update`),
    * transactions ended by a statement (`Com_commit`, `Com_rollback`, `Com_xa_commit`,
    * `Com_xa_rollback`), DDL ([[DdlStatements]], `Com_truncate` and the others), and InnoDB's redo log
    * (`Innodb_lsn_current`), which moves with every change of a row or a definition and with every
    * end of a transaction that wrote, an implicit one too (`SET autocommit=1`, `BEGIN`, DDL), and
    * also by InnoDB's own background work (purge, statistics).
    */
  final case class Counters(write: Long, update: Long, delete: Long, ended: Long, ddl: Long, lsn: Long) {
    def -(o: Counters): Counters =
      Counters(write - o.write, update - o.update, delete - o.delete, ended - o.ended, ddl - o.ddl, lsn - o.lsn)
    def isZero: Boolean = this == Counters.Zero
    override def toString: String =
      if (isZero) "no counter moved"
      else
        Seq("Handler_write" -> write, "Handler_update" -> update, "Handler_delete" -> delete,
          "transactions ended" -> ended, "DDL statements" -> ddl, "redo log bytes" -> lsn)
          .collect { case (n, v) if v != 0 => s"$n +$v" }.mkString(", ")
  }

  object Counters {

    /** No counter moved. */
    val Zero: Counters = Counters(0, 0, 0, 0, 0, 0)
  }

  /** The schema's tables (base tables and views) when read: each base table's checksum and each
    * table's definition (its type and its `SHOW CREATE TABLE`: columns, generated expressions,
    * collations, indexes, foreign keys, check constraints, table options), and the tables with a
    * generated column, with their other columns. None holds `AUTO_INCREMENT`: a rolled-back insert
    * moves it and changes no row.
    */
  final case class State(sums: Map[String, String], definitions: Map[String, String],
      generated: Map[String, Seq[String]]) {

    /** The tables that differ from `before`, each with how: created, dropped, its definition, or
      * (the name alone) its rows.
      */
    def changedSince(before: State): Seq[String] =
      (before.definitions.keySet ++ definitions.keySet).toSeq.sorted.flatMap { t =>
        (before.definitions.get(t), definitions.get(t)) match {
          case (None, Some(_))                        => Some(s"$t (created)")
          case (Some(_), None)                        => Some(s"$t (dropped)")
          case (Some(a), Some(b)) if a != b           => Some(s"$t (its definition)")
          case _ if before.sums.get(t) != sums.get(t) => Some(t)
          case _                                      => None
        }
      }
  }

  private var conn: Connection = _

  private def connection(): Connection = synchronized {
    if (conn == null || !conn.isValid(2)) {
      // as root (the container's password), which may read other connections' transactions (INNODB_TRX)
      conn = DriverManager.getConnection(SharedTestDb.jdbcUrl, "root", SharedTestDb.password)
    }
    conn
  }

  private def query[T](sql: String)(row: ResultSet => T): Seq[T] = synchronized {
    val st = connection().createStatement()
    try {
      val rs = st.executeQuery(sql)
      val b = Seq.newBuilder[T]
      while (rs.next()) b += row(rs)
      b.result()
    } finally st.close()
  }

  /** `sql`'s rows on the check's own connection, for [[FixtureRows]]. */
  private[testkit] def rows[T](sql: String)(row: ResultSet => T): Seq[T] = query(sql)(row)

  /** `sql`, a write, on the check's own connection (autocommit), for [[FixtureRows]]: its row count. */
  private[testkit] def update(sql: String): Int = synchronized {
    val st = connection().createStatement()
    try st.executeUpdate(sql)
    finally st.close()
  }

  /** When [[openWrites]] last read `INNODB_TRX` (nanoTime), for its cache's age. */
  private var trxRead = 0L

  /** `INNODB_TRX`'s cache is filled again only when read at least 100 ms after its last fill. */
  private val TrxCacheNanos = 101L * 1000 * 1000

  /** The connection `INNODB_TRX` gives InnoDB's own transactions, those of its background threads,
    * which no client opened. The one that writes rows is the statistics thread's save of a table's
    * persistent statistics (MariaDB's `dict_stats_save`: a delete and an insert a statistic in
    * `mysql.innodb_table_stats` and `mysql.innodb_index_stats`, in one transaction a table), run
    * after a table's rows changed by a tenth, so after each fixture's build, while the examples run.
    * It is open for milliseconds, but for a second and more when the server's threads wait for a
    * CPU (two CI failures of 2026-12-18: "connection 0: 4 rows", "connection 0: 52 rows", each
    * opened a second or so before its check). Its rows are in the `mysql` schema, never in the
    * database's tables ([[State]]): no write of the app's or a spec's. (A prepared XA transaction
    * whose connection ended has it too; neither the app nor a spec runs XA.)
    */
  val InnoDbOwnConnection = 0L

  /** A transaction of `INNODB_TRX` as [[openWrites]] reports it ("connection 7: 2 rows since
    * 2026-12-18 18:54:18"); none for InnoDB's own ([[InnoDbOwnConnection]]) or one that wrote no row.
    */
  def openWrite(connection: Long, rowsWritten: Long, since: String): Option[String] =
    Option.when(connection != InnoDbOwnConnection && rowsWritten > 0)(
      s"connection $connection: $rowsWritten rows since $since")

  /** The transactions of other connections open now that have written rows ([[openWrite]]): each
    * one's connection, its rows written and since when. A write counts in [[Counters]] when it is
    * made, and its rows show in the [[State]] only when it commits (or leave it when it rolls back).
    * `INNODB_TRX` is a cache, filled again only when read 100 ms after its last fill: `fresh` waits
    * for that, else a transaction opened within the last 100 ms may not show.
    */
  def openWrites(fresh: Boolean): Seq[String] = synchronized {
    if (fresh) {
      val wait = trxRead + TrxCacheNanos - System.nanoTime()
      if (wait > 0) Thread.sleep(wait / 1000000 + 1)
    }
    trxRead = System.nanoTime()
    query(
      """SELECT trx_mysql_thread_id, trx_rows_modified, CAST(trx_started AS CHAR)
        |FROM information_schema.INNODB_TRX
        |WHERE trx_mysql_thread_id <> CONNECTION_ID()""".stripMargin
    )(r => openWrite(r.getLong(1), r.getLong(2), r.getString(3))).flatten
  }

  /** The server's counters now. */
  def counters(): Counters = {
    val ended = Seq("com_commit", "com_rollback", "com_xa_commit", "com_xa_rollback")
    val ddl = DdlStatements.map("com_" + _)
    val names = (Seq("handler_write", "handler_update", "handler_delete", "innodb_lsn_current") ++ ended ++ ddl)
      .map(n => s"'$n'")
    val v = query(
      s"""SELECT LOWER(VARIABLE_NAME), VARIABLE_VALUE FROM information_schema.GLOBAL_STATUS
         |WHERE LOWER(VARIABLE_NAME) IN (${names.mkString(", ")})""".stripMargin
    )(r => r.getString(1) -> r.getLong(2)).toMap
    require(v.contains("innodb_lsn_current"),
      "the server reports no Innodb_lsn_current: the write check's gate needs it")
    val n = v.withDefaultValue(0L)
    Counters(n("handler_write"), n("handler_update"), n("handler_delete"), ended.map(n).sum, ddl.map(n).sum,
      n("innodb_lsn_current"))
  }

  /** Each table's definition, one string a table: its type and its `SHOW CREATE TABLE`, the
    * table's `AUTO_INCREMENT` left out.
    */
  private def definitions(): Map[String, String] = {
    val types = query(
      "SELECT TABLE_NAME, TABLE_TYPE FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE()"
    )(r => r.getString(1) -> r.getString(2))
    types.map { case (t, kind) =>
      val create = query(s"SHOW CREATE TABLE `$t`")(_.getString(2)).mkString
      t -> s"$kind\n${create.replaceAll(" AUTO_INCREMENT=\\d+", "")}"
    }.toMap
  }

  /** The base tables with a generated column, each with its other columns in order. */
  private def withGenerated(): Map[String, Seq[String]] =
    query(
      """SELECT TABLE_NAME, COLUMN_NAME FROM information_schema.COLUMNS
        |WHERE TABLE_SCHEMA = DATABASE() AND EXTRA NOT LIKE '%GENERATED%' AND TABLE_NAME IN (
        |  SELECT TABLE_NAME FROM information_schema.COLUMNS
        |  WHERE TABLE_SCHEMA = DATABASE() AND EXTRA LIKE '%GENERATED%')
        |ORDER BY TABLE_NAME, ORDINAL_POSITION""".stripMargin
    )(r => r.getString(1) -> r.getString(2)).groupMap(_._1)(_._2)

  /** A table's checksum by a query over `columns`: its rows' count and the sum of their MD5s' first
    * 60 bits, which depends on no order and, unlike an XOR of CRC32s (linear), no two rows changed
    * the same way cancel.
    */
  private def checksumOf(table: String, columns: Seq[String]): String = {
    val row = columns.map(c => s"IFNULL(HEX(`$c`), '-')").mkString("CONCAT_WS('|', ", ", ", ")")
    query(s"SELECT CONCAT(COUNT(*), ':', IFNULL(SUM(CAST(CONV(LEFT(MD5($row), 15), 16, 10) AS UNSIGNED)), 0)) " +
      s"FROM `$table`")(
      _.getString(1)).head
  }

  /** The database's state now: its tables listed, their definitions, and the base tables' checksums.
    * `CHECKSUM TABLE` reads every row; a table with a generated column (`job`, `round_image`) gets
    * a query's checksum over its other columns instead, from which the generated ones follow: its
    * `CHECKSUM TABLE` came out different for the same rows now and then (MariaDB 10.6). The
    * definitions (a `SHOW CREATE TABLE` a table, most of the time a read takes) are `known`'s when
    * given: no DDL ran since it was read. With `scope`, the checksums are those of a fixture's rows alone
    * ([[FixtureRows.sums]]): beside other specs, whose rows change while it runs.
    */
  def state(known: Option[State] = None, scope: Option[FixtureRows.Keys] = None): State = synchronized {
    val defs = known.fold(definitions())(_.definitions)
    val generated = known.fold(withGenerated())(_.generated)
    val tables = defs.collect { case (t, d) if d.startsWith("BASE TABLE") => t }.toSeq.sorted
    val plain = tables.filterNot(generated.contains)
    val sums = scope.fold(wholeSums(tables, plain, generated))(FixtureRows.sums)
    State(sums, defs, generated)
  }

  private def wholeSums(tables: Seq[String], plain: Seq[String], generated: Map[String, Seq[String]])
      : Map[String, String] =
    (if (plain.isEmpty) Map.empty[String, String]
     else
       query(plain.map(t => s"`$t`").mkString("CHECKSUM TABLE ", ", ", ""))(r =>
         r.getString(1).split('.').last -> r.getString(2)).toMap) ++
      tables.flatMap(t => generated.get(t).map(cs => t -> checksumOf(t, cs)))
}
