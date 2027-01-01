package db.scalikejdbc
package round

import scalikejdbc.sqls
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.ContestJury

/** `TestData.addRoundUsers` commits in a transaction of its own, so the example's data is committed: a
  * [[testkit.ScopedDbSpec]], its rounds those of its own contest.
  */
class RoundUsersSpec extends ScopedDbSpec {

  stopOnFail

  "round users" should {
    "assign round to jurors" in {
      implicit val contest: ContestJury = TestData.insertContest("WLE", 2015, "Ukraine")

      val round1 = TestData.insertRound(Round(None, 1, Some("Round 1"), contest.getId))
      val round2 = TestData.insertRound(Round(None, 2, Some("Round 2"), contest.getId))

      val jurorActive =
        TestData.createAccount(User("activeJuror", Unique.email("email1"), None, Set("jury"), contestId = contest.id))
      val jurorNonActive =
        TestData.createAccount(User("nonActiveJuror", Unique.email("email2"), None, Set("jury"), contestId = contest.id))
      val organiser =
        TestData.createAccount(User("organiser", Unique.email("email3"), None, Set("jury"), contestId = contest.id))

      val none =
        (User.findRoundJurorsToView(round1.getId) === Nil) and (User.findRoundJurorsToView(round2.getId) === Nil)

      val roundUsers = Seq(
        RoundUser(round1, jurorActive),
        RoundUser(round1, jurorNonActive).map(_.copy(active = false)),
        RoundUser(round1, organiser)
      ).flatten

      TestData.addRoundUsers(round1, roundUsers)

      none and eventually {
        // the example's rounds' rows, read by them: other examples' rows stay (testing practices §2.1a); in no order
        // (the join table's mapper reads them by the index the filter takes)
        (RoundUser.findAllBy(sqls.in(RoundUser.defaultAlias.roundId, Seq(round1.getId, round2.getId))) must
          containTheSameElementsAs(roundUsers)) and
          // the round's assigned accounts, active or not, read explicitly (the Round mapper joins nothing)
          (User.findRoundJurorsToView(round1.getId).map(_.fullname) ===
            Seq(jurorActive, jurorNonActive, organiser).map(_.fullname))
      }
    }
  }

}
