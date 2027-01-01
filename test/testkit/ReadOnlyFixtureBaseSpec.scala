package testkit

import controllers.Secured
import db.scalikejdbc.{Round, User}
import play.api.Application
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import play.api.test.Helpers._
import testkit.TestData._
import ua.org.wikimedia.wlx.jury.ContestJury

/** [[ReadOnlyFixtureSpec]] itself (testing practices §2.1b): its fixture built once for all the
  * examples, its pages read on the shared app without a cleanup, and the cleaning `testDbApp`
  * refused. The write check is [[WriteCheckSpec]]'s.
  */
class ReadOnlyFixtureBaseSpec extends ReadOnlyFixtureSpec[ReadOnlyFixtureBaseData.Fixture] {

  import ReadOnlyFixtureBaseData.Fixture

  private var builds = 0

  override protected def buildFixture(app: Application): Fixture = {
    builds += 1
    val contest = createContest()
    val organizer = createUser("Organizer", "organizer", contest.id)
    Fixture(contest, organizer, createRound(contest, 1, "Round 1"))
  }
  override protected def fixtureRows(f: Fixture): FixtureRows.Roots =
    FixtureRows.Roots(contests = Set(f.contest.getId))

  private def statPage(): Int = readApp { app =>
    status(route(app,
      FakeRequest(GET, s"/roundstat/${fixture.round.getId}")
        .withSession(Secured.UserName -> fixture.organizer.email).withCSRFToken)
      .get)
  }

  "a ReadOnlyFixtureSpec" should {

    "build its fixture before the first example" in {
      (builds === 1) and (statPage() === OK)
    }

    "keep it for the next example, unchanged, without building it again" in {
      (builds === 1) and (statPage() === OK) and
        (Round.findById(fixture.round.getId).flatMap(_.name) must beSome("Round 1"))
    }

    "refuse testDbApp, a writing spec's" in {
      testDbApp(_ => ()) must throwAn[UnsupportedOperationException](message = "builds its fixture once")
    }
  }
}

/** The fixture of [[ReadOnlyFixtureBaseSpec]]: a contest, its organizer and a round. */
private[testkit] object ReadOnlyFixtureBaseData {
  final case class Fixture(contest: ContestJury, organizer: User, round: Round)
}
