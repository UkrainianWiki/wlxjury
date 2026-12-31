package api

import db.scalikejdbc.{ApiTokenJdbc, ApiTokenScope, User}
import play.api.Application
import play.api.libs.json.JsValue
import play.api.mvc.Result
import play.api.mvc.request.RemoteConnection
import play.api.test.FakeRequest
import services.ApiTokenService
import testkit.AppDbSpecBase
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.ContestJury

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.duration.Duration

/** The example's world and its token requests, shared by [[ApiTokenScopeSpec]] and [[ApiTokenUnknownScopeSpec]]. */
trait ApiTokenScopeRequests { this: AppDbSpecBase =>

  /** What [[setUp]] built: two contests, root's and the first contest's admin's emails, and the name the writes give
    * (the example's own: other examples' contests stay, testing practices §2.1a).
    */
  protected final case class World(ten: ContestJury, twenty: ContestJury, rootEmail: String, adminEmail: String,
      name: String = Unique.name("Wiki Loves Earth"))

  protected def setUp(): World = {
    val Seq(ten, twenty) = newContests(2)
    val w = World(ten, twenty, Unique.email("root"), Unique.email("admin"))
    TestData.createAccount(User(w.rootEmail, w.rootEmail, isRoot = true))
    val admin = TestData.createAccount(User(w.adminEmail, w.adminEmail))
    TestData.addMembership(admin.getId, ten.getId, User.ADMIN_ROLE)
    w
  }

  protected def userId(email: String): Long = User.findByEmail(email).head.getId

  protected def tokenOf(email: String, scope: ApiTokenScope): String =
    TestData.createApiToken(userId(email), "diag", Some(90), scope = scope)

  protected def tokenId(token: String): Long = ApiTokenJdbc.findByHash(ApiTokenService.hash(token)).get.id

  protected def send(app: Application, method: String, path: String, token: String, headers: Seq[(String, String)] = Nil,
      from: Option[RemoteConnection] = None, body: Option[JsValue] = None): Future[Result] = {
    val base = FakeRequest(method, path).withHeaders((AUTHORIZATION -> s"Bearer $token") +: headers: _*)
    val request = from.fold(base)(base.withConnection)
    val result = body.fold(route(app, request).get)(b => route(app, request.withJsonBody(b)).get)
    Await.ready(result, Duration(30, "seconds"))
    result
  }
}
