package api

import controllers.Secured
import db.scalikejdbc.{ApiTokenJdbc, ContestJuryJdbc, User}
import play.api.Application
import play.api.libs.json.{JsValue, Json}
import play.api.mvc.{Cookie, Result}
import play.api.test.FakeRequest
import scalikejdbc._
import services.ApiTokenService
import testkit.AppDbSpecBase
import testkit.TestData
import testkit.TestPasswords
import testkit.Unique
import ua.org.wikimedia.wlx.jury.ContestJury

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.duration.Duration

/** The API's requests and the example's world: its contests, accounts and tokens, each the example's own
  * ([[ApiSpec]], [[ApiRefusedTokenLogSpec]]).
  */
trait ApiRequests extends JsonFormat { this: AppDbSpecBase =>

  /** What [[setUp]] built: the two contests, the accounts' emails and the name of the contests the example
    * creates through the API, each the example's own.
    */
  protected final case class World(ten: ContestJury, twenty: ContestJury, rootEmail: String, adminEmail: String,
      jurorEmail: String, name: String) {

    /** The contest the example creates through the API. */
    def newContest: ContestJury = ContestJury(None, name, 2026, "Ukraine", images = None)
  }

  /** Two contests; root (no contest), an admin of the first who is not root and a juror of the first. */
  protected def setUp(): World = {
    val Seq(ten, twenty) = newContests(2)
    val w = World(ten, twenty, Unique.email("root"), Unique.email("admin"), Unique.email("juror"),
      Unique.name("Wiki Loves Earth"))
    TestData.createAccount(User(w.rootEmail, w.rootEmail, password = Some(TestPasswords.secretHash), isRoot = true))
    val admin = TestData.createAccount(User(w.adminEmail, w.adminEmail, password = Some(TestPasswords.secretHash)))
    TestData.addMembership(admin.getId, ten.getId, User.ADMIN_ROLE)
    val juror = TestData.createAccount(User(w.jurorEmail, w.jurorEmail, password = Some(TestPasswords.secretHash)))
    TestData.addMembership(juror.getId, ten.getId, User.JURY_ROLE)
    w
  }

  protected def userId(email: String): Long = User.findByEmail(email).head.getId

  protected def tokenOf(email: String, expiresInDays: Option[Int] = Some(90)): String =
    TestData.createApiToken(userId(email), "cli", expiresInDays)

  protected def tokenId(token: String): Long = ApiTokenJdbc.findByHash(ApiTokenService.hash(token)).get.id

  protected def bearer(token: String): (String, String) = AUTHORIZATION -> s"Bearer $token"

  /** The names of the example's contests: its two, and those named after [[World.name]] (other examples' rows stay,
    * testing practices §2.1a).
    */
  protected def contestNames(w: World): Seq[String] =
    ContestJuryJdbc.findAllBy(
      sqls"id IN (${w.ten.getId}, ${w.twenty.getId}) OR name = ${w.name} OR name LIKE ${w.name + " %"}")
      .map(_.name).sorted

  /** A request: its method, path and JSON body. */
  protected case class Req(method: String, path: String, body: Option[JsValue] = None)

  /** The four endpoints, on the world's first contest; create and update would change the contests if let in. */
  protected def endpoints(w: World): Seq[Req] = Seq(
    Req(GET, "/api/contests"),
    Req(GET, s"/api/contests/${w.ten.getId}"),
    Req(POST, "/api/contests", Some(Json.toJson(w.newContest))),
    Req(PUT, "/api/contests", Some(Json.toJson(ContestJury(w.ten.id, "renamed", 2026, "Ukraine", images = None))))
  )

  /** `req` with the headers and cookies, signed in as `as` (in `contest`) if given, with
    * `session` too. A FakeRequest's session and cookies are attributes: a `Cookie` header
    * alone is not read as cookies.
    */
  protected def send(app: Application, req: Req, headers: Seq[(String, String)] = Nil, as: Option[String] = None,
      session: Seq[(String, String)] = Nil, cookies: Seq[Cookie] = Nil, contest: Long = 0L): Future[Result] = {
    val signedIn = as.toSeq.flatMap(email => Seq(Secured.UserName -> email, Secured.CurrentContestId -> contest.toString))
    val request = FakeRequest(req.method, req.path).withHeaders(headers: _*).withSession(signedIn ++ session: _*)
      .withCookies(cookies: _*)
    req.body.fold(route(app, request).get)(body => route(app, request.withJsonBody(body)).get)
  }

  protected def json(result: Future[Result]): JsValue = contentAsJson(result)

  protected def isUnauthorized(result: Future[Result]) = {
    status(result) === UNAUTHORIZED
    header(WWW_AUTHENTICATE, result) === Some("Bearer")
    json(result) === Json.obj("error" -> "unauthenticated")
  }

  /** The result, done, so that the lines it logs are captured. */
  protected def done(result: Future[Result]): Future[Result] = {
    Await.ready(result, Duration(30, "seconds"))
    result
  }
}
