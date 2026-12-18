package graphql

import controllers.Secured
import db.scalikejdbc.{ApiTokenScope, Round, RoundUser, User, UserContestJdbc}
import play.api.Application
import play.api.libs.json.{JsNull, JsObject, Json}
import play.api.mvc.{Cookie, Result}
import scalikejdbc._
import services.ApiTokenService
import testkit.AppDbSpec
import testkit.CsrfTestApp.{token => csrfToken, withCsrfApp}
import testkit.TestData

import scala.concurrent.Future
import scala.concurrent.duration._

/** `POST /api/graphql` ([[GraphQLController]]) through the router and the filters, as served, the
  * examples that write or need an app of their own: tokens (a token's request writes its
  * `last_used_at`), roles changed during the example, CSRF and the `Host` check on the production
  * filters, the series admins, the per-account limit of runs and the timeout. The examples that only
  * read are [[GraphQLApiReadSpec]]'s.
  */
class GraphQLApiSpec extends AppDbSpec {

  import GraphQLApiFixture.{
    adminEmail,
    ask,
    bearer,
    codes,
    contestIds,
    errors,
    gql,
    inactiveEmail,
    json,
    jurorEmail,
    meQuery,
    messages,
    organizerEmail,
    outsiderEmail,
    postJson,
    ready,
    retiredEmail,
    rootEmail,
    roundIds,
    setUp,
    signedIn,
    tokenOf,
    userId,
    withAuthzLog
  }

  /** The series admins' fixture (`seriesSetUp` in "a series admin"). */
  private case class SeriesFixture(seriesAdmin: User, otherAdmin: User, nobody: User, grantId: Long,
      old: Long, prev: Long, now: Long, b: Long, coiNow: Long, closedNow: Long, stoppedJurorNow: Long, freeNow: Long,
      mineInPrev: Long, othersInPrev: Long, inOld: Long, inB: Long)

  "the endpoint without credentials" should {
    "ignore the old branch's X-Authenticated-User header and a forged JWT; refuse revoked and unknown tokens" in {
      testDbApp { app =>
        setUp()
        status(gql(app, meQuery, headers = Seq("X-Authenticated-User" -> rootEmail))) === UNAUTHORIZED
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJyb290QGV4YW1wbGUuY29tIn0.c2lnbmF0dXJl"
        status(gql(app, meQuery, headers = Seq(bearer(jwt)))) === UNAUTHORIZED
        status(gql(app, meQuery, headers = Seq(bearer("wlxj_" + "A" * 43)))) === UNAUTHORIZED
        val token = tokenOf(rootEmail)
        DB.autoCommit(implicit s =>
          db.scalikejdbc.ApiTokenJdbc.revoke(db.scalikejdbc.ApiTokenJdbc.findByHash(ApiTokenService.hash(token)).get.id,
            userId(rootEmail)))
        status(gql(app, meQuery, headers = Seq(bearer(token)))) === UNAUTHORIZED
        val expired = tokenOf(jurorEmail)
        DB.autoCommit(implicit s =>
          sql"UPDATE api_token SET expires_at = NOW(3) - INTERVAL 1 DAY WHERE user_id = ${userId(jurorEmail)}".update.apply())
        status(gql(app, meQuery, headers = Seq(bearer(expired)))) === UNAUTHORIZED
        // a refused token is refused even with a signed-in session: the header alone decides
        status(gql(app, meQuery, as = Some(rootEmail), headers = Seq(bearer(token)))) === UNAUTHORIZED
      }
    }
  }

  "me" should {
    "show root, a contest's Admin, an Admin of a retired contest only and a token caller their own email" in {
      testDbApp { app =>
        setUp()
        val root = json(gql(app, meQuery, as = Some(rootEmail))) \ "data" \ "me"
        (root \ "email").as[String] === rootEmail
        (root \ "isRoot").as[Boolean] must beTrue
        ((json(gql(app, meQuery, as = Some(adminEmail))) \ "data" \ "me") \ "email").as[String] === adminEmail
        ((json(gql(app, meQuery, as = Some(retiredEmail))) \ "data" \ "me") \ "email").as[String] === retiredEmail
        val byToken = json(gql(app, meQuery, headers = Seq(bearer(tokenOf(jurorEmail))))) \ "data" \ "me"
        (byToken \ "email").as[String] === jurorEmail
        (byToken \ "authMethod").as[String] === "TOKEN"
      }
    }
  }

  "contests" should {
    val query = "{ contests { totalCount offset limit items { id name year country retired viewerRoles } } }"

    "list each caller's contests: their roles' contests, none retired or with an inactive role; root's all" in {
      testDbApp { app =>
        setUp()
        contestIds(gql(app, query, as = Some(jurorEmail))) === Seq(10)
        contestIds(gql(app, query, as = Some(organizerEmail))) === Seq(10)
        contestIds(gql(app, query, as = Some(adminEmail))) === Seq(20, 10) // the latest year first
        contestIds(gql(app, query, as = Some(outsiderEmail))) === Seq(20)
        contestIds(gql(app, query, as = Some(inactiveEmail))) === Nil
        contestIds(gql(app, query, as = Some(retiredEmail))) === Nil
        val root = gql(app, query, as = Some(rootEmail))
        contestIds(root) === Seq(30, 20, 10)
        (json(root) \ "data" \ "contests" \ "items" \ 0 \ "retired").as[Boolean] must beTrue
        (json(root) \ "data" \ "contests" \ "items" \ 0 \ "viewerRoles").as[Seq[String]] === Nil

        val admin = json(gql(app, query, as = Some(adminEmail))) \ "data" \ "contests" \ "items"
        (admin \ 0 \ "viewerRoles").as[Seq[String]] === Seq("JURY")
        (admin \ 1 \ "viewerRoles").as[Seq[String]] === Seq("ADMIN")

        // root who is also a juror of 10 (their current contest): that role in 10 only
        TestData.addMembership(userId(rootEmail), 10, User.JURY_ROLE)
        val rootItems = json(gql(app, query, as = Some(rootEmail))) \ "data" \ "contests" \ "items"
        (rootItems \ 1 \ "viewerRoles").as[Seq[String]] === Nil
        (rootItems \ 2 \ "viewerRoles").as[Seq[String]] === Seq("JURY")
      }
    }
  }

  "contest(id)" should {
    "hide a deleted round from everyone, and keep listing a round to its juror whose own row is stopped" in {
      testDbApp { app =>
        val r = setUp()
        DB.autoCommit(implicit s => sql"UPDATE round SET deleted_at = NOW() WHERE id = ${r.others10}".update.apply())
        roundIds(ask(app, organizerEmail, "10")) === Seq(r.open10, r.distributing10)
        roundIds(ask(app, rootEmail, "10")) === Seq(r.open10, r.distributing10)
        // the gallery's round menu lists it too (User.roundsJuredIn: a round_user row, active or not)
        DB.autoCommit(implicit s =>
          sql"UPDATE round_user SET active = FALSE WHERE round_id = ${r.open10} AND user_id = ${userId(jurorEmail)}".update.apply())
        roundIds(ask(app, jurorEmail, "10")) === Seq(r.open10)
      }
    }

    "tell the caller their status as a juror of each round: ACTIVE, STOPPED, or null when not one of its jurors" in {
      testDbApp { app =>
        val r = setUp()
        val query = "query C($id: ID!) { contest(id: $id) { rounds { id myStatus } } }"
        def statuses(email: String, id: String) =
          (json(gql(app, query, as = Some(email), variables = Json.obj("id" -> id))) \ "data" \ "contest" \ "rounds")
            .as[Seq[JsObject]].map(o => (o \ "id").as[String].toLong -> (o \ "myStatus").asOpt[String]).toMap
        statuses(jurorEmail, "10") === Map(r.open10 -> Some("ACTIVE"))
        DB.autoCommit(implicit s =>
          sql"UPDATE round_user SET active = FALSE WHERE round_id = ${r.open10} AND user_id = ${userId(jurorEmail)}".update.apply())
        // still listed, now STOPPED
        statuses(jurorEmail, "10") === Map(r.open10 -> Some("STOPPED"))
        // the organizer judges none of them; root none either
        statuses(organizerEmail, "10") === Map(r.open10 -> None, r.distributing10 -> None, r.others10 -> None)
        statuses(rootEmail, "10") === Map(r.open10 -> None, r.distributing10 -> None, r.others10 -> None)
        // the admin of 10 is a juror in 20
        statuses(adminEmail, "20") === Map(r.mine20 -> Some("ACTIVE"))
      }
    }

    "show other jurors' votes as the galleries do: never to a juror; to an organizer, admin or root unless a juror of the open round" in {
      testDbApp { app =>
        val r = setUp()
        val query = "query C($id: ID!) { contest(id: $id) { rounds { id othersVotesVisible } } }"
        def visible(email: String, id: String) =
          (json(gql(app, query, as = Some(email), variables = Json.obj("id" -> id))) \ "data" \ "contest" \ "rounds")
            .as[Seq[JsObject]].map(o => (o \ "id").as[String].toLong -> (o \ "othersVotesVisible").as[Boolean]).toMap
        val all10 = Map(r.open10 -> true, r.distributing10 -> true, r.others10 -> true)
        visible(organizerEmail, "10") === all10
        visible(rootEmail, "10") === all10
        visible(jurorEmail, "10") === Map(r.open10 -> false)
        // the admin of 10 is a juror of 20: a juror there
        visible(adminEmail, "20") === Map(r.mine20 -> false)
        // the organizer becomes a juror of the open round: only their own votes there (conflict of interest)
        TestData.addRoundUsers(Round.findById(r.open10).get,
          Seq(RoundUser(r.open10, userId(organizerEmail), "organizer", active = true)))
        visible(organizerEmail, "10") === all10.updated(r.open10, false)
        // a stopped juror row still counts while the round is open
        DB.autoCommit(implicit s =>
          sql"UPDATE round_user SET active = FALSE WHERE round_id = ${r.open10} AND user_id = ${userId(organizerEmail)}".update.apply())
        visible(organizerEmail, "10") === all10.updated(r.open10, false)
        // once the round is stopped, the rule no longer applies
        DB.autoCommit(implicit s => sql"UPDATE round SET active = FALSE WHERE id = ${r.open10}".update.apply())
        visible(organizerEmail, "10") === all10
      }
    }
  }

  "a personal API token" should {
    "run queries, as its owner" in {
      testDbApp { app =>
        setUp()
        val me = json(gql(app, meQuery, headers = Seq(bearer(tokenOf(jurorEmail))))) \ "data" \ "me"
        (me \ "id").as[String] === userId(jurorEmail).toString
        (me \ "authMethod").as[String] === "TOKEN"
        contestIds(gql(app, "{ contests { items { id } } }", headers = Seq(bearer(tokenOf(rootEmail))))) === Seq(30, 20,
          10)
      }
    }

    "be refused a mutation or a subscription (403, logged), even root's" in {
      testDbApp { app =>
        setUp()
        val token = tokenOf(rootEmail)
        forall(Seq("mutation { me { id } }", "subscription { me { id } }", "mutation M { deleteContest(id: 10) }")) {
          query =>
            val (result, lines) = withAuthzLog(ready(gql(app, query, headers = Seq(bearer(token)))))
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
        setUp()
        val token = tokenOf(jurorEmail)
        val me = json(gql(app, meQuery, as = Some(rootEmail), headers = Seq(bearer(token)))) \ "data" \ "me"
        (me \ "isRoot").as[Boolean] must beFalse
        (me \ "id").as[String] === userId(jurorEmail).toString
        val mutation = gql(app, "mutation { me { id } }", as = Some(rootEmail), headers = Seq(bearer(tokenOf(rootEmail))))
        status(mutation) === FORBIDDEN
        contestIds(
          gql(app, "{ contests { items { id } } }", as = Some(rootEmail), headers = Seq(bearer(token)))) === Seq(10)
      }
    }

    "be refused when read-only and server-only, as on the REST API's writes" in {
      testDbApp { app =>
        setUp()
        val (result, lines) =
          withAuthzLog(ready(gql(app, meQuery, headers = Seq(bearer(tokenOf(rootEmail, ApiTokenScope.LocalRead))))))
        status(result) === FORBIDDEN
        val reference = (json(result) \ "reference").as[String]
        lines.find(_.contains(s"ref=$reference")).get must contain("reason=token_read_only")
      }
    }
  }

  "CSRF, Host and the production filters" should {
    def browser(app: Application, query: String, sessionToken: String, headers: (String, String)*): Future[Result] =
      postJson(app, Json.obj("query" -> query),
        Seq(COOKIE -> "PLAY_SESSION=signed-in", "X-Requested-With" -> "XMLHttpRequest") ++ headers,
        signedIn(rootEmail) :+ ("csrfToken" -> sessionToken))

    "refuse a session's query without the Csrf-Token header, and let it in with one" in {
      withCsrfApp { app =>
        setUp()
        val sessionToken = csrfToken(app)
        val refused = browser(app, meQuery, sessionToken)
        status(refused) === FORBIDDEN
        (json(refused) \ "error").as[String] === "csrf"
        val allowed = browser(app, meQuery, sessionToken, "Csrf-Token" -> sessionToken)
        status(allowed) === OK
        (json(allowed) \ "data" \ "me" \ "isRoot").as[Boolean] must beTrue
      }
    }

    "refuse Bearer with the session cookie and no CSRF token; let Bearer without the cookie in" in {
      withCsrfApp { app =>
        setUp()
        val token = tokenOf(rootEmail)
        val withCookie = browser(app, meQuery, csrfToken(app), bearer(token))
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
        setUp()
        val result =
          postJson(app, Json.obj("query" -> meQuery), Seq(HOST -> "evil.example.com", bearer(tokenOf(rootEmail))))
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
      val thisYear = java.time.Year.now().getValue
      val root = TestData.createAccount(User("Root", rootEmail, None, isRoot = true))
      def series(name: String) =
        services.series.ContestSeries.createSeriesTx(name, Some("wlm"), Some(name), None, root.getId).toOption.get
      def contest(seriesId: Long, year: Int, country: String) = {
        val c = db.scalikejdbc.ContestJuryJdbc.create(None, "Wiki Loves Monuments", year, country)
        services.series.ContestSeries.setSeries(c.getId, Some(seriesId), root.getId, None)
        c.getId
      }
      val a = series("Nepal")
      val bSeries = series("Ghana")
      val Seq(old, prev, now) = Seq(thisYear - 2, thisYear - 1, thisYear).map(contest(a, _, "Nepal"))
      val b = contest(bSeries, thisYear, "Ghana")
      def account(name: String) = TestData.createAccount(User(name, s"$name@example.com", None, password = Some("hash")))
      // a grant needs a member of the series' contests; the membership goes after it
      def grant(user: User, seriesId: Long, contestId: Long) = {
        TestData.addMembership(user.getId, contestId, "organizer")
        val granted = services.series.SeriesAdmins.grant(root, seriesId, user.getId, None, None)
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
      SeriesFixture(seriesAdmin, otherAdmin, nobody, grantId, old, prev, now, b,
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
        val (result, lines) = withAuthzLog(ready(asSession(app, f.seriesAdmin, f.now, roundsQuery(f.b))))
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
        val root = User.findByEmail(rootEmail).head
        services.series.SeriesAdmins.revoke(root, f.grantId, chain = false) must beRight
        rolesOf(asSession(app, f.seriesAdmin, f.now, contestsQuery)) === Seq(f.prev -> Seq("JURY"))
        notFound(asSession(app, f.seriesAdmin, f.now, roundsQuery(f.now)))
      }
    }
  }

  "the per-account limit of runs" should {
    "answer 429 while the account has its runs in flight, a token's and a session's together" in {
      testDbApp { app =>
        setUp()
        val controller = app.injector.instanceOf[GraphQLController]
        val juror = userId(jurorEmail)
        controller.inFlight.tryAcquire(juror) must beTrue
        controller.inFlight.tryAcquire(juror) must beTrue
        try {
          val session = gql(app, meQuery, as = Some(jurorEmail))
          status(session) === TOO_MANY_REQUESTS
          (json(session) \ "error").as[String] === "too_many_requests"
          codes(session) === Seq("TOO_MANY_REQUESTS")
          status(gql(app, meQuery, headers = Seq(bearer(tokenOf(jurorEmail))))) === TOO_MANY_REQUESTS
          status(gql(app, meQuery, as = Some(organizerEmail))) === OK // another account
        } finally {
          controller.inFlight.release(juror)
          controller.inFlight.release(juror)
        }
        status(gql(app, meQuery, as = Some(jurorEmail))) === OK
        controller.inFlight.inFlight(juror) === 0
      }
    }
  }

  "the endpoint's timeout" should {
    implicit val cfg: Map[String, String] = Map("wlxjury.graphql.timeout" -> "1 second")

    "answer a run held up past it with a referenced timeout, the run's slot freed when it ends" in {
      db.scalikejdbc.SharedTestDb.init()
      db.scalikejdbc.SharedTestDb.truncateAll()
      testDbApp { app =>
        setUp()
        val token = tokenOf(rootEmail)
        val controller = app.injector.instanceOf[GraphQLController]
        controller.settings.timeout === 1.second
        // another connection holds the round table: the run's read of the rounds waits for it
        val lock = scalikejdbc.ConnectionPool.borrow()
        val held = try {
          lock.createStatement().execute("LOCK TABLES round WRITE")
          val result = gql(app, "{ contest(id: 10) { rounds { id } } }", headers = Seq(bearer(token)))
          status(result) === OK
          messages(result) === Seq("timeout")
          (errors(result).head \ "extensions" \ "reference").as[String] must beMatching("[0-9a-f]{8}")
          controller.inFlight.inFlight(userId(rootEmail)) === 1
        } finally {
          lock.createStatement().execute("UNLOCK TABLES")
          lock.close()
        }
        val deadline = 15.seconds.fromNow
        while (controller.inFlight.inFlight(userId(rootEmail)) > 0 && deadline.hasTimeLeft()) Thread.sleep(50)
        controller.inFlight.inFlight(userId(rootEmail)) === 0
        roundIds(gql(app, "{ contest(id: 10) { rounds { id } } }", headers = Seq(bearer(token)))) must haveSize(3)
        held
      }
    }
  }
}
