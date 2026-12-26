package db.scalikejdbc
package platform

import ch.qos.logback.classic.Level
import scalikejdbc.{LoadedColumns, SQLSyntaxSupport}
import testkit.{ClassRefs, LogCapture, ScopedDbSpec}

import java.nio.file.Paths
import scala.collection.mutable

/** [[MapperColumns]]: its list holds every mapper of the app, found in the compiled classes (`testkit.ClassRefs`, ASM);
  * `SharedTestDb` has read their column names before any example; a table that can't be read fails the load, naming
  * it. The app's start and `SharedTestDb.reregisterDefault` are checked by `modules.MigrationOrderSpec`, and every
  * example that meets a mapper inside a session by the tests' pool (testing practices §2.4a).
  */
class MapperColumnsSpec extends ScopedDbSpec {

  private val loader = getClass.getClassLoader

  /** The app's compiled classes: where the list's object was loaded from. */
  private lazy val appClasses: Map[String, ClassRefs.ClassInfo] =
    ClassRefs.read(Paths.get(MapperColumns.getClass.getProtectionDomain.getCodeSource.getLocation.toURI))

  private val supportClass = classOf[SQLSyntaxSupport[?]]

  private val outside = mutable.Map.empty[String, Boolean]

  /** Whether the class (internal name) extends `SQLSyntaxSupport`: through the app's classes by their bytecode, and a
    * parent outside them loaded, not initialised.
    */
  private def isSupport(name: String): Boolean = appClasses.get(name) match {
    case Some(c) => c.parents.exists(isSupport)
    case None    =>
      outside.getOrElseUpdate(name, supportClass.isAssignableFrom(Class.forName(name.replace('/', '.'), false, loader)))
  }

  /** The concrete classes of the app that extend `SQLSyntaxSupport`, by class name. */
  private lazy val supports: Set[String] =
    appClasses.values.filter(c => !c.isAbstract && isSupport(c.name)).map(_.name.replace('/', '.')).toSet

  "MapperColumns.Mappers" should {

    "list every mapper of the app, each an object" in {
      val listed = MapperColumns.Mappers.map(_.getClass.getName)
      // non-vacuous: mappers of each kind (CRUDMapper, JoinTable, a plain SQLSyntaxSupport) are found
      (supports must contain(allOf(
        "db.scalikejdbc.User$", "db.scalikejdbc.UserContestJdbc$", "db.scalikejdbc.MonumentJdbc$"))) and
        (listed must haveSize(listed.distinct.size)) and
        (supports.filterNot(_.endsWith("$")) must beEmpty) and
        (supports -- listed must beEmpty) and
        (listed.toSet -- supports must beEmpty)
    }
  }

  "SharedTestDb" should {

    "have read the column names of every mapper's table before the examples" in {
      // the tables of the mappers that read their column names: ImageJdbc names its own (ImageColumns), its "images"
      // read by ImageDbNew
      val reading = Set("category", "category_members", "comment", "contest_jury", "criteria_rate", "images",
        "monument", "round", "round_user", "users", "user_contest", "user_identity", "vote")
      // the start's own load, whatever the specs before in the JVM read outside a session (the cache is JVM-wide)
      (SharedTestDb.columnsLoadedAtStart must beTrue) and
        (MapperColumns.Mappers.filter(_.columnNames.isEmpty).map(_.tableName).toSet === reading) and
        (ImageJdbc.columnNames must not(beEmpty)) and
        (LoadedColumns.tables() must contain(allOf(reading.toSeq: _*)))
    }
  }

  "MapperColumns.load" should {

    "fail on a table it can't read, naming the table" in {
      object Missing extends SQLSyntaxSupport[Nothing] { override val tableName = "no_such_table" }
      val (thrown, lines) = LogCapture.onThread.lines("db.scalikejdbc.MapperColumns", Level.ERROR) {
        MapperColumns.load(Seq(Missing)) must throwAn[IllegalStateException](message = "no_such_table")
      }
      thrown and (lines must contain(beMatching(".*column_names_unreadable table=no_such_table .*")))
    }
  }
}
