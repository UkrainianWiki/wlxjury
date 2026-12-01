package db.scalikejdbc

import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAll, BeforeEach}
import scalikejdbc._

/** A round's `created_at` is its creation time: production's column has ON UPDATE CURRENT_TIMESTAMP (V86), so every
  * writer of the round row sets it to itself. The test schema has the same definition (V86 gives a 10.10+ database
  * 10.6's), checked first, so a writer that forgets would move it here too. Each writer here runs on a round whose
  * `created_at` is set to a fixed past time first: a freeze and its release, a nested freeze, "Leave out conflicts of
  * interest" (both writers), the criteria's flag. Truncation (autocommit reads).
  */
class RoundCreatedAtSpec extends Specification with TestDb with BeforeAll with BeforeEach {

  sequential

  private implicit val autoSession: DBSession = AutoSession

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()

  private val Past = "2020-01-02 03:04:05"

  /** A round of a new contest, its `created_at` set to [[Past]]. */
  private def pastRound(): Long = {
    val contest = createContests(10).head
    val id = roundDao.create(Round(None, 1, Some("R"), contest.getId, active = true)).getId
    DB.autoCommit(implicit autoSession => sql"UPDATE round SET created_at = $Past WHERE id = $id".update())
    id
  }

  private def createdAt(id: Long): String =
    sql"SELECT DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') FROM round WHERE id = $id".map(_.string(1)).single().get

  "round.created_at" should {

    "have ON UPDATE CURRENT_TIMESTAMP in the test schema, as production's has (V86)" in {
      val extra = sql"""SELECT LOWER(EXTRA) FROM information_schema.COLUMNS
                        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'round' AND COLUMN_NAME = 'created_at'"""
        .map(_.string(1)).single()
      // proven by an UPDATE that doesn't set it, too
      val id = pastRound()
      DB.autoCommit(implicit autoSession => sql"UPDATE round SET name = 'moved' WHERE id = $id".update())
      (extra must beSome(contain("on update current_timestamp"))) and (createdAt(id) must not(beEqualTo(Past)))
    }

    "stay as it was through a freeze and its release, a nested one too" in {
      val id = pastRound()
      DB.localTx(implicit autoSession => Round.freeze(Seq(id)))
      val frozen = createdAt(id)
      DB.localTx(implicit autoSession => Round.freeze(Seq(id)))
      DB.localTx(implicit autoSession => Round.release(Seq(id), close = false))
      DB.localTx(implicit autoSession => Round.release(Seq(id), close = false))
      val released = createdAt(id)
      DB.localTx(implicit autoSession => Round.freeze(Seq(id)))
      DB.localTx(implicit autoSession => Round.release(Seq(id), close = true))
      (frozen === Past) and (released === Past) and (createdAt(id) === Past) and
        (Round.findById(id).map(r => (r.freezeCount, r.active)) must beSome((0, false)))
    }

    "stay as it was through \"Leave out conflicts of interest\" and the criteria's flag" in {
      val id = pastRound()
      Round.setExcludeCoi(id, excludeCoi = true)
      val coi = createdAt(id)
      val admin = User.create(User("Admin", "admin@example.com", None, Set("admin"), Some("hash"),
        Round.findById(id).map(_.contestId)))
      // the conflicts page's disqualify with the flag (the round stopped: its gate passes)
      Round.setActive(id, active = false)
      DB.autoCommit(implicit autoSession => sql"UPDATE round SET created_at = $Past WHERE id = $id".update())
      RoundConflicts.disqualify(id, admin, s"round-$id", excludeCoi = true)
      val disqualify = createdAt(id)
      DB.autoCommit(implicit autoSession => RoundCriterion.insert(id, Seq(1L, 2L)))
      val criteria = createdAt(id)
      (coi === Past) and (disqualify === Past) and (criteria === Past) and
        (Round.findById(id).map(r => (r.excludeCoi, r.hasCriteria)) must beSome((true, true)))
    }
  }
}
