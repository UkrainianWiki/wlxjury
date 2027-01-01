package db.scalikejdbc

import org.specs2.execute.{Result, Success}
import org.specs2.matcher.MatchResult
import scalikejdbc.{ConnectionPool, DB, DBSession}

/** An example's own transaction, always rolled back:
  *
  *  {{{
  *    class MySpec extends RollbackDbSpec {
  *      "insert something" in AutoRollbackDb { implicit session =>
  *        myDao.create(...)
  *        myDao.findAll() === Seq(...)
  *      }
  *    }
  *  }}}
  *
  *  A function, as its munit twin [[AutoRollbackMunitDb]] is, and not ScalikeJDBC's `AutoRollback` scope: that one
  *  runs its rollback from `DelayedInit`, which Scala 3 dropped, so there it would roll back nothing and keep its
  *  connection. The rows other specs committed stay (the cleanup runs once per JVM, testing practices §2.1a): an
  *  example reads its own rows, by the ids its inserts return.
  *
  *  The example's body runs marked as inside a session ([[OpenSessions]]): it holds the
  *  example's connection, so a borrow of another (an auto session's statement) is refused, as
  *  inside the runner's sessions ([[NestedBorrows]], testing practices §2.4a).
  */
object AutoRollbackDb {

  /** `body` in a transaction of its own, rolled back and its connection returned however the body ends. A failed
    * expectation throws (the mutable specs'); a result the body ends with is the example's.
    */
  def apply(body: DBSession => Any): Result = {
    SharedTestDb.init()
    SharedTestDb.beforeExample()
    val db = DB(ConnectionPool.borrow())
    try {
      db.begin()
      OpenSessions.within(body(db.withinTxSession())) match {
        case r: Result         => r
        case m: MatchResult[_] => m.toResult
        case _                 => Success()
      }
    } finally
      try db.rollbackIfActive()
      finally db.close()
  }
}
