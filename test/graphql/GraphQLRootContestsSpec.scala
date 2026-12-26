package graphql

import db.scalikejdbc.User
import testkit.CleanTablesEachExample
import testkit.TestData
import testkit.{AppDbSpec, SerialGroup}

/** `POST /api/graphql`'s contests as root sees them: every contest of the database, a page of them by year with
  * their total count, read whole ([[GraphQLApiSpec]] has the other callers' examples).
  */
class GraphQLRootContestsSpec extends AppDbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "root's contests are every contest of the database, which it reads whole after emptying the tables"

  override protected def cleanTablesReason: String =
    "root's contests are every contest of the database, a page of them by year with their total count, which the examples read whole"

  import GraphQLApiFixture.{bearer, contestIds, json, meQuery, setUp, tokenOf, userId}

  "contests" should {
    val query = "{ contests { totalCount offset limit items { id name year country retired viewerRoles } } }"

    "list each caller's contests: their roles' contests, none retired or with an inactive role; root's all" in {
      testDbApp { app =>
        val f = setUp()
        contestIds(f.gql(app, query, as = Some(f.jurorEmail))) === Seq(f.first)
        contestIds(f.gql(app, query, as = Some(f.organizerEmail))) === Seq(f.first)
        contestIds(f.gql(app, query, as = Some(f.adminEmail))) === Seq(f.first, f.second) // the latest year first
        contestIds(f.gql(app, query, as = Some(f.outsiderEmail))) === Seq(f.second)
        contestIds(f.gql(app, query, as = Some(f.inactiveEmail))) === Nil
        contestIds(f.gql(app, query, as = Some(f.retiredEmail))) === Nil
        val root = f.gql(app, query, as = Some(f.rootEmail))
        contestIds(root) === Seq(f.first, f.retired, f.second)
        (json(root) \ "data" \ "contests" \ "items" \ 1 \ "retired").as[Boolean] must beTrue
        (json(root) \ "data" \ "contests" \ "items" \ 1 \ "viewerRoles").as[Seq[String]] === Nil

        val admin = json(f.gql(app, query, as = Some(f.adminEmail))) \ "data" \ "contests" \ "items"
        (admin \ 0 \ "viewerRoles").as[Seq[String]] === Seq("ADMIN")
        (admin \ 1 \ "viewerRoles").as[Seq[String]] === Seq("JURY")

        // root who is also a juror of the first contest (their current one): that role there only
        TestData.addMembership(userId(f.rootEmail), f.first, User.JURY_ROLE)
        val rootItems = json(f.gql(app, query, as = Some(f.rootEmail))) \ "data" \ "contests" \ "items"
        (rootItems \ 0 \ "viewerRoles").as[Seq[String]] === Seq("JURY")
        (rootItems \ 2 \ "viewerRoles").as[Seq[String]] === Nil
      }
    }
  }

  "a personal API token" should {
    "run queries, as its owner" in {
      testDbApp { app =>
        val f = setUp()
        val me = json(f.gql(app, meQuery, headers = Seq(bearer(tokenOf(f.jurorEmail))))) \ "data" \ "me"
        (me \ "id").as[String] === userId(f.jurorEmail).toString
        (me \ "authMethod").as[String] === "TOKEN"
        contestIds(f.gql(app, "{ contests { items { id } } }", headers = Seq(bearer(tokenOf(f.rootEmail))))) ===
          Seq(f.first, f.retired, f.second)
      }
    }

  }
}
