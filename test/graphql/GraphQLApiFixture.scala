package graphql

import controllers.Secured
import db.scalikejdbc.{ApiTokenScope, Round, RoundUser, TestDb, User, UserContestJdbc}
import play.api.Application
import play.api.libs.json.{JsArray, JsObject, JsValue, Json}
import play.api.mvc.{Cookie, Result}
import play.api.test.FakeRequest
import play.api.test.Helpers._
import scalikejdbc._
import services.ApiTokenService
import testkit.TestData

import scala.concurrent.duration._
import scala.concurrent.{Await, Future}
import scala.jdk.CollectionConverters._

/** The contests, accounts and rounds that [[GraphQLApiSpec]] and [[GraphQLApiReadSpec]] query, and
  * their requests to `/api/graphql`.
  */
private[graphql] object GraphQLApiFixture extends TestDb {

  val rootEmail = "root@example.com"
  val adminEmail = "admin@example.com" // admin of 10, juror of 20
  val organizerEmail = "organizer@example.com" // organizer of 10
  val jurorEmail = "juror@example.com" // juror of 10
  val outsiderEmail = "outsider@example.com" // juror of 20 only
  val inactiveEmail = "inactive@example.com" // "no" role in 10
  val retiredEmail = "retired@example.com" // admin of 30, a retired contest

  case class Rounds(open10: Long, distributing10: Long, others10: Long, mine20: Long, others20: Long)

  /** Contests 10, 20 and 30 (retired); the accounts above; rounds: in 10 one the juror judges, one
    * being distributed that the juror is assigned to, one of another juror; in 20 one the admin
    * judges and one of nobody.
    */
  def setUp(): Rounds = {
    createContests(10, 20, 30)
    DB.autoCommit(implicit s => sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = 30".update.apply())
    def account(email: String, root: Boolean = false) =
      TestData.createAccount(User(email, email, password = Some(testkit.TestPasswords.secretHash), isRoot = root))
    account(rootEmail, root = true)
    val admin = account(adminEmail)
    UserContestJdbc.createMembership(admin.getId, 10, User.ADMIN_ROLE)
    UserContestJdbc.createMembership(admin.getId, 20, User.JURY_ROLE)
    UserContestJdbc.createMembership(account(organizerEmail).getId, 10, "organizer")
    val juror = account(jurorEmail)
    UserContestJdbc.createMembership(juror.getId, 10, User.JURY_ROLE)
    val outsider = account(outsiderEmail)
    UserContestJdbc.createMembership(outsider.getId, 20, User.JURY_ROLE)
    UserContestJdbc.createMembership(account(inactiveEmail).getId, 10, User.NO_ROLE)
    UserContestJdbc.createMembership(account(retiredEmail).getId, 30, User.ADMIN_ROLE)

    def round(contest: Long, number: Long, jurors: Seq[User], distributing: Boolean = false) = {
      val r = Round.create(Round(None, number, Some(s"round $number of $contest"), contest, active = !distributing,
        distributing = distributing))
      r.addUsers(jurors.map(j => RoundUser(r.getId, j.getId, "jury", active = true)))
      if (distributing) DB.autoCommit(implicit s =>
        sql"UPDATE round SET distributing = 1 WHERE id = ${r.getId}".update.apply())
      r.getId
    }
    Rounds(
      open10 = round(10, 1, Seq(juror)),
      distributing10 = round(10, 2, Seq(juror), distributing = true),
      others10 = round(10, 3, Nil),
      mine20 = round(20, 1, Seq(admin)),
      others20 = round(20, 2, Seq(outsider))
    )
  }

  def userId(email: String): Long = User.findByEmail(email).head.getId

  def tokenOf(email: String, scope: ApiTokenScope = ApiTokenScope.Full): String =
    ApiTokenService.create(userId(email), "cli", Some(90), scope = scope)

  def bearer(token: String): (String, String) = AUTHORIZATION -> s"Bearer $token"

  def signedIn(email: String, contest: Long = 10): Seq[(String, String)] =
    Seq(Secured.UserName -> email, Secured.CurrentContestId -> contest.toString)

  /** A POST of `body` (JSON) to `/api/graphql`, with the headers, session and cookies. */
  def postJson(app: Application, body: JsValue, headers: Seq[(String, String)] = Nil,
      session: Seq[(String, String)] = Nil, cookies: Seq[Cookie] = Nil): Future[Result] =
    route(app,
      FakeRequest(POST, "/api/graphql").withHeaders(headers: _*).withSession(session: _*)
        .withCookies(cookies: _*).withJsonBody(body))
      .get

  def gql(app: Application, query: String, as: Option[String] = None, headers: Seq[(String, String)] = Nil,
      variables: JsObject = Json.obj()): Future[Result] =
    postJson(app, Json.obj("query" -> query, "variables" -> variables), headers, as.toSeq.flatMap(signedIn(_)))

  def json(result: Future[Result]): JsValue = contentAsJson(result)

  def errors(result: Future[Result]): Seq[JsValue] =
    (json(result) \ "errors").asOpt[JsArray].fold(Seq.empty[JsValue])(_.value.toSeq)

  def codes(result: Future[Result]): Seq[String] = errors(result).map(e => (e \ "extensions" \ "code").as[String])

  def messages(result: Future[Result]): Seq[String] = errors(result).map(e => (e \ "message").as[String])

  def ready(result: Future[Result]): Future[Result] = {
    Await.ready(result, 30.seconds)
    result
  }

  def logger(name: String) =
    org.slf4j.LoggerFactory.getLogger(name).asInstanceOf[ch.qos.logback.classic.Logger]

  /** `f`'s result and the `security.authz` lines logged meanwhile. */
  def withAuthzLog[T](f: => T): (T, Seq[String]) = {
    val authz = logger("security.authz")
    val appender = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]
    appender.start()
    authz.addAppender(appender)
    try {
      val result = f
      (result, appender.list.asScala.toSeq.map(e => s"${e.getLevel} ${e.getFormattedMessage}"))
    } finally authz.detachAppender(appender)
  }

  def ids(values: JsValue): Seq[Long] = values.as[Seq[JsObject]].map(o => (o \ "id").as[String].toLong)

  def contestIds(result: Future[Result]): Seq[Long] = ids((json(result) \ "data" \ "contests" \ "items").get)

  def roundIds(result: Future[Result], alias: String = "contest"): Seq[Long] =
    ids((json(result) \ "data" \ alias \ "rounds").get)

  val meQuery = "{ me { id fullname email isRoot currentContestId authMethod } }"

  /** A contest's rounds, asked by `contest(id)`. */
  val contestRoundsQuery =
    "query C($id: ID!) { contest(id: $id) { id name rounds { id number title status kind inReview } } }"

  def ask(app: Application, email: String, id: String): Future[Result] =
    gql(app, contestRoundsQuery, as = Some(email), variables = Json.obj("id" -> id))
}
