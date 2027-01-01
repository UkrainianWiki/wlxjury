package api

import db.scalikejdbc.ApiTokenJdbc
import scalikejdbc._
import services.ApiTokenService
import testkit.AppDbSpec
import testkit.LogCapture
import testkit.SerialGroup

import java.util.Base64

/** The API's refusals of tokens that are no token of the example's ([[ApiSpec]]'s other examples): their lines name
  * no id (a malformed token, a header that is not Bearer) and the check that random input logs no WARN reads every
  * line, so every thread's.
  */
class ApiRefusedTokenLogSpec extends AppDbSpec with ApiRequests with SerialGroup {
  override protected def serialReason: String =
    "asserts the unknown and malformed tokens' refusals, which name no id, and that no line of any logger shows a token"

  /** `f`'s result and the lines logged meanwhile, at any logger, the API's and the tokens' DEBUG lines included. */
  private def withLog[T](f: => T): (T, Seq[String]) = {
    val (result, events) = LogCapture.everyThread.all("api", "services.ApiTokenService")(f)
    (result, events.map(LogCapture.leveled))
  }

  "a refused token" should {
    "answer 401 when revoked, expired, malformed, unknown or not Bearer, changing nothing and never logged" in {
      testDbApp { app =>
        val w = setUp()
        val revoked = tokenOf(w.rootEmail)
        ApiTokenJdbc.revoke(tokenId(revoked), userId(w.rootEmail))
        val expired = tokenOf(w.rootEmail, Some(30))
        sql"UPDATE api_token SET expires_at = NOW(3) - INTERVAL 1 SECOND WHERE id = ${tokenId(expired)}".update.apply()
        val unknown = ApiTokenService.generate()
        val basic = Base64.getEncoder.encodeToString(s"${w.rootEmail}:secret".getBytes)
        val authorizations = Seq(
          s"Bearer $revoked", s"Bearer $expired", s"Bearer $unknown", "Bearer wlxj_short", "Bearer ", "Bearer",
          s"Basic $basic", s"Token $unknown"
        )
        val before = contestNames(w)
        val (_, lines) = withLog {
          forall(authorizations) { authorization =>
            forall(endpoints(w)) { request =>
              isUnauthorized(send(app, request, Seq(AUTHORIZATION -> authorization)))
            }
          }
          ()
        }
        contestNames(w) === before
        Seq(revoked, expired, unknown, basic).exists(t => lines.exists(_.contains(t))) must beFalse
        lines must contain("WARN api_token_refused reason=revoked tokenId=" + tokenId(revoked))
        lines must contain("WARN api_token_refused reason=expired tokenId=" + tokenId(expired))
        lines must contain("INFO api_token_refused reason=unknown prefix=\"" + unknown.take(11) + "\"")
        lines must contain("DEBUG api_token_refused reason=malformed")
        lines must contain("DEBUG api_auth_refused reason=not_bearer")
        // random input reaches neither WARN (it needs a real token's hash) nor the database
        lines.filter(line => line.startsWith("WARN") && line.contains("api_")).map(_.split(" tokenId=").head)
          .distinct.sorted === Seq("WARN api_token_refused reason=expired", "WARN api_token_refused reason=revoked")
        ApiTokenJdbc.findByUser(userId(w.rootEmail)).flatMap(_.lastUsedAt) must beEmpty
      }
    }
  }
}
