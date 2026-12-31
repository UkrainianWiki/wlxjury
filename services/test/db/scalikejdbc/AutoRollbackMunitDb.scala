package db.scalikejdbc

import munit.{FunFixtures, FunSuite}
import scalikejdbc.{ConnectionPool, DB, DBSession}
import testkit.ExampleScope

/** Mix into munit FunSuite DB tests:
  *
  *  {{{
  *    class MySpec extends FunSuite with AutoRollbackMunitDb {
  *      dbTest("insert something") { implicit session =>
  *        myDao.create(...)
  *        assertEquals(myDao.findAll(), List(...))
  *      }
  *    }
  *  }}}
  */
trait AutoRollbackMunitDb extends FunFixtures with TestDb { self: FunSuite =>

  /** Why the suite's tests still need empty tables before each, if they do (a whole-table read under test, as
    * `findAll()`): the cleanup (`SharedTestDb.truncateAll()`) then runs before each, as
    * [[testkit.CleanTablesEachExample]]'s. Else the rows other specs committed stay (testing practices §2.1a).
    */
  protected def cleanTablesReason: Option[String] = None

  /** Opens a transaction; teardown always rolls it back.
    *  Carries both (DB, DBSession) because `DB.rollbackIfActive()` requires
    *  the original DB handle — it cannot be reconstructed from the session alone
    *  (`session.conn` is package-private in ScalikeJDBC).
    */
  private val dbFixture: FunFixture[(DB, DBSession)] = FunFixture(
    setup = _ => {
      SharedTestDb.init()
      cleanTablesReason match {
        case Some(reason) =>
          require(reason.trim.nonEmpty, "a suite that cleans the tables before each test says why")
          SharedTestDb.truncateAll()
        case None => SharedTestDb.beforeExample()
      }
      val db = DB(ConnectionPool.borrow())
      db.begin()
      (db, db.withinTxSession())
    },
    teardown = { case (db, _) =>
      db.rollbackIfActive()
      db.close()
    }
  )

  /** Declare a test that receives an implicit DBSession. Its body runs marked as inside a session
    * ([[OpenSessions]]): a borrow of another connection is refused ([[NestedBorrows]]), and a refusal its
    * code caught fails it at its end ([[ExampleScope]]).
    */
  def dbTest(name: String)(body: DBSession => Any): Unit =
    dbFixture.test(name) { case (_, session) =>
      implicit val s: DBSession = session
      ExampleScope.checked(OpenSessions.within(body(session)))
    }
}
