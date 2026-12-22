package api

import db.scalikejdbc.AccountJoinJdbc
import db.scalikejdbc.{ApiTokenJdbc, ApiTokenScope, User}
import play.api.libs.json.Json
import play.api.test.FakeRequest
import scalikejdbc._
import services.ApiTokenService
import testkit.AppDbSpec
import testkit.LogCapture
import testkit.SerialGroup
import testkit.TestData
import testkit.Unique

/** An account an account join retires (J-2) is refused on the API as it is on the session path:
  * its tokens, of either scope, get 401 on a REST endpoint and on `/api/graphql`, the refusal is
  * logged by token id (never the value), nothing is recorded as a use, and a normal account is
  * not affected.
  */
class ApiTokenRetiringSpec extends AppDbSpec with SerialGroup {

  override protected def serialReason: String =
    "counts the api_token_refused lines, which name a token's id and no account, on the app's threads"

  /** What [[setUp]] built: a contest, and root's and the retiring account's emails. */
  private final case class World(contestId: Long, rootEmail: String, retiringEmail: String)

  private def setUp(): World = {
    val w = World(newContest().getId, Unique.email("root"), Unique.email("retiring"))
    TestData.createAccount(User(w.rootEmail, w.rootEmail, isRoot = true))
    TestData.createAccount(User(w.retiringEmail, w.retiringEmail, isRoot = true))
    w
  }

  private def userId(email: String): Long = User.findByEmail(email).head.getId

  private def tokenOf(email: String, scope: ApiTokenScope = ApiTokenScope.Full): String =
    TestData.createApiToken(userId(email), "cli", Some(90), scope = scope)

  /** A running join of root's account (kept) with the retiring one (joined). */
  private def holdJoin(w: World): Unit =
    sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key, status, params, state)
          VALUES (${AccountJoinJdbc.Kind}, ${w.contestId}, 'user', ${userId(w.rootEmail)}, ${"join-test" + Unique.tag()},
            'running',
            ${s"""{"joinedId": ${userId(w.retiringEmail)}}"""}, '{}')""".update()

  private def tokenId(token: String): Long = ApiTokenJdbc.findByHash(ApiTokenService.hash(token)).get.id

  "a token of an account an account join retires" should {

    "be refused with 401 on REST and GraphQL, both scopes, logged by id; a normal account's token works" in {
      testDbApp { app =>
        val w = setUp()
        val full = tokenOf(w.retiringEmail)
        val local = tokenOf(w.retiringEmail, ApiTokenScope.LocalRead)
        val normal = tokenOf(w.rootEmail)
        def rest(t: String) =
          route(app, FakeRequest(GET, "/api/contests").withHeaders(AUTHORIZATION -> s"Bearer $t")).get
        def gql(t: String) = route(app,
          FakeRequest(POST, "/api/graphql").withHeaders(AUTHORIZATION -> s"Bearer $t")
            .withJsonBody(Json.obj("query" -> "{ me { id } }")))
          .get
        status(rest(full)) === OK
        status(gql(full)) === OK

        holdJoin(w)
        val (results, logs) = LogCapture.everyThread("services.ApiTokenService") {
          Seq(rest(full), rest(local), gql(full), gql(local)).map(status(_))
        }
        results === Seq(UNAUTHORIZED, UNAUTHORIZED, UNAUTHORIZED, UNAUTHORIZED)
        val lines = logs("services.ApiTokenService")
        lines.count(_.contains("reason=account_retiring")) === 4
        lines.exists(_.contains(s"tokenId=${tokenId(full)}")) must beTrue
        lines.exists(_.contains(s"tokenId=${tokenId(local)}")) must beTrue
        lines.mkString("\n") must not(contain(full))
        lines.mkString("\n") must not(contain(local))
        ApiTokenService.authenticate(full) must beNone

        // the kept account (root's, holding the join) and unrelated accounts are not the retiring one
        status(rest(normal)) === OK
        status(gql(normal)) === OK
      }
    }
  }
}
