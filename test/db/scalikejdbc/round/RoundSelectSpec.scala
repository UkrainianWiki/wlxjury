package db.scalikejdbc
package round

import scalikejdbc._
import testkit.ScopedDbSpec
import testkit.Statements
import testkit.TestData
import ua.org.wikimedia.wlx.jury.ContestJury

import java.time.ZonedDateTime

/** The `Round` mapper's finders read the `round` table alone, as in production.
  *
  * The mapper once had a default jurors' association (`hasManyThrough` over `round_user` and `users`) that only
  * the tests' set-up registered: every finder in the specs joined the two tables, production's didn't. On the
  * suite's stale statistics MariaDB read `round_user` by a scan with a join buffer and sorted the joined rows,
  * the round's TEXT columns with them, through an on-disk temporary table (15,973 of 74,134 calls in one profiled
  * run). Without a join a finder's `ORDER BY` is a filesort of `round` alone, never a temporary table.
  *
  * The first two examples catch a returning join (an association registered, a finder's statement with a
  * join). The third only shows that the single-table finders make no on-disk temporary table: on this spec's
  * few rows MariaDB plans even the joined `ORDER BY` without one, so it would not catch the join.
  *
  * `findAll()` is not among the finders: it maps every round of the fork, and another spec's round may have no
  * contest, which the mapper can't read (testing practices §2.1a). Its statement is `findAllBy`'s without the
  * `WHERE` (the same `defaultSelectQuery`), and the first example checks there is no association for either.
  */
class RoundSelectSpec extends ScopedDbSpec {

  /** The statements `body` runs on this thread, as ScalikeJDBC reports them. */
  private def statements[T](body: => T): (T, Seq[String]) = {
    val (result, seen) = Statements.onThread(body)
    (result, seen.map(_.sql))
  }

  private def diskTables(implicit s: DBSession): Long =
    sql"SHOW SESSION STATUS LIKE 'Created_tmp_disk_tables'".map(_.long(2)).single().getOrElse(0L)

  /** Three rounds of a contest with their TEXT columns set, each with three jurors in round_user, and a round
    * of another contest: the three rounds, the jurors and the contest's id.
    */
  private def rounds(): (Seq[Round], Seq[User], Long) = {
    val Seq(first, second) = newContests(2)
    implicit val contest: ContestJury = first
    // as stored: created_at in whole seconds, the directions trimmed (Round.detailText)
    val createdAt = ZonedDateTime.now.withNano(0)
    val rounds = (1 to 3).map(i =>
      TestData.insertRound(Round(None, i, Some(s"Round $i"), contest.getId, createdAt = createdAt,
        regions = Some("80,07"), monuments = Some("80-361-0001"),
        directions = Some(Seq.fill(20)("Look closely.").mkString(" ")),
        coordinatorNote = Some("Note"))))
    TestData.insertRound(Round(None, 1, Some("Other"), second.getId))
    val jurors = createUsers(1 to 3)(contest, AutoSession, implicitly)
    rounds.foreach(r => TestData.addRoundUsers(r, jurors.flatMap(u => RoundUser(r, u))))
    (rounds, jurors, contest.getId)
  }

  "the Round finders" should {

    "register no default association" in {
      (Round.defaultJoinDefinitions must beEmpty) and (Round.associations must beEmpty)
    }

    "read the round table alone, with the same rows whatever the round's jurors" in {
      val (created, jurors, contestId) = rounds()
      val ids = created.map(_.getId)
      val (found, ran) = statements {
        Seq(
          Round.findById(ids.head).toSeq,
          Round.findByContest(contestId),
          Round.findByContestIn(contestId)(AutoSession),
          Round.findByIds(contestId, ids),
          Round.findByIdsInAnyContest(ids),
          Round.findAllBy(sqls.eq(Round.r.contestId, contestId))
        )
      }
      val onRound = ran.filter(_.toLowerCase.contains(" from round r"))
      (onRound must haveSize(6)) and
        (onRound.filter(_.toLowerCase.contains("join")) must beEmpty) and
        (found.head === created.take(1)) and
        (found.tail.filterNot(_ == created) must beEmpty) and
        // the jurors are read by User, explicitly
        (ids.map(User.findRoundJurorsToView(_).map(_.getId)) === ids.map(_ => jurors.map(_.getId)))
    }

    "make no on-disk temporary table, reading round alone (not a check for a join: the first two are)" in {
      val (created, _, contestId) = rounds()
      // one connection: the status is the session's, and an example beside this one has connections of its own
      DB.readOnly { implicit s =>
        val before = diskTables
        Round.findById(created.head.getId)
        Round.findByContestIn(contestId)
        Round.findAllBy(sqls.eq(Round.r.contestId, contestId))
        diskTables - before === 0L
      }
    }
  }
}
