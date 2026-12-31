package api

import controllers.Secured
import db.scalikejdbc.{ApiTokenJdbc, ApiTokenScope, ContestJuryJdbc}
import play.api.libs.json.{JsValue, Json}
import play.api.mvc.Result
import play.api.mvc.request.RemoteConnection
import play.api.test.FakeRequest
import scalikejdbc._
import services.ApiTokenService
import testkit.LogCapture
import testkit.ScopedAppDbSpec
import ua.org.wikimedia.wlx.jury.ContestJury

import scala.concurrent.Future

/** The read-only, server-only token scope (support diagnostics plan §3.4, §7, DG3; D-1b): such a
  * token is taken on a GET from the server itself only. On any other method, from a remote
  * address, or with a forwarding header (a request through Apache) it is refused with 403 and an
  * `authorization_denied` line on `security.authz` that names the reason and the token by id,
  * never its value, and nothing changes. A full token (every token before V110) is not limited.
  * The FakeRequest's address is 127.0.0.1 unless set. A token whose stored scope this release doesn't know is
  * [[ApiTokenUnknownScopeSpec]]'s (the serial group, testing practices §2.7).
  */
class ApiTokenScopeSpec extends ScopedAppDbSpec with JsonFormat with ApiTokenScopeRequests {

  private val remote = RemoteConnection("203.0.113.9", secure = false, clientCertificateChain = None)

  /** The names of the example's contests and of any contest a write of its could have named, read by those ids and
    * names.
    */
  private def contestNames(w: World): Seq[String] =
    ContestJuryJdbc.findAllBy(
      sqls"id IN (${w.ten.getId}, ${w.twenty.getId}) OR name = ${w.name} OR name = ${w.name + " renamed"}")
      .map(_.name).sorted

  private def writes(w: World): Seq[(String, JsValue)] = Seq(
    POST -> Json.toJson(ContestJury(None, w.name, 2026, "Ukraine", images = None)),
    PUT -> Json.toJson(ContestJury(w.ten.id, s"${w.name} renamed", 2026, "Ukraine", images = None))
  )

  /** The 403 and its one denial line, with the reason, the token's id and scope, never its value: every thread's
    * lines, read by the denial's reference, the token and its display prefix, the example's own
    * ([[LogCapture.byValues]]).
    */
  private def refused(result: Future[Result], lines: LogCapture.NamingLines, token: String, reason: String,
      from: String = "127.0.0.1") = {
    status(result) === FORBIDDEN
    val body = contentAsJson(result)
    (body \ "error").as[String] === "forbidden"
    val reference = (body \ "reference").as[String]
    val line = lines.naming(s"ref=$reference")
    line must haveSize(1)
    line.head must startWith("WARN authorization_denied")
    line.head must contain(s"reason=$reason")
    line.head must contain(s"auth=token tokenId=${tokenId(token)} scope=local_read remote=" + "\"" + from + "\"")
    // the token, and its display prefix as the token pages show it: each form the code could write
    lines.naming(token, ApiTokenService.displayPrefix(token)) must beEmpty
  }

  "a read-only, server-only token" should {

    "read on GET from the server itself, as its account may" in {
      testDbApp { app =>
        val w = setUp()
        val token = tokenOf(w.rootEmail, ApiTokenScope.LocalRead)
        val list = send(app, GET, "/api/contests", token)
        status(list) === OK
        contentAsJson(list).as[Seq[ContestJury]].flatMap(_.id) must contain(allOf(w.ten.getId, w.twenty.getId))
        status(send(app, GET, s"/api/contests/${w.ten.getId}", token)) === OK
        // its account's permission still decides: an admin of the first contest is not root
        status(send(app, GET, "/api/contests", tokenOf(w.adminEmail, ApiTokenScope.LocalRead))) === FORBIDDEN
      }
    }

    "be refused on POST and PUT, from the server itself too, changing nothing" in {
      testDbApp { app =>
        val w = setUp()
        val before = contestNames(w)
        val token = tokenOf(w.rootEmail, ApiTokenScope.LocalRead)
        forall(writes(w)) { case (method, body) =>
          val (result, logs) =
            LogCapture.byValues.lines("security.authz")(send(app, method, "/api/contests", token, body = Some(body)))
          refused(result, logs, token, "token_read_only")
        }
        // and from a remote address, the method checked first
        val (result, logs) = LogCapture.byValues.lines("security.authz")(
          send(app, PUT, "/api/contests", token, from = Some(remote), body = Some(writes(w)(1)._2)))
        refused(result, logs, token, "token_read_only", from = "203.0.113.9")
        contestNames(w) === before
      }
    }

    "be refused from a remote address" in {
      testDbApp { app =>
        val w = setUp()
        val token = tokenOf(w.rootEmail, ApiTokenScope.LocalRead)
        forall(Seq("/api/contests", s"/api/contests/${w.ten.getId}", s"/api/contests/${w.ten.getId}/health",
          "/api/diagnostics/recent")) { path =>
          val (result, logs) =
            LogCapture.byValues.lines("security.authz")(send(app, GET, path, token, from = Some(remote)))
          refused(result, logs, token, "token_not_local", from = "203.0.113.9")
          contentAsString(result) must not(contain(w.ten.name))
        }
        // IPv6 loopback is the server itself
        val v6 = RemoteConnection("::1", secure = false, clientCertificateChain = None)
        status(send(app, GET, "/api/contests", token, from = Some(v6))) === OK
      }
    }

    "be refused through a proxy: any forwarding header, from loopback, whatever its value" in {
      testDbApp { app =>
        val w = setUp()
        val token = tokenOf(w.rootEmail, ApiTokenScope.LocalRead)
        val forwarded = Seq(
          "X-Forwarded-For" -> "203.0.113.9",
          "X-Forwarded-For" -> "127.0.0.1",
          "X-Forwarded-For" -> "",
          "Forwarded" -> "for=203.0.113.9",
          "forwarded" -> "for=127.0.0.1",
          "X-Forwarded-Host" -> "jury.example.org",
          "X-Forwarded-Server" -> "jury.example.org"
        )
        forall(forwarded) { header =>
          val (result, logs) =
            LogCapture.byValues.lines("security.authz")(send(app, GET, "/api/contests", token, Seq(header)))
          refused(result, logs, token, "token_not_local")
        }
      }
    }
  }

  "a full token" should {
    "keep working as before: writes, a remote address and forwarding headers" in {
      testDbApp { app =>
        val w = setUp()
        val token = tokenOf(w.rootEmail, ApiTokenScope.Full)
        status(
          send(app, GET, "/api/contests", token, Seq("X-Forwarded-For" -> "203.0.113.9"), from = Some(remote))) === OK
        status(send(app, POST, "/api/contests", token, from = Some(remote), body = Some(writes(w).head._2))) === OK
        contestNames(w) must contain(w.name)
        ApiTokenJdbc.find(tokenId(token)).flatMap(_.scope) must beSome(ApiTokenScope.Full: ApiTokenScope)
      }
    }
  }

  "the session" should {
    "not be limited by the token scope" in {
      testDbApp { app =>
        val w = setUp()
        val request = FakeRequest(GET, "/api/contests").withSession(Secured.UserName -> w.rootEmail)
          .withConnection(remote).withHeaders("X-Forwarded-For" -> "203.0.113.9")
        status(route(app, request).get) === OK
      }
    }
  }

  "the scope check" should {
    "refuse a read-only token on an endpoint not on the allowlist, even a GET from the server itself" in {
      val request = FakeRequest(GET, "/api/contests")
      val readOnly = ApiAuth.ByToken(1L, ApiTokenScope.LocalRead)
      ApiAuth.scopeRefusal(readOnly, request, "listContests") must beNone
      ApiAuth.scopeRefusal(readOnly, request, "someNewEndpoint") must beSome("token_endpoint")
      ApiAuth.scopeRefusal(readOnly, request, "createContest") must beSome("token_endpoint")
      ApiAuth.scopeRefusal(ApiAuth.ByToken(1L), request, "someNewEndpoint") must beNone
      ApiAuth.scopeRefusal(ApiAuth.BySession, request, "someNewEndpoint") must beNone
    }
  }

  "a scope" should {
    "be read exactly as stored, an unknown value known as none" in {
      ApiTokenScope.find("full") must beSome(ApiTokenScope.Full: ApiTokenScope)
      ApiTokenScope.find("local_read") must beSome(ApiTokenScope.LocalRead: ApiTokenScope)
      ApiTokenScope.find("Full") must beNone
      ApiTokenScope.find(" local_read") must beNone
      ApiTokenScope.find("") must beNone
    }
  }
}
