package db.scalikejdbc

import db.scalikejdbc.rewrite.ImageDbNew
import play.api.Logger
import scalikejdbc.SQLSyntaxSupport
import ua.org.wikimedia.wlx.jury.{CommentJdbc, CriteriaRate}

import scala.util.control.NonFatal

/** The app's mappers (every object extending ScalikeJDBC's `SQLSyntaxSupport`, directly or through `CRUDMapper` or
  * `JoinTable`) and the start's read of their column names (db practices §5.6a).
  *
  * A mapper without `columnNames` (all but [[ImageJdbc]]) has ScalikeJDBC read its table's column names from the
  * JDBC metadata at its first use (`SQLSyntaxSupport.columns`), on a connection of its own (`NamedDB` of its pool),
  * never the caller's session, and keep them for the JVM by pool name and table. Read there, the first query of each
  * table after a start would hold the caller's connection and borrow a second one; threads that miss at once each
  * read. [[load]] reads them all once, one after another, before anything else uses the database: the app's start
  * ([[modules.DatabaseMigrations]], after the migrations, before the app serves) and the tests' (`SharedTestDb`, once
  * a fork, and again after an app whose `PlayDBApiAdapter` emptied the cache at its stop). The guard
  * `MapperColumnsSpec` fails when a mapper of the app is missing here, and the tests' pool refuses a mapper's read
  * inside a session (testing practices §2.4a).
  */
object MapperColumns {

  /** Named, not by class: the production logback enables it at INFO by this name (`column_names_loaded`). */
  private val logger = Logger("db.scalikejdbc.MapperColumns")

  /** Every mapper of the app, by name (`MapperColumnsSpec` finds them in the compiled classes). */
  val Mappers: Seq[SQLSyntaxSupport[?]] = Seq(
    CategoryJdbc,
    CategoryLinkJdbc,
    CommentJdbc,
    ContestJuryJdbc,
    CriteriaRate,
    ImageDbNew,
    ImageJdbc,
    MonumentJdbc,
    Round,
    RoundUser,
    User,
    UserContestJdbc,
    UserIdentityJdbc,
    VoteJdbc
  )

  /** Reads the column names of each of `mappers` that ScalikeJDBC doesn't hold yet, one after another, each on a
    * connection of its pool borrowed and given back (nothing to read for one it holds or one with `columnNames`). A
    * table it can't read (missing or without columns, or no connection: no default pool, the pool's timeout, the
    * tests' refusal inside a session) logs `column_names_unreadable table=… error=…` (the table and the error's class
    * only) and throws, naming the table, the error its cause: the start fails, as with a pending migration.
    */
  def load(mappers: Seq[SQLSyntaxSupport[?]] = Mappers): Unit =
    mappers.foreach { m =>
      try {
        val _ = m.columns
      } catch {
        case NonFatal(e) =>
          logger.error(s"column_names_unreadable table=${m.tableName} error=${e.getClass.getSimpleName}")
          throw new IllegalStateException(
            s"The column names of table ${m.tableName} could not be read (a missing table or no connection: see the cause)",
            e)
      }
    }

  /** [[load]] at the app's start, its time logged (`column_names_loaded mappers=… millis=…`). */
  def loadAtStart(): Unit = {
    val started = System.nanoTime()
    load()
    logger.info(s"column_names_loaded mappers=${Mappers.size} millis=${(System.nanoTime() - started) / 1000000}")
  }
}
