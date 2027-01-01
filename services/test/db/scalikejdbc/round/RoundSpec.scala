package db.scalikejdbc
package round

import db.scalikejdbc.round.RoundSpec.round
import scalikejdbc.{DBSession, SQL, scalikejdbcSQLInterpolationImplicitDef, sqls}
import testkit.RollbackDbSpec
import testkit.TestData
import ua.org.wikimedia.wlx.jury.ContestJury
import ua.org.wikimedia.wlx.jury.{AverageRule, RejectedMode}

import java.time.LocalDate
import scala.util.Try

class RoundSpec extends RollbackDbSpec {

  /** The round in a contest of its own ([[TestDb.newContest]]). */
  private def ofNewContest(r: Round)(implicit session: DBSession): Round = r.copy(contestId = newContest().getId)

  "rounds" should {
    "insert round" in AutoRollbackDb { implicit session =>
      val template = ofNewContest(round)
      val created = TestData.insertRound(template)
      val id = created.id
      created === template.copy(id = id, status = Some(Round.Status.Active)) // from its flags (V105)
      roundDao.findById(id.get) === Some(created)
      // the example's contest's, exactly the one inserted, read by it: another spec's round may have no contest,
      // which the mapper can't read (testing practices §2.1a); on a fresh table: FindAllFreshTableSpec
      roundDao.findAllBy(sqls.eq(roundDao.defaultAlias.contestId, template.contestId)) === Seq(created)
    }

    "persist and reload the category exclusion filter" in AutoRollbackDb { implicit session =>
      val created = TestData.insertRound(ofNewContest(round.copy(excludeCategory = Some("Excluded files"))))
      roundDao.findById(created.getId).flatMap(_.excludeCategory) === Some("Category:Excluded files")
    }

    "persist and reload the rounds to leave out (V95), in their order, none as NULL" in AutoRollbackDb {
      implicit session =>
        val created = TestData.insertRound(ofNewContest(round.copy(excludeRounds = Seq(5L, 3L))))
        val none = TestData.insertRound(ofNewContest(round.copy(number = 2)))
        val stored = sql"SELECT id, exclude_rounds FROM round WHERE id IN (${created.getId}, ${none.getId}) ORDER BY id"
          .map(rs => rs.long(1) -> rs.stringOpt(2)).list()
        (roundDao.findById(created.getId).map(_.excludeRounds) === Some(Seq(5L, 3L))) and
          (roundDao.findById(none.getId).map(_.excludeRounds) === Some(Nil)) and
          (stored === List(created.getId -> Some("5,3"), none.getId -> None))
    }

    "persist and reload the directions, the coordinator note and the deadline (V119), none as NULL" in AutoRollbackDb {
      implicit session =>
        val deadline = LocalDate.of(2026, 12, 15)
        val created =
          TestData.insertRound(ofNewContest(round.copy(directions = Some(" Look closely.\r\nTake your time. "),
            coordinatorNote = Some("Note"), deadline = Some(deadline))))
        val none = TestData.insertRound(ofNewContest(round.copy(number = 2, directions = Some("  "))))
        val reloaded = roundDao.findById(created.getId)
        val stored =
          sql"SELECT directions, coordinator_note, deadline FROM round WHERE id IN (${created.getId}, ${none.getId}) ORDER BY id"
            .map(rs => (rs.stringOpt(1), rs.stringOpt(2), rs.stringOpt(3))).list()
        // a change, then the same values again (no change), then cleared
        val changed = Round.setDetails(none.getId, Some("New"), None, Some(deadline.plusDays(1)))
        val same = Round.setDetails(none.getId, Some("New\r\n"), Some(""), Some(deadline.plusDays(1)))
        val afterSame = roundDao.findById(none.getId).map(r => (r.directions, r.coordinatorNote, r.deadline))
        // a change of case alone is a change (the columns' collation ignores case; the setter compares bytes)
        val caseOnly = Round.setDetails(none.getId, Some("NEW"), None, Some(deadline.plusDays(1)))
        val noteCaseOnly = Round.setDetails(none.getId, Some("NEW"), Some("note"), Some(deadline.plusDays(1))) &&
          Round.setDetails(none.getId, Some("NEW"), Some("Note"), Some(deadline.plusDays(1)))
        val afterCase = roundDao.findById(none.getId).map(r => (r.directions, r.coordinatorNote))
        val cleared = Round.setDetails(created.getId, None, None, None)
        (reloaded.map(r => (r.directions, r.coordinatorNote, r.deadline)) ===
          Some((Some("Look closely.\nTake your time."), Some("Note"), Some(deadline)))) and
          (stored === List((Some("Look closely.\nTake your time."), Some("Note"), Some("2026-12-15")),
            (None, None, None))) and
          (changed must beTrue) and (same must beFalse) and (afterSame === Some(
            (Some("New"), None, Some(deadline.plusDays(1))))) and
          (caseOnly must beTrue) and (noteCaseOnly must beTrue) and (afterCase === Some(
            (Some("NEW"), Some("Note")))) and
          (cleared must beTrue) and
          (roundDao.findById(created.getId).map(r => (r.directions, r.coordinatorNote, r.deadline)) === Some(
            (None, None, None)))
    }

    "available jurors" in AutoRollbackDb { implicit session =>
      // the other contest's users should be filtered out
      val Seq(first, other) = newContests(2)
      implicit val contest: ContestJury = first
      val created = TestData.insertRound(round.copy(contestId = contest.getId))
      val jurors = createUsers(1 to 3).map(u => u.copy(roles = u.roles + s"USER_ID_${u.getId}"))
      createUsers(User.NO_ROLE, 11 to 13) // members without a juror role
      createUsers("organizer", 20)
      createUsers(31 to 33)(other, session, implicitly)
      created.availableJurors === jurors
    }

    "set new current round" in AutoRollbackDb { implicit session =>
      val contest = TestData.insertContest("WLE", 2015, "Ukraine", None, None, None)
      val contestId = contest.getId
      val createdAt = now
      val created = TestData.insertRound(round.copy(createdAt = createdAt, contestId = contestId))
      roundDao.findById(created.getId).map(_.active) === Some(true)
      roundDao.findById(created.getId).map(_.copy(createdAt = createdAt)) ===
        Some(created.copy(createdAt = createdAt))
      roundDao.activeRounds(contestId).map(_.copy(createdAt = createdAt)) ===
        Seq(created.copy(createdAt = createdAt))
    }
  }

  /** The round table's CHECKs on the stored rules, behind the forms and the DAO: raw updates, as a
    * DB browser or a bug past them would write, take the app's values only, byte for byte.
    */
  "the round table" should {

    def accepted(id: Long, column: String, values: Seq[String])(implicit session: DBSession): Seq[String] =
      values.filter { v =>
        Try(
          SQL(s"UPDATE round SET $column = ? WHERE id = ?").bind(v, id).update.apply()).isSuccess
      }

    "take only the average rules the app knows (V90's round_average_rule_chk)" in AutoRollbackDb { implicit session =>
      val id = TestData.insertRound(ofNewContest(round)).getId
      val known = AverageRule.all.map(_.param)
      (accepted(id, "average_rule", known) === known) and
        (accepted(id, "average_rule", Seq("average", "SUM", "Rated", "rated ", "")) must beEmpty)
    }

    "take only the rejected-by modes the app knows (V93's round_prev_rejected_mode_chk)" in AutoRollbackDb {
      implicit session =>
        val id = TestData.insertRound(ofNewContest(round)).getId
        val known = RejectedMode.all.map(_.param)
        (accepted(id, "prev_rejected_mode", known) === known) and
          (accepted(id, "prev_rejected_mode", Seq("ONLY", "all", "Exclude", "only ", "")) must beEmpty)
    }

    "take only round ids, separated by commas, as the rounds to leave out (V95's round_exclude_rounds_chk)" in
      AutoRollbackDb { implicit session =>
        val id = TestData.insertRound(ofNewContest(round)).getId
        (accepted(id, "exclude_rounds", Seq("1", "1,10", "5,3")) === Seq("1", "1,10", "5,3")) and
          // a trailing line break too, which PCRE's $ would let through
          (accepted(id, "exclude_rounds", Seq("", "1,", ",1", "1, 2", "01", "-1", "1,,2", "a", "1\n")) must beEmpty)
      }
  }
}

object RoundSpec {
  private val round = Round(
    id = None, number = 1, name = Some("Round 1"), contestId = 0, // the examples' own contest's
    roles = Set("jury"), distribution = 3, rates = Round.ratesById(10),
    active = true, createdAt = TestDb.now
  )
}
