package db.scalikejdbc

import scalikejdbc.DB
import scalikejdbc.specs2.mutable.{AutoRollback => SJAutoRollback}

/** Use as a per-test anonymous instance inside specs2 test blocks:
  *
  *  {{{
  *    class MySpec extends Specification with BeforeAll {
  *      override def beforeAll(): Unit = SharedTestDb.init()
  *
  *      "insert something" in new AutoRollbackDb {
  *        // implicit val session: DBSession is provided by AutoRollback
  *        myDao.create(...)
  *        myDao.findAll() === Seq(...)
  *      }
  *    }
  *  }}}
  *
  *  Each `new AutoRollbackDb` opens a transaction and rolls it back after the test - like
  *  [[AutoRollbackMunitDb]]. The rows other specs committed stay (the cleanup runs once per
  *  JVM, testing practices §2.1a): an example reads its own rows, by the ids its inserts return.
  *
  *  The example's body runs marked as inside a session ([[OpenSessions]]): it holds the
  *  example's connection, so a borrow of another (an auto session's statement) is refused, as
  *  inside the runner's sessions ([[NestedBorrows]], testing practices §2.4a).
  */
trait AutoRollbackDb extends SJAutoRollback with TestDb {

  // specs2's mutable scope runs the example's body here, then `after` (the rollback)
  override def delayedInit(body: => Unit): Unit = super.delayedInit(OpenSessions.within(body))

  // called by AutoRollbackLike before it opens the test's transaction
  override def db(): DB = {
    SharedTestDb.init()
    SharedTestDb.beforeExample()
    super.db()
  }
}
