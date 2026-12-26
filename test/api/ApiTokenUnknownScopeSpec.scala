package api

import controllers.Secured
import db.scalikejdbc.{ApiTokenJdbc, ApiTokenScope}
import play.api.test.FakeRequest
import scalikejdbc._
import testkit.LogCapture
import testkit.{AppDbSpec, SerialGroup}

/** A token whose stored scope this release doesn't know (a newer release's, after a backout): refused, never taken
  * as full. V110's CHECK is dropped for the example and put back after. [[ApiTokenScopeSpec]] has the known scopes.
  */
class ApiTokenUnknownScopeSpec extends AppDbSpec with JsonFormat with ApiTokenScopeRequests with SerialGroup {
  override protected def serialReason: String =
    "drops and adds back api_token's CHECK constraint (DDL) and captures every thread's lines"

  "a token whose stored scope this release doesn't know" should {
    "be refused (401, api_token_refused reason=unknown_scope), never taken as full, and listed as unknown" in {
      testDbApp { app =>
        val w = setUp()
        val token = tokenOf(w.rootEmail, ApiTokenScope.LocalRead)
        val id = tokenId(token)
        // a newer release's value, after a backout: V110's CHECK dropped for the test, put back after
        try {
          sql"ALTER TABLE api_token DROP CONSTRAINT api_token_scope_chk".execute.apply()
          sql"UPDATE api_token SET scope = 'future' WHERE id = $id".update.apply()
          val (result, logs) = LogCapture.everyThread("services.ApiTokenService")(send(app, GET, "/api/contests", token))
          status(result) === UNAUTHORIZED
          logs("services.ApiTokenService") must contain(s"api_token_refused reason=unknown_scope tokenId=$id")
          ApiTokenJdbc.find(id).map(_.scope) === Some(None)
          val page = route(app,
            FakeRequest(GET, s"/users/edit/${userId(w.rootEmail)}")
              .withSession(Secured.UserName -> w.rootEmail))
            .get
          status(page) === OK
          contentAsString(page) must contain("<td>Unknown (refused)</td>")
        } finally {
          sql"UPDATE api_token SET scope = 'full' WHERE BINARY scope NOT IN ('full', 'local_read')".update.apply()
          sql"""ALTER TABLE api_token DROP CONSTRAINT IF EXISTS api_token_scope_chk,
                ADD CONSTRAINT api_token_scope_chk CHECK (BINARY scope IN ('full', 'local_read'))""".execute.apply()
        }
      }
    }
  }
}
