package scalikejdbc

/** The tables whose column names ScalikeJDBC holds for a pool (`SQLSyntaxSupport.columns`' cache, JVM-wide, by pool
  * name and table): what `db.scalikejdbc.MapperColumns.load` has read. The cache is private to ScalikeJDBC's package,
  * hence this object's; the specs only read it (`MapperColumnsSpec`, `modules.MigrationOrderSpec`).
  */
object LoadedColumns {

  def tables(pool: Any = ConnectionPool.DEFAULT_NAME): Set[String] =
    SQLSyntaxSupportFeature.SQLSyntaxSupportLoadedColumns.keys.collect { case (p, table) if p == pool => table }.toSet
}
