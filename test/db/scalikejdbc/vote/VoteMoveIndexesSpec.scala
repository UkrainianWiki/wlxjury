package db.scalikejdbc
package vote

import scalikejdbc._
import testkit.RollbackDbSpec

/** [[VoteMoveIndexes.files]]: the files of a vote move's statement as a table to join from. (The check of the indexes'
  * names and columns is `deployment.ReadinessDatabaseSpec`'s, on the application's pool.)
  */
class VoteMoveIndexesSpec extends RollbackDbSpec {

  "the files of a vote move's statement" should {

    "be each file once, whatever the list repeats: joined twice, a file's vote would be inserted twice by a move back (a duplicate key, the move rolled back)" in {
      val rows = DB.readOnly { implicit session =>
        sql"SELECT f.page_id FROM ${VoteMoveIndexes.files(Seq(100L, 7L, 100L))} ORDER BY f.page_id".map(_.long(1)).list()
      }
      rows === Seq(7L, 100L)
    }
  }
}
