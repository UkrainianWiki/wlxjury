package db.scalikejdbc
package round

import org.intracer.wmua.ContestJury
import org.specs2.mutable.Specification
import org.specs2.specification.{AfterAll, BeforeAll}

class RoundUsersSpec
    extends Specification
    with PlayTestDb
    with BeforeAll
    with AfterAll {

  sequential
  stopOnFail

  override def beforeAll(): Unit = startPlayApp()
  override def afterAll(): Unit  = stopPlayApp()

  "round users" should {
    "assign round to jurors" in {
      implicit val contest: ContestJury = contestDao.create(None, "WLE", 2015, "Ukraine")

      val round1 = roundDao.create(Round(None, 1, Some("Round 1"), 10))
      val round2 = roundDao.create(Round(None, 2, Some("Round 2"), 10))

      val jurorActive = userDao.create(User("activeJuror", "email1", None, Set("jury"), contestId = contest.id))
      val jurorNonActive = userDao.create(User("nonActiveJuror", "email2", None, Set("jury"), contestId = contest.id))
      val organiser = userDao.create(User("organiser", "email3", None, Set("jury"), contestId = contest.id))

      User.findRoundJurorsToView(round1.getId) === Nil
      User.findRoundJurorsToView(round2.getId) === Nil

      val roundUsers = Seq(
        RoundUser(round1, jurorActive),
        RoundUser(round1, jurorNonActive).map(_.copy(active = false)),
        RoundUser(round1, organiser)
      ).flatten

      round1.addUsers(roundUsers)

      eventually {
        RoundUser.findAll() === roundUsers

        // the round's assigned accounts, active or not, read explicitly (the Round mapper joins nothing)
        User.findRoundJurorsToView(round1.getId).map(_.fullname) ===
          Seq(jurorActive, jurorNonActive, organiser).map(_.fullname)
      }
    }
  }

}
