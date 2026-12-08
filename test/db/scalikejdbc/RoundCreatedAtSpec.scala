package db.scalikejdbc

import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAll, BeforeEach}
import scalikejdbc._

/** A round's `created_at` is its creation time: production's column has ON UPDATE CURRENT_TIMESTAMP (V86), so every
  * writer of the round row sets it to itself. The test schema has the same definition (V86 gives a 10.10+ database
  * 10.6's), checked first, so a writer that forgets would move it here too. Each writer here runs on a round whose
  * `created_at` is set to a fixed past time first, and each changes the column it writes (MariaDB fires ON UPDATE
  * only for a row that changes): a freeze and its release, a nested freeze, "Leave out conflicts of interest"
  * (Round.setExcludeCoi, and the Disqualified tab's disqualify on a stopped and an open round), the criteria's flag set
  * and cleared. Truncation (autocommit reads).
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

  /** `created_at` back to [[Past]], "Leave out conflicts of interest" off: so the next write changes the flag. */
  private def reset(id: Long): Unit =
    DB.autoCommit(implicit autoSession => sql"UPDATE round SET created_at = $Past, exclude_coi = 0 WHERE id = $id".update())

  /** An admin of the round's contest (the disqualify's `by`). */
  private def admin(id: Long): User =
    User.findByEmail("admin@example.com").headOption.getOrElse(User.create(User("Admin", "admin@example.com", None,
      Set("admin"), Some("hash"), Round.findById(id).map(_.contestId))))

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

    // each write below changes the column it sets (0 to 1, or 1 to 0): MariaDB fires ON UPDATE only for a row that
    // changes, so without `created_at = created_at` each would move it

    "stay as it was through \"Leave out conflicts of interest\" set by Round.setExcludeCoi" in {
      val id = pastRound()
      Round.setExcludeCoi(id, excludeCoi = true)
      (createdAt(id) === Past) and (Round.findById(id).map(_.excludeCoi) must beSome(true))
    }

    "stay as it was through the round form's tick (the flag and a round_conflicts job, done), on a stopped round" in {
      val id = pastRound()
      // one conflict of interest with a juror's vote: the job has a file to disqualify (final review Y5)
      val contestId = Round.findById(id).get.contestId
      imageDao.batchInsert(Seq(org.intracer.wmua.Image(1L, "File:Image1.jpg", None, None, 640, 480, Some("12-345-1"),
        author = Some("Board member"))))
      User.create(User("Board", "", None, Set(User.BOARD_ROLE), Some("h"), Some(contestId), wikiAccount = Some("Board member")))
      val juror = User.create(User("Juror", "juror@example.com", None, Set("jury"), Some("h"), Some(contestId)))
      selectionDao.create(1L, rate = 0, juryId = juror.getId, roundId = id)
      Round.setActive(id, active = false)
      reset(id)
      val outcome = services.TestConflicts.disqualify(id, admin(id), excludeCoi = true)
      val jobs = sql"SELECT status FROM job WHERE kind = 'round_conflicts' AND subject_id = $id".map(_.string(1)).list()
      (outcome must beRight(Seq(1L))) and (jobs === Seq("done")) and (createdAt(id) === Past) and
        (Round.findById(id).map(_.excludeCoi) must beSome(true))
    }

    "stay as it was through the flag set on an open round with no conflict to disqualify (RoundConflictsService.leaveOutIn)" in {
      val id = pastRound()
      reset(id)
      val outcome = services.TestConflicts.disqualify(id, admin(id), excludeCoi = true)
      (outcome === Left("coi.disqualify.stale")) and (createdAt(id) === Past) and
        (Round.findById(id).map(_.excludeCoi) must beSome(true))
    }

    "stay as it was through the criteria's flag, set and cleared" in {
      val id = pastRound()
      Round.setActive(id, active = false)
      reset(id)
      DB.autoCommit(implicit autoSession => RoundCriterion.insert(id, Seq(1L, 2L)))
      val set = (createdAt(id), Round.findById(id).map(_.hasCriteria))
      reset(id)
      val cleared = RoundCriterion.update(id, Nil)
      (set === ((Past, Some(true)))) and (cleared must beRight(true)) and (createdAt(id) === Past) and
        (Round.findById(id).map(_.hasCriteria) must beSome(false))
    }
  }
}
