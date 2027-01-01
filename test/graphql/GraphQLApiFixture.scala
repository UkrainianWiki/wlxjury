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
import testkit.AppRequests
import testkit.AppRequests.route
import testkit.LogCapture
import testkit.TestData
import testkit.TestPasswords
import testkit.Unique

import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

/** The contests, accounts and rounds that [[GraphQLApiSpec]], [[GraphQLApiReadSpec]], [[GraphQLRootContestsSpec]]
  * and [[GraphQLTimeoutSpec]] query, and their requests to `/api/graphql`.
  */
private[graphql] object GraphQLApiFixture extends TestDb {

  // the fixture's reads, as the specs' bases' session (testkit.DbSpec)
  private implicit val s: DBSession = AutoSession

  /** The contests, accounts and rounds [[setUp]] made, with the requests signed in to the first contest. The
    * contests are of the years 2030, 2010 and 2020, an order against their ids (the latest year listed
    * first, so a list by id would not pass); the emails are the example's
    * own ([[Unique.email]]).
    *
    * @param first the contest the session is in: its admin, organizer, juror and inactive member
    * @param second the contest where the first's admin is a juror, the outsider's only one
    * @param retired a retired contest, of its own admin
    */
  case class Fixture(first: Long, second: Long, retired: Long, rootEmail: String, adminEmail: String,
      organizerEmail: String, jurorEmail: String, outsiderEmail: String, inactiveEmail: String, retiredEmail: String,
      rounds: Rounds) {

    def signedIn(email: String, contest: Long = first): Seq[(String, String)] =
      Seq(Secured.UserName -> email, Secured.CurrentContestId -> contest.toString)

    def gql(app: Application, query: String, as: Option[String] = None, headers: Seq[(String, String)] = Nil,
        variables: JsObject = Json.obj())(implicit requests: AppRequests): Future[Result] =
      postJson(app, Json.obj("query" -> query, "variables" -> variables), headers, as.toSeq.flatMap(signedIn(_)))

    def ask(app: Application, email: String, id: String)(implicit requests: AppRequests): Future[Result] =
      gql(app, contestRoundsQuery, as = Some(email), variables = Json.obj("id" -> id))
  }

  /** In the first contest: one the juror judges, one being distributed that the juror is assigned to, one of
    * another juror; in the second: one the admin judges and one of nobody.
    */
  case class Rounds(open: Long, distributing: Long, others: Long, mineSecond: Long, othersSecond: Long)

  /** The three contests (the third retired), with the ids the database assigns; the accounts: root, the first's
    * admin (a juror of the second), its organizer, juror and inactive ("no" role) member, the outsider (a juror of
    * the second only) and the retired contest's admin; the rounds ([[Rounds]]).
    */
  def setUp(): Fixture = {
    def contest(year: Int) = {
      val c = TestData.insertContest(s"contest${Unique.tag()}", year, TestDb.Country)
      TestDb.setSource(c.getId, Some(s"Images from ${c.name}"))
      c.getId
    }
    val Seq(first, second, retired) = Seq(2030, 2010, 2020).map(contest)
    DB.autoCommit(implicit s => sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = $retired".update.apply())
    def account(name: String, root: Boolean = false) = {
      val email = Unique.email(name)
      TestData.createAccount(User(email, email, password = Some(TestPasswords.secretHash), isRoot = root))
    }
    val root = account("root", root = true)
    val admin = account("admin")
    TestData.addMembership(admin.getId, first, User.ADMIN_ROLE)
    TestData.addMembership(admin.getId, second, User.JURY_ROLE)
    val organizer = account("organizer")
    TestData.addMembership(organizer.getId, first, "organizer")
    val juror = account("juror")
    TestData.addMembership(juror.getId, first, User.JURY_ROLE)
    val outsider = account("outsider")
    TestData.addMembership(outsider.getId, second, User.JURY_ROLE)
    val inactive = account("inactive")
    TestData.addMembership(inactive.getId, first, User.NO_ROLE)
    val retiredAdmin = account("retired")
    TestData.addMembership(retiredAdmin.getId, retired, User.ADMIN_ROLE)

    def round(contest: Long, number: Long, jurors: Seq[User], distributing: Boolean = false) = {
      val r =
        TestData.insertRound(Round(None, number, Some(s"round $number of $contest"), contest, active = !distributing,
          distributing = distributing))
      TestData.addRoundUsers(r, jurors.map(j => RoundUser(r.getId, j.getId, "jury", active = true)))
      if (distributing) DB.autoCommit(implicit s =>
        sql"UPDATE round SET distributing = 1 WHERE id = ${r.getId}".update.apply())
      r.getId
    }
    val rounds = Rounds(
      open = round(first, 1, Seq(juror)),
      distributing = round(first, 2, Seq(juror), distributing = true),
      others = round(first, 3, Nil),
      mineSecond = round(second, 1, Seq(admin)),
      othersSecond = round(second, 2, Seq(outsider))
    )
    Fixture(first, second, retired, root.email, admin.email, organizer.email, juror.email, outsider.email,
      inactive.email, retiredAdmin.email, rounds)
  }

  def userId(email: String): Long = User.findByEmail(email).head.getId

  def tokenOf(email: String, scope: ApiTokenScope = ApiTokenScope.Full): String =
    TestData.createApiToken(userId(email), "cli", Some(90), scope = scope)

  def bearer(token: String): (String, String) = AUTHORIZATION -> s"Bearer $token"

  /** A POST of `body` (JSON) to `/api/graphql`, with the headers, session and cookies. */
  def postJson(app: Application, body: JsValue, headers: Seq[(String, String)] = Nil,
      session: Seq[(String, String)] = Nil, cookies: Seq[Cookie] = Nil)(
      implicit requests: AppRequests): Future[Result] =
    route(app,
      FakeRequest(POST, "/api/graphql").withHeaders(headers: _*).withSession(session: _*)
        .withCookies(cookies: _*).withJsonBody(body))
      .get

  def json(result: Future[Result]): JsValue = contentAsJson(result)

  def errors(result: Future[Result]): Seq[JsValue] =
    (json(result) \ "errors").asOpt[JsArray].fold(Seq.empty[JsValue])(_.value.toSeq)

  def codes(result: Future[Result]): Seq[String] = errors(result).map(e => (e \ "extensions" \ "code").as[String])

  def messages(result: Future[Result]): Seq[String] = errors(result).map(e => (e \ "message").as[String])

  def ready(result: Future[Result]): Future[Result] = {
    Await.ready(result, 30.seconds)
    result
  }

  /** `f`'s result and the `security.authz` lines logged meanwhile, as `LEVEL message`. */
  def withAuthzLog[T](whose: LogCapture.Capture)(f: => T): (T, Seq[String]) = {
    val (result, events) = whose.events("security.authz")(f)
    (result, events.map(LogCapture.leveled))
  }

  /** `f`'s result and every thread's `security.authz` lines logged meanwhile, read by the values of the example's own
    * they name (a denial's `ref=`, [[LogCapture.byValues]]): beside other specs.
    */
  def withAuthzLines[T](f: => T): (T, LogCapture.NamingLines) = LogCapture.byValues.lines("security.authz")(f)

  def ids(values: JsValue): Seq[Long] = values.as[Seq[JsObject]].map(o => (o \ "id").as[String].toLong)

  def contestIds(result: Future[Result]): Seq[Long] = ids((json(result) \ "data" \ "contests" \ "items").get)

  def roundIds(result: Future[Result], alias: String = "contest"): Seq[Long] =
    ids((json(result) \ "data" \ alias \ "rounds").get)

  val meQuery = "{ me { id fullname email isRoot currentContestId authMethod } }"

  /** A contest's rounds, asked by `contest(id)`. */
  val contestRoundsQuery =
    "query C($id: ID!) { contest(id: $id) { id name rounds { id number title status kind inReview } } }"
}
