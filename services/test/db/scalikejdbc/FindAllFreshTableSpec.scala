package db.scalikejdbc

import testkit.CleanTablesEachExample
import testkit.RollbackDbSpec
import testkit.SerialGroup

/** Each DAO's `findAll()` on a fresh table: empty. The rest of each DAO, its `findAll()` read among the other examples'
  * rows: `RoundSpec`, `ImageSpec`, `UserDbSpec`, `SelectionSpec`, `ContestSpec`.
  */
class FindAllFreshTableSpec extends RollbackDbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "empties the tables before each example (CleanTablesEachExample)"

  override protected def cleanTablesReason: String =
    "each DAO's findAll() is under test on a fresh table: empty only on a database without rows of it"

  "findAll() on a fresh table" should {

    "be empty for rounds" in AutoRollbackDb { implicit session =>
      roundDao.findAll().size === 0
    }

    "be empty for files" in AutoRollbackDb { implicit session =>
      imageDao.findAll() === Nil
    }

    "be empty for accounts" in AutoRollbackDb { implicit session =>
      userDao.findAll() must beEmpty
    }

    "be empty for votes" in AutoRollbackDb { implicit session =>
      selectionDao.findAll() === Nil
    }

    "be empty for contests" in AutoRollbackDb { implicit session =>
      contestDao.findAll() === Nil
    }
  }
}
