package graphql

import controllers.Secured
import db.scalikejdbc.{ApiTokenJdbc, SharedTestDb}
import db.scalikejdbc.{ApiTokenScope, Round, RoundUser, User, UserContestJdbc}
import play.api.Application
import play.api.libs.json.{JsNull, JsObject, Json}
import play.api.mvc.{Cookie, Result}
import scalikejdbc._
import services.ApiTokenService
import services.series.{ContestSeries, SeriesAdmins}
import testkit.CleanTablesEachExample
import testkit.CsrfTestApp.{token => csrfToken, withCsrfApp}
import testkit.TestData
import testkit.Unique
import testkit.{AppDbSpec, LogCapture, SerialGroup}

import java.time.Year
import scala.concurrent.Future
import scala.concurrent.duration._

/** `POST /api/graphql` ([[GraphQLController]]) through the router and the filters, as served, the
  * examples that write or need an app of their own: tokens (a token's request writes its
  * `last_used_at`), roles changed during the example, CSRF and the `Host` check on the production
  * filters, the series admins, the per-account limit of runs and the timeout. The examples that only
  * read are [[GraphQLApiReadSpec]]'s.
  */
class GraphQLApiSpec extends AppDbSpec with SerialGroup with CleanTablesEachExample {

  /** The lines of every thread: the spec is serial. */
  private val Every = LogCapture.everyThread

  override protected def serialReason: String =
    "runs DDL or locks tables, builds and stops a Play app of its own and empties the tables inside an example or a fixture"

  override protected def cleanTablesReason: String =
    "root's contests are every contest of the database, a page of them by year with their total count, which the examples read whole"

  import GraphQLApiFixture.{
    bearer,
    codes,
    contestIds,
    errors,
    json,
    meQuery,
    messages,
    postJson,
    ready,
    roundIds,
    setUp,
    tokenOf,
    userId,
    withAuthzLog
  }

  /** The series admins' fixture (`seriesSetUp` in "a series admin"). */
  private case class SeriesFixture(root: User, seriesAdmin: User, otherAdmin: User, nobody: User, grantId: Long,
      old: Long, prev: Long, now: Long, b: Long, coiNow: Long, closedNow: Long, stoppedJurorNow: Long, freeNow: Long,
      mineInPrev: Long, othersInPrev: Long, inOld: Long, inB: Long)

  "the endpoint without credentials" should {
    "ignore the old branch's X-Authenticated-User header and a forged JWT; refuse revoked and unknown tokens" in {
      testDbApp { app =>
        val f = setUp()
        status(f.gql(app, meQuery, headers = Seq("X-Authenticated-User" -> f.rootEmail))) === UNAUTHORIZED
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJyb290QGV4YW1wbGUuY29tIn0.c2lnbmF0dXJl"
        status(f.gql(app, meQuery, headers = Seq(bearer(jwt)))) === UNAUTHORIZED
        status(f.gql(app, meQuery, headers = Seq(bearer("wlxj_" + "A" * 43)))) === UNAUTHORIZED
        val token = tokenOf(f.rootEmail)
        ApiTokenJdbc.revoke(ApiTokenJdbc.findByHash(ApiTokenService.hash(token)).get.id,
          userId(f.rootEmail))
        status(f.gql(app, meQuery, headers = Seq(bearer(token)))) === UNAUTHORIZED
        val expired = tokenOf(f.jurorEmail)
        sql"UPDATE api_token SET expires_at = NOW(3) - INTERVAL 1 DAY WHERE user_id = ${userId(f.jurorEmail)}".update.apply()
        status(f.gql(app, meQuery, headers = Seq(bearer(expired)))) === UNAUTHORIZED
        // a refused token is refused even with a signed-in session: the header alone decides
        status(f.gql(app, meQuery, as = Some(f.rootEmail), headers = Seq(bearer(token)))) === UNAUTHORIZED
      }
    }
  }

  "me" should {
    "show root, a contest's Admin, an Admin of a retired contest only and a token caller their own email" in {
      testDbApp { app =>
        val f = setUp()
        val root = json(f.gql(app, meQuery, as = Some(f.rootEmail))) \ "data" \ "me"
        (root \ "email").as[String] === f.rootEmail
        (root \ "isRoot").as[Boolean] must beTrue
        ((json(f.gql(app, meQuery, as = Some(f.adminEmail))) \ "data" \ "me") \ "email").as[String] === f.adminEmail
        ((json(f.gql(app, meQuery, as = Some(f.retiredEmail))) \ "data" \ "me") \ "email").as[String] === f.retiredEmail
        val byToken = json(f.gql(app, meQuery, headers = Seq(bearer(tokenOf(f.jurorEmail))))) \ "data" \ "me"
        (byToken \ "email").as[String] === f.jurorEmail
        (byToken \ "authMethod").as[String] === "TOKEN"
      }
    }
  }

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

  "contest(id)" should {
    "hide a deleted round from everyone, and keep listing a round to its juror whose own row is stopped" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.rounds
        sql"UPDATE round SET deleted_at = NOW() WHERE id = ${r.others}".update.apply()
        roundIds(f.ask(app, f.organizerEmail, f.first.toString)) === Seq(r.open, r.distributing)
        roundIds(f.ask(app, f.rootEmail, f.first.toString)) === Seq(r.open, r.distributing)
        // the gallery's round menu lists it too (User.roundsJuredIn: a round_user row, active or not)
        sql"UPDATE round_user SET active = FALSE WHERE round_id = ${r.open} AND user_id = ${userId(f.jurorEmail)}".update.apply()
        roundIds(f.ask(app, f.jurorEmail, f.first.toString)) === Seq(r.open)
      }
    }

    "tell the caller their status as a juror of each round: ACTIVE, STOPPED, or null when not one of its jurors" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.rounds
        val query = "query C($id: ID!) { contest(id: $id) { rounds { id myStatus } } }"
        def statuses(email: String, id: String) =
          (json(f.gql(app, query, as = Some(email), variables = Json.obj("id" -> id))) \ "data" \ "contest" \ "rounds")
            .as[Seq[JsObject]].map(o => (o \ "id").as[String].toLong -> (o \ "myStatus").asOpt[String]).toMap
        statuses(f.jurorEmail, f.first.toString) === Map(r.open -> Some("ACTIVE"))
        sql"UPDATE round_user SET active = FALSE WHERE round_id = ${r.open} AND user_id = ${userId(f.jurorEmail)}".update.apply()
        // still listed, now STOPPED
        statuses(f.jurorEmail, f.first.toString) === Map(r.open -> Some("STOPPED"))
        // the organizer judges none of them; root none either
        statuses(f.organizerEmail, f.first.toString) === Map(r.open -> None, r.distributing -> None, r.others -> None)
        statuses(f.rootEmail, f.first.toString) === Map(r.open -> None, r.distributing -> None, r.others -> None)
        // the first contest's admin is a juror in the second
        statuses(f.adminEmail, f.second.toString) === Map(r.mineSecond -> Some("ACTIVE"))
      }
    }

    "show other jurors' votes as the galleries do: never to a juror; to an organizer, admin or root unless a juror of the open round" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.rounds
        val query = "query C($id: ID!) { contest(id: $id) { rounds { id othersVotesVisible } } }"
        def visible(email: String, id: String) =
          (json(f.gql(app, query, as = Some(email), variables = Json.obj("id" -> id))) \ "data" \ "contest" \ "rounds")
            .as[Seq[JsObject]].map(o => (o \ "id").as[String].toLong -> (o \ "othersVotesVisible").as[Boolean]).toMap
        val allFirst = Map(r.open -> true, r.distributing -> true, r.others -> true)
        visible(f.organizerEmail, f.first.toString) === allFirst
        visible(f.rootEmail, f.first.toString) === allFirst
        visible(f.jurorEmail, f.first.toString) === Map(r.open -> false)
        // the first contest's admin is a juror of the second: a juror there
        visible(f.adminEmail, f.second.toString) === Map(r.mineSecond -> false)
        // the organizer becomes a juror of the open round: only their own votes there (conflict of interest)
        TestData.addRoundUsers(Round.findById(r.open).get,
          Seq(RoundUser(r.open, userId(f.organizerEmail), "organizer", active = true)))
        visible(f.organizerEmail, f.first.toString) === allFirst.updated(r.open, false)
        // a stopped juror row still counts while the round is open
        sql"UPDATE round_user SET active = FALSE WHERE round_id = ${r.open} AND user_id = ${userId(f.organizerEmail)}".update.apply()
        visible(f.organizerEmail, f.first.toString) === allFirst.updated(r.open, false)
        // once the round is stopped, the rule no longer applies
        sql"UPDATE round SET active = FALSE WHERE id = ${r.open}".update.apply()
        visible(f.organizerEmail, f.first.toString) === allFirst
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

    "be refused a mutation or a subscription (403, logged), even root's" in {
      testDbApp { app =>
        val f = setUp()
        val token = tokenOf(f.rootEmail)
        forall(Seq("mutation { me { id } }", "subscription { me { id } }",
          s"mutation M { deleteContest(id: ${f.first}) }")) {
          query =>
            val (result, lines) = withAuthzLog(Every)(ready(f.gql(app, query, headers = Seq(bearer(token)))))
            status(result) === FORBIDDEN
            (json(result) \ "error").as[String] === "forbidden"
            codes(result) === Seq("FORBIDDEN")
            val reference = (json(result) \ "reference").as[String]
            (errors(result).head \ "extensions" \ "reference").as[String] === reference
            lines.find(_.contains(s"ref=$reference")).get must (startWith("WARN") and contain(
              "reason=token_query_only") and
              contain("auth=token") and contain("resource=\"api:graphql\""))
        }
      }
    }

    "decide over a session cookie: an admin's or root's session never adds to a juror's token" in {
      testDbApp { app =>
        val f = setUp()
        val token = tokenOf(f.jurorEmail)
        val me = json(f.gql(app, meQuery, as = Some(f.rootEmail), headers = Seq(bearer(token)))) \ "data" \ "me"
        (me \ "isRoot").as[Boolean] must beFalse
        (me \ "id").as[String] === userId(f.jurorEmail).toString
        val mutation =
          f.gql(app, "mutation { me { id } }", as = Some(f.rootEmail), headers = Seq(bearer(tokenOf(f.rootEmail))))
        status(mutation) === FORBIDDEN
        contestIds(
          f.gql(app, "{ contests { items { id } } }", as = Some(f.rootEmail), headers = Seq(bearer(token)))) === Seq(
          f.first)
      }
    }

    "be refused when read-only and server-only, as on the REST API's writes" in {
      testDbApp { app =>
        val f = setUp()
        val (result, lines) =
          withAuthzLog(Every)(
            ready(f.gql(app, meQuery, headers = Seq(bearer(tokenOf(f.rootEmail, ApiTokenScope.LocalRead))))))
        status(result) === FORBIDDEN
        val reference = (json(result) \ "reference").as[String]
        lines.find(_.contains(s"ref=$reference")).get must contain("reason=token_read_only")
      }
    }
  }

  "CSRF, Host and the production filters" should {
    def browser(f: GraphQLApiFixture.Fixture, app: Application, query: String, sessionToken: String,
        headers: (String, String)*): Future[Result] =
      postJson(app, Json.obj("query" -> query),
        Seq(COOKIE -> "PLAY_SESSION=signed-in", "X-Requested-With" -> "XMLHttpRequest") ++ headers,
        f.signedIn(f.rootEmail) :+ ("csrfToken" -> sessionToken))

    "refuse a session's query without the Csrf-Token header, and let it in with one" in {
      withCsrfApp { app =>
        val f = setUp()
        val sessionToken = csrfToken(app)
        val refused = browser(f, app, meQuery, sessionToken)
        status(refused) === FORBIDDEN
        (json(refused) \ "error").as[String] === "csrf"
        val allowed = browser(f, app, meQuery, sessionToken, "Csrf-Token" -> sessionToken)
        status(allowed) === OK
        (json(allowed) \ "data" \ "me" \ "isRoot").as[Boolean] must beTrue
      }
    }

    "refuse Bearer with the session cookie and no CSRF token; let Bearer without the cookie in" in {
      withCsrfApp { app =>
        val f = setUp()
        val token = tokenOf(f.rootEmail)
        val withCookie = browser(f, app, meQuery, csrfToken(app), bearer(token))
        status(withCookie) === FORBIDDEN
        (json(withCookie) \ "error").as[String] === "csrf"
        forall(Seq("not-a-signed-session", "")) { value =>
          val result =
            postJson(app, Json.obj("query" -> meQuery), Seq(bearer(token)), cookies = Seq(Cookie("PLAY_SESSION", value)))
          status(result) === FORBIDDEN
        }
        val tool = postJson(app, Json.obj("query" -> meQuery), Seq(bearer(token)))
        status(tool) === OK
        (json(tool) \ "data" \ "me" \ "authMethod").as[String] === "TOKEN"
      }
    }

    "refuse a POST with neither the session cookie nor a Bearer token as CSRF, with GraphQL's errors too" in {
      withCsrfApp { app =>
        setUp()
        val result = postJson(app, Json.obj("query" -> meQuery))
        status(result) === FORBIDDEN
        (json(result) \ "error").as[String] === "csrf"
        codes(result) === Seq("CSRF")
        (errors(result).head \ "extensions" \ "reference").as[String] === (json(result) \ "reference").as[String]
      }
    }

    "answer a Host not of the deployment with the REST API's 400" in {
      withCsrfApp { app =>
        val f = setUp()
        val result =
          postJson(app, Json.obj("query" -> meQuery), Seq(HOST -> "evil.example.com", bearer(tokenOf(f.rootEmail))))
        status(result) === BAD_REQUEST
        (json(result) \ "error").as[String] === "bad_request"
      }
    }
  }

  "a series admin" should {

    /** Series A (contests old, prev and now: two years ago, last year and this year) and series B (one
      * contest, this year). `seriesAdmin` holds A's grant from last year on (the default): derived
      * Admin in prev and now, derived Organizer in old; but a real Juror row in prev (CA7: the series
      * doesn't apply there). `otherAdmin` holds B's grant. `nobody` is in no contest. Rounds: in now,
      * an open one `seriesAdmin` judges (conflict of interest), a closed one they judge, an open one
      * where they are a stopped juror, an open one of nobody; in prev an open one they judge and one of
      * nobody; one in old and one in B.
      */
    def seriesSetUp(): SeriesFixture = {
      val thisYear = Year.now().getValue
      val root = TestData.createAccount(User("Root", Unique.email("root"), None, isRoot = true))
      def series(name: String) =
        ContestSeries.createSeriesTx(Unique.name(name), Some("wlm"), Some(name), None, root.getId).toOption.get
      def contest(seriesId: Long, year: Int, country: String) = {
        val c = TestData.insertContest("Wiki Loves Monuments", year, country)
        ContestSeries.setSeries(c.getId, Some(seriesId), root.getId, None)
        c.getId
      }
      val a = series("Nepal")
      val bSeries = series("Ghana")
      val Seq(old, prev, now) = Seq(thisYear - 2, thisYear - 1, thisYear).map(contest(a, _, "Nepal"))
      val b = contest(bSeries, thisYear, "Ghana")
      def account(name: String) = TestData.createAccount(User(name, Unique.email(name), None, password = Some("hash")))
      // a grant needs a member of the series' contests; the membership goes after it
      def grant(user: User, seriesId: Long, contestId: Long) = {
        TestData.addMembership(user.getId, contestId, "organizer")
        val granted = SeriesAdmins.grant(root, seriesId, user.getId, None, None)
        TestData.removeMembership(user.getId, contestId)
        granted.toOption.get.grantId
      }
      val seriesAdmin = account("seriesadmin")
      val grantId = grant(seriesAdmin, a, now)
      TestData.addMembership(seriesAdmin.getId, prev, User.JURY_ROLE)
      val otherAdmin = account("otheradmin")
      grant(otherAdmin, bSeries, b)
      val nobody = account("nobody")
      def round(contestId: Long, number: Long, jurors: Seq[User], active: Boolean = true, jurorActive: Boolean = true) = {
        val r = TestData.insertRound(Round(None, number, Some(s"round $number"), contestId, active = active))
        TestData.addRoundUsers(r, jurors.map(j => RoundUser(r.getId, j.getId, "jury", active = jurorActive)))
        r.getId
      }
      SeriesFixture(root, seriesAdmin, otherAdmin, nobody, grantId, old, prev, now, b,
        coiNow = round(now, 1, Seq(seriesAdmin)), closedNow = round(now, 2, Seq(seriesAdmin), active = false),
        stoppedJurorNow = round(now, 4, Seq(seriesAdmin), jurorActive = false), freeNow = round(now, 3, Nil),
        mineInPrev = round(prev, 1, Seq(seriesAdmin)), othersInPrev = round(prev, 2, Nil),
        inOld = round(old, 1, Nil), inB = round(b, 1, Nil))
    }

    def asSession(app: Application, user: User, contestId: Long, query: String) =
      postJson(app, Json.obj("query" -> query),
        session = Seq(Secured.UserName -> user.email,
          Secured.CurrentContestId -> contestId.toString))

    def asToken(app: Application, user: User, query: String) =
      postJson(app, Json.obj("query" -> query), headers = Seq(bearer(TestData.createApiToken(user.getId, "cli", Some(90)))))

    val contestsQuery = "{ contests { totalCount items { id viewerRoles } } }"

    def rolesOf(result: Future[Result]): Seq[(Long, Seq[String])] =
      (json(result) \ "data" \ "contests" \ "items").as[Seq[JsObject]]
        .map(o => (o \ "id").as[String].toLong -> (o \ "viewerRoles").as[Seq[String]])

    def rounds(result: Future[Result]): Map[Long, (Option[String], Boolean)] =
      (json(result) \ "data" \ "contest" \ "rounds").as[Seq[JsObject]].map(o =>
        (o \ "id").as[String].toLong -> ((o \ "myStatus").asOpt[String], (o \ "othersVotesVisible").as[Boolean])).toMap

    def roundsQuery(id: Long) = s"{ contest(id: $id) { id viewerRoles rounds { id myStatus othersVotesVisible } } }"

    def notFound(result: Future[Result]) =
      ((json(result) \ "data" \ "contest").get === JsNull) and (codes(result) === Seq("NOT_FOUND"))

    "see the series' contests with the roles the web UI derives: Admin from the start year, Organizer below, a real Juror row winning (CA7)" in {
      testDbApp { app =>
        val f = seriesSetUp()
        rolesOf(asSession(app, f.seriesAdmin, f.now, contestsQuery)) ===
          Seq(f.now -> Seq("ADMIN"), f.prev -> Seq("JURY"), f.old -> Seq("ORGANIZER"))
        // derived Admin: every round; own votes only in the open rounds they judge (conflict of interest),
        // their juror row stopped or not; STOPPED where it is
        rounds(asSession(app, f.seriesAdmin, f.now, roundsQuery(f.now))) === Map(
          f.coiNow -> (Some("ACTIVE") -> false), f.closedNow -> (Some("ACTIVE") -> true),
          f.stoppedJurorNow -> (Some("STOPPED") -> false), f.freeNow -> (None -> true))
        // CA7: a juror in prev, the series ignored: their round only, own votes only
        rounds(asSession(app, f.seriesAdmin, f.now, roundsQuery(f.prev))) === Map(
          f.mineInPrev -> (Some("ACTIVE") -> false))
        // derived Organizer (below the start year): every round, read-only roles
        rounds(asSession(app, f.seriesAdmin, f.now, roundsQuery(f.old))) === Map(f.inOld -> (None -> true))
        // the same answers whatever the session's current contest
        rolesOf(asSession(app, f.seriesAdmin, f.prev, contestsQuery)).map(_._1) === Seq(f.now, f.prev, f.old)
        ((json(asSession(app, f.seriesAdmin, f.now, meQuery)) \ "data" \ "me") \ "email").as[
          String] === f.seriesAdmin.email
      }
    }

    "not see another series' contests, logging the denial; another series' admin and a non-member see none of A's" in {
      testDbApp { app =>
        val f = seriesSetUp()
        val (result, lines) = withAuthzLog(Every)(ready(asSession(app, f.seriesAdmin, f.now, roundsQuery(f.b))))
        notFound(result)
        val reference = (errors(result).head \ "extensions" \ "reference").as[String]
        lines.filter(_.contains(s"ref=$reference")) must haveSize(1)

        rolesOf(asSession(app, f.otherAdmin, f.b, contestsQuery)) === Seq(f.b -> Seq("ADMIN"))
        forall(Seq(f.old, f.prev, f.now))(id => notFound(asSession(app, f.otherAdmin, f.b, roundsQuery(id))))

        rolesOf(asSession(app, f.nobody, f.now, contestsQuery)) === Nil
        forall(Seq(f.old, f.prev, f.now, f.b))(id => notFound(asSession(app, f.nobody, f.now, roundsQuery(id))))
      }
    }

    "get no series reach through a personal token: only the real Juror row counts" in {
      testDbApp { app =>
        val f = seriesSetUp()
        rolesOf(asToken(app, f.seriesAdmin, contestsQuery)) === Seq(f.prev -> Seq("JURY"))
        forall(Seq(f.old, f.now))(id => notFound(asToken(app, f.seriesAdmin, roundsQuery(id))))
        rounds(asToken(app, f.seriesAdmin, roundsQuery(f.prev))) === Map(f.mineInPrev -> (Some("ACTIVE") -> false))
        rolesOf(asToken(app, f.otherAdmin, contestsQuery)) === Nil
      }
    }

    "lose the series' contests on the next request once root revokes the grant" in {
      testDbApp { app =>
        val f = seriesSetUp()
        SeriesAdmins.revoke(f.root, f.grantId, chain = false) must beRight
        rolesOf(asSession(app, f.seriesAdmin, f.now, contestsQuery)) === Seq(f.prev -> Seq("JURY"))
        notFound(asSession(app, f.seriesAdmin, f.now, roundsQuery(f.now)))
      }
    }
  }

  "the per-account limit of runs" should {
    "answer 429 while the account has its runs in flight, a token's and a session's together" in {
      testDbApp { app =>
        val f = setUp()
        val controller = app.injector.instanceOf[GraphQLController]
        val juror = userId(f.jurorEmail)
        controller.inFlight.tryAcquire(juror) must beTrue
        controller.inFlight.tryAcquire(juror) must beTrue
        try {
          val session = f.gql(app, meQuery, as = Some(f.jurorEmail))
          status(session) === TOO_MANY_REQUESTS
          (json(session) \ "error").as[String] === "too_many_requests"
          codes(session) === Seq("TOO_MANY_REQUESTS")
          status(f.gql(app, meQuery, headers = Seq(bearer(tokenOf(f.jurorEmail))))) === TOO_MANY_REQUESTS
          status(f.gql(app, meQuery, as = Some(f.organizerEmail))) === OK // another account
        } finally {
          controller.inFlight.release(juror)
          controller.inFlight.release(juror)
        }
        status(f.gql(app, meQuery, as = Some(f.jurorEmail))) === OK
        controller.inFlight.inFlight(juror) === 0
      }
    }
  }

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
