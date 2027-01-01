package controllers
package account.members

import org.apache.pekko.stream.Materializer
import play.api.test._
import scalikejdbc._
import services.AddFromContest
import testkit.AppDbSpec
import testkit.CleanTablesEachExample
import testkit.Fixtures.verifiedRoot
import testkit.SerialGroup
import testkit.SignIn.sessionFor

/** Root's sources for "Add people from another of your contests" ([[AddFromContest]]): every other contest of the
  * database, so none once every other is retired, which only a database of the example's own contests lets it do.
  * The rest of the feature, on the example's own contests: [[AddFromContestSpec]].
  */
class AddFromContestRootSpec extends AppDbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "empties the tables before each example (CleanTablesEachExample)"

  override protected def cleanTablesReason: String =
    "root's sources are every other contest of the database: the example needs them all retired, which only its own can be"

  "who may add people from another contest [A-30]" should {

    "offer root no link where every other contest is retired, as the list of sources is then empty" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val Seq(contestId, otherId, thirdId) = newContests(3).map(_.getId)
        val root = verifiedRoot()
        def linked() = contentAsString(route(app,
          FakeRequest(GET, s"/admin/users?contestId=$contestId").withSession(sessionFor(root, Some(contestId)): _*)).get)
          .contains("add-from-link")
        linked() must beTrue
        sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = $otherId".update.apply()
        // one other contest not retired: still a source
        linked() must beTrue
        AddFromContest.hasSources(root, contestId) must beTrue
        sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = $thirdId".update.apply()
        (linked() must beFalse) and (AddFromContest.hasSources(root, contestId) must beFalse) and
          (AddFromContest.sources(root, contestId) must beEmpty)
      }
    }
  }
}
