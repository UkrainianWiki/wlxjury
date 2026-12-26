package graphql

import db.scalikejdbc.SharedTestDb
import scalikejdbc._
import testkit.{AppDbSpec, SerialGroup}

import scala.concurrent.duration._

/** `POST /api/graphql`'s timeout, on an app of its own with a timeout of a second: a run held up past it by a
  * table another connection locks ([[GraphQLApiSpec]] has the endpoint's other examples).
  */
class GraphQLTimeoutSpec extends AppDbSpec with SerialGroup {
  override protected def serialReason: String =
    "locks the round table, builds and stops a Play app of its own and empties the tables inside an example"

  import GraphQLApiFixture.{bearer, errors, messages, roundIds, setUp, tokenOf, userId}

  "the endpoint's timeout" should {
    implicit val cfg: Map[String, String] = Map("wlxjury.graphql.timeout" -> "1 second")

    "answer a run held up past it with a referenced timeout, the run's slot freed when it ends" in {
      SharedTestDb.init()
      SharedTestDb.truncateAll()
      testDbApp { app =>
        val f = setUp()
        val token = tokenOf(f.rootEmail)
        val controller = app.injector.instanceOf[GraphQLController]
        controller.settings.timeout === 1.second
        // another connection holds the round table: the run's read of the rounds waits for it
        val lock = ConnectionPool.borrow()
        val held = try {
          lock.createStatement().execute("LOCK TABLES round WRITE")
          val result = f.gql(app, s"{ contest(id: ${f.first}) { rounds { id } } }", headers = Seq(bearer(token)))
          status(result) === OK
          messages(result) === Seq("timeout")
          (errors(result).head \ "extensions" \ "reference").as[String] must beMatching("[0-9a-f]{8}")
          controller.inFlight.inFlight(userId(f.rootEmail)) === 1
        } finally {
          lock.createStatement().execute("UNLOCK TABLES")
          lock.close()
        }
        val deadline = 15.seconds.fromNow
        while (controller.inFlight.inFlight(userId(f.rootEmail)) > 0 && deadline.hasTimeLeft()) Thread.sleep(50)
        controller.inFlight.inFlight(userId(f.rootEmail)) === 0
        roundIds(
          f.gql(app, s"{ contest(id: ${f.first}) { rounds { id } } }", headers = Seq(bearer(token)))) must haveSize(3)
        held
      }
    }
  }
}
