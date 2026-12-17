package testkit

import db.scalikejdbc.SharedTestDb

import java.sql.{Connection, DriverManager}

/** What the shared test database holds and what was written to it, for [[ReadOnlyFixtureSpec]]'s
  * write check (testing practices §2.1b), read on a connection of its own as root, outside the pools.
  *
  * What decides is the [[State]]: every table's checksum and its definition, the tables listed when
  * it is read, so a row inserted, updated or deleted, a `TRUNCATE` of a table with rows, a table
  * created or dropped and an `ALTER` of a column or an index all change it. MariaDB's global
  * [[Counters]] say when it need not be read: a row changes only by a statement that moves a handler
  * counter (autocommit) or by a `COMMIT` of one, and a definition or a `TRUNCATE` only by DDL, so
  * with none of them moved nothing changed. Moved, they decide nothing: a read moves them too (a
  * window function, `ROW_NUMBER() OVER`, counts about one `Handler_update` a row), so the state is
  * read and they are detail for the failure's message.
  */
object DbWrites {

  /** The DDL statements counted in [[Counters.ddl]] (`Com_<name>`): those that change a table's
    * definition or its rows without a handler counter.
    */
  private val DdlStatements = Seq("truncate", "alter_table", "create_table", "drop_table", "rename_table",
    "create_index", "drop_index", "create_view", "drop_view", "alter_db", "create_db", "drop_db")

  /** MariaDB's global counters, of every connection: rows written, also rolled back, and some reads'
    * (`Handler_write`, `Handler_update`, `Handler_delete`; a window function moves `Handler_update`),
    * transactions ended (`Com_commit`, `Com_rollback`, `Com_xa_commit`, `Com_xa_rollback`), and DDL
    * ([[DdlStatements]], `Com_truncate` and the others).
    */
  final case class Counters(write: Long, update: Long, delete: Long, ended: Long, ddl: Long) {
    def -(o: Counters): Counters =
      Counters(write - o.write, update - o.update, delete - o.delete, ended - o.ended, ddl - o.ddl)
    def isZero: Boolean = this == Counters(0, 0, 0, 0, 0)
    override def toString: String =
      if (isZero) "no counter moved"
      else
        Seq("Handler_write" -> write, "Handler_update" -> update, "Handler_delete" -> delete,
          "transactions ended" -> ended, "DDL statements" -> ddl)
          .collect { case (n, v) if v != 0 => s"$n +$v" }.mkString(", ")
  }

  /** The schema's tables (base tables and views) when read: each base table's checksum and each
    * table's definition (its type, columns and indexes, as `information_schema` lists them), and the
    * tables with a generated column, with their other columns. None holds `AUTO_INCREMENT`: a
    * rolled-back insert moves it and changes no row.
    */
  final case class State(sums: Map[String, Long], definitions: Map[String, String],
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
      // a long table's definition (definitions' GROUP_CONCAT) must not be cut at the default 1 KB
      val st = conn.createStatement()
      try st.execute("SET SESSION group_concat_max_len = 16777216")
      finally st.close()
    }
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

  /** When [[openWrites]] last read `INNODB_TRX` (nanoTime), for its cache's age. */
  private var trxRead = 0L

  /** `INNODB_TRX`'s cache is filled again only when read at least 100 ms after its last fill. */
  private val TrxCacheNanos = 101L * 1000 * 1000

  /** The transactions of other connections open now that have written rows: each one's
    * connection, its rows written and since when. A write counts in [[Counters]] when it is made,
    * and its rows show in the [[State]] only when it commits (or leave it when it rolls back).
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
      """SELECT CONCAT('connection ', trx_mysql_thread_id, ': ', trx_rows_modified, ' rows since ', trx_started)
        |FROM information_schema.INNODB_TRX
        |WHERE trx_rows_modified > 0 AND trx_mysql_thread_id <> CONNECTION_ID()""".stripMargin
    )(_.getString(1))
  }

  /** The server's counters now. */
  def counters(): Counters = {
    val ended = Seq("com_commit", "com_rollback", "com_xa_commit", "com_xa_rollback")
    val ddl = DdlStatements.map("com_" + _)
    val names = (Seq("handler_write", "handler_update", "handler_delete") ++ ended ++ ddl).map(n => s"'$n'")
    val v = query(
      s"""SELECT LOWER(VARIABLE_NAME), VARIABLE_VALUE FROM information_schema.GLOBAL_STATUS
         |WHERE LOWER(VARIABLE_NAME) IN (${names.mkString(", ")})""".stripMargin
    )(r => r.getString(1) -> r.getLong(2)).toMap.withDefaultValue(0L)
    Counters(v("handler_write"), v("handler_update"), v("handler_delete"), ended.map(v).sum, ddl.map(v).sum)
  }

  /** Each table's definition, one string a table: its type, then its columns and its indexes in
    * order (one statement over this schema's `information_schema`).
    */
  private def definitions(): Map[String, String] =
    query(
      """SELECT t, GROUP_CONCAT(d ORDER BY k SEPARATOR '\n') FROM (
        |  SELECT TABLE_NAME t, '0' k, TABLE_TYPE d FROM information_schema.TABLES
        |    WHERE TABLE_SCHEMA = DATABASE()
        |  UNION ALL
        |  SELECT TABLE_NAME, CONCAT('1 ', LPAD(ORDINAL_POSITION, 4, '0')),
        |      CONCAT_WS(' ', COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, IFNULL(COLUMN_DEFAULT, '-'), EXTRA)
        |    FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()
        |  UNION ALL
        |  SELECT TABLE_NAME, CONCAT('2 ', INDEX_NAME, ' ', LPAD(SEQ_IN_INDEX, 4, '0')),
        |      CONCAT_WS(' ', INDEX_NAME, NON_UNIQUE, COLUMN_NAME, IFNULL(SUB_PART, '-'), INDEX_TYPE)
        |    FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE()
        |) x GROUP BY t""".stripMargin
    )(r => r.getString(1) -> r.getString(2)).toMap

  /** The base tables with a generated column, each with its other columns in order. */
  private def withGenerated(): Map[String, Seq[String]] =
    query(
      """SELECT TABLE_NAME, COLUMN_NAME FROM information_schema.COLUMNS
        |WHERE TABLE_SCHEMA = DATABASE() AND EXTRA NOT LIKE '%GENERATED%' AND TABLE_NAME IN (
        |  SELECT TABLE_NAME FROM information_schema.COLUMNS
        |  WHERE TABLE_SCHEMA = DATABASE() AND EXTRA LIKE '%GENERATED%')
        |ORDER BY TABLE_NAME, ORDINAL_POSITION""".stripMargin
    )(r => r.getString(1) -> r.getString(2)).groupMap(_._1)(_._2)

  /** A table's checksum by a query over `columns`: its rows' count and their CRC32s combined. */
  private def checksumOf(table: String, columns: Seq[String]): Long = {
    val row = columns.map(c => s"IFNULL(HEX(`$c`), '-')").mkString("CONCAT_WS('|', ", ", ", ")")
    query(s"SELECT COUNT(*), IFNULL(BIT_XOR(CRC32($row)), 0) FROM `$table`")(r =>
      (r.getLong(1) << 32) ^ r.getLong(2)).head
  }

  /** The database's state now: its tables listed, their definitions, and the base tables' checksums.
    * `CHECKSUM TABLE` reads every row; a table with a generated column (`job`, `round_image`) gets
    * a query's checksum over its other columns instead, from which the generated ones follow: its
    * `CHECKSUM TABLE` came out different for the same rows now and then (MariaDB 10.6). The
    * definitions (`information_schema`, most of the time a read takes) are `known`'s when given: no
    * DDL ran since it was read.
    */
  def state(known: Option[State] = None): State = synchronized {
    val defs = known.fold(definitions())(_.definitions)
    val generated = known.fold(withGenerated())(_.generated)
    val tables = defs.collect { case (t, d) if d.startsWith("BASE TABLE") => t }.toSeq.sorted
    val plain = tables.filterNot(generated.contains)
    val sums =
      (if (plain.isEmpty) Map.empty[String, Long]
       else
         query(plain.map(t => s"`$t`").mkString("CHECKSUM TABLE ", ", ", ""))(r =>
           r.getString(1).split('.').last -> r.getLong(2)).toMap) ++
        tables.flatMap(t => generated.get(t).map(cs => t -> checksumOf(t, cs)))
    State(sums, defs, generated)
  }
}
