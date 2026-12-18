package db.scalikejdbc
package vote

import org.intracer.wmua.ContestJury
import scalikejdbc.{DB, DBSession}
import testkit.DbSpec
import testkit.TestData

/** User.findByRoundSelection reads with autoSession, so each test commits its data (the
  * database emptied before it, [[DbSpec]]) instead of running in a rolled-back transaction.
  */
class FindByRoundSelectionSpec extends DbSpec {

  private def withCleanDb[A](body: DBSession => A): A = {
    DB.autoCommit { implicit session =>
      insertImagesFor(1L to 99L: _*) // the images of the tests' vote rows (page ids < 100)
      body(session)
    }
  }

  private def mkRound(contestId: Long, number: Int = 1): Round =
    Round(id = None, number = number, contestId = contestId, active = true, createdAt = TestDb.now)

  "findByRoundSelection" should {

    "be empty for a round without selections" in {
      withCleanDb { implicit session =>
        val contest = ContestJuryJdbc.create(Some(10), "contest10", 2010, "country10")
        val round = TestData.insertRound(mkRound(contest.getId))
        User.findByRoundSelection(round.getId) must beEmpty
      }
    }

    "return each juror with selections in the round once, ordered by id" in {
      withCleanDb { implicit session =>
        implicit val contest: ContestJury = ContestJuryJdbc.create(Some(20), "contest20", 2020, "country20")
        val round = TestData.insertRound(mkRound(contest.getId))
        val other = TestData.insertRound(mkRound(contest.getId, 2))
        val jurors = createUsers("jury", 1, 2, 3, 4)

        // juror 3 and juror 1 rate several images; juror 2 only in another round;
        // juror 4 has no selections at all
        Seq(10L, 11L, 12L).foreach(p =>
          selectionDao.create(pageId = p, rate = 1, juryId = jurors(2).getId, roundId = round.getId))
        Seq(10L, 11L).foreach(p =>
          selectionDao.create(pageId = p, rate = 0, juryId = jurors(0).getId, roundId = round.getId))
        selectionDao.create(pageId = 10L, rate = 1, juryId = jurors(1).getId, roundId = other.getId)

        User.findByRoundSelection(round.getId) must_== Seq(jurors(0), jurors(2)).map(u => userDao.findById(u.getId).get)
        User.findByRoundSelection(other.getId).map(_.id) must_== Seq(jurors(1).id)
      }
    }

    "include a juror no longer in the round's contest" in {
      withCleanDb { implicit session =>
        implicit val contest: ContestJury = ContestJuryJdbc.create(Some(30), "contest30", 2030, "country30")
        val later = ContestJuryJdbc.create(Some(31), "contest31", 2031, "country31")
        val round = TestData.insertRound(mkRound(contest.getId))
        val juror = createUsers("jury", 1).head
        selectionDao.create(pageId = 20L, rate = 1, juryId = juror.getId, roundId = round.getId)
        UserContestJdbc.delete(juror.getId, contest.getId)
        UserContestJdbc.createMembership(juror.getId, later.getId, "jury")

        User.findByRoundSelection(round.getId).map(_.id) must_== Seq(juror.id)
      }
    }
  }

  "roundsJuredIn" should {

    "be, in one query, the rounds isRoundJuror accepts: votes only, assigned (active or not), not neither nor a missing user" in {
      withCleanDb { implicit session =>
        implicit val contest: ContestJury = ContestJuryJdbc.create(Some(50), "contest50", 2050, "country50")
        val Seq(votesOnly, assigned, inactive, neither) =
          (1 to 4).map(n => TestData.insertRound(mkRound(contest.getId, n)))
        val Seq(juror, other) = createUsers("jury", 1, 2)
        selectionDao.create(pageId = 40L, rate = 0, juryId = juror.getId, roundId = votesOnly.getId)
        TestData.addRoundUsers(assigned, Seq(RoundUser(assigned.getId, juror.getId, "jury", active = true)))
        TestData.addRoundUsers(inactive, Seq(RoundUser(inactive.getId, juror.getId, "jury", active = false)))
        // another juror's votes and assignment in the round the juror has neither
        selectionDao.create(pageId = 41L, rate = 1, juryId = other.getId, roundId = neither.getId)
        TestData.addRoundUsers(neither, Seq(RoundUser(neither.getId, other.getId, "jury", active = true)))

        val ids = Seq(votesOnly, assigned, inactive, neither).map(_.getId) :+ 999999L
        forall(Seq(juror.getId, other.getId, 999999L)) { userId =>
          User.roundsJuredIn(userId, ids) must_== ids.filter(User.isRoundJuror(_, userId)).toSet
        } and
          (User.roundsJuredIn(juror.getId, ids) must_== Set(votesOnly.getId, assigned.getId, inactive.getId)) and
          (User.roundsJuredIn(other.getId, ids) must_== Set(neither.getId)) and
          (User.roundsJuredIn(999999L, ids) must beEmpty) and
          (User.roundsJuredIn(juror.getId, Nil) must beEmpty)
      }
    }
  }

  "findRoundJurors" should {

    "return the jurors with selections, not round_user, when there are selections" in {
      withCleanDb { implicit session =>
        implicit val contest: ContestJury = ContestJuryJdbc.create(Some(40), "contest40", 2040, "country40")
        val round = TestData.insertRound(mkRound(contest.getId))
        val jurors = createUsers("jury", 1, 2)
        selectionDao.create(pageId = 30L, rate = 0, juryId = jurors(1).getId, roundId = round.getId)
        TestData.addRoundUsers(round, jurors.map(u => RoundUser(round.getId, u.getId, "jury", active = true)))

        User.findRoundJurors(round.getId).map(_.id) must_== Seq(jurors(1).id)
      }
    }

    "fall back to round_user for a round without selections" in {
      withCleanDb { implicit session =>
        implicit val contest: ContestJury = ContestJuryJdbc.create(Some(50), "contest50", 2050, "country50")
        val round = TestData.insertRound(mkRound(contest.getId))
        val jurors = createUsers("jury", 1, 2, 3)
        TestData.addRoundUsers(round,
          Seq(jurors(2), jurors(0)).map(u => RoundUser(round.getId, u.getId, "jury", active = true)))

        User.findRoundJurors(round.getId).map(_.id) must_== Seq(jurors(0).id, jurors(2).id)
      }
    }
  }

  "distributionJurors" should {

    "be the round's active jurors in round_user, also when it has selections" in {
      withCleanDb { implicit session =>
        implicit val contest: ContestJury = ContestJuryJdbc.create(Some(60), "contest60", 2060, "country60")
        val round = TestData.insertRound(mkRound(contest.getId))
        val jurors = createUsers("jury", 1, 2, 3)
        TestData.addRoundUsers(round, jurors.map(u => RoundUser(round.getId, u.getId, "jury", active = true)))
        selectionDao.create(pageId = 40L, rate = 0, juryId = jurors(1).getId, roundId = round.getId)
        TestData.setRoundUserActive(round.getId, jurors(1).getId, active = false)

        User.distributionJurors(round.getId).map(_.id) must_== Seq(jurors(0).id, jurors(2).id)
        User.findRoundJurors(round.getId).map(_.id) must_== Seq(jurors(1).id) // the edit page: by selection
      }
    }

    "fall back to the jurors with selections for a round without round_user rows" in {
      withCleanDb { implicit session =>
        implicit val contest: ContestJury = ContestJuryJdbc.create(Some(70), "contest70", 2070, "country70")
        val round = TestData.insertRound(mkRound(contest.getId))
        val jurors = createUsers("jury", 1, 2)
        selectionDao.create(pageId = 41L, rate = 0, juryId = jurors(1).getId, roundId = round.getId)

        User.distributionJurors(round.getId).map(_.id) must_== Seq(jurors(1).id)
      }
    }
  }

  "findRoundJurors, for a round without selections," should {
    "leave out a stopped juror of a round without selections" in {
      withCleanDb { implicit session =>
        implicit val contest: ContestJury = ContestJuryJdbc.create(Some(80), "contest80", 2080, "country80")
        val round = TestData.insertRound(mkRound(contest.getId))
        val jurors = createUsers("jury", 1, 2)
        TestData.addRoundUsers(round, jurors.map(u => RoundUser(round.getId, u.getId, "jury", active = true)))
        TestData.setRoundUserActive(round.getId, jurors(0).getId, active = false)

        User.findRoundJurors(round.getId).map(_.id) must_== Seq(jurors(1).id)
      }
    }
  }
}
