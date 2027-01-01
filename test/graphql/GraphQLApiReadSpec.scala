package graphql

import org.apache.pekko.util.ByteString
import play.api.Application
import play.api.libs.json.{JsNull, Json}
import play.api.test.FakeRequest
import testkit.FixtureRows
import testkit.LogCapture
import testkit.ReadOnlyFixtureSpec
import testkit.SerialGroup

import scala.concurrent.duration._
import scala.concurrent.{Await, Promise, TimeoutException}

/** The examples of [[GraphQLApiSpec]] that only read: `POST /api/graphql` without credentials, its
  * methods and bodies, what a juror and an organizer see of `me`, paging `contests`, a contest's rounds
  * by role and the denials logged with the error's reference, a session's mutation, introspection and
  * the limits. The fixture is built once ([[testkit.ReadOnlyFixtureSpec]]); a token's request writes
  * (`api_token.last_used_at`), so those examples stay in [[GraphQLApiSpec]].
  */
class GraphQLApiReadSpec extends ReadOnlyFixtureSpec[GraphQLApiFixture.Fixture] with SerialGroup {
  override protected def serialReason: String =
    "captures every thread's authorization log lines, which another spec's would join"

  /** The lines of every thread: the spec is serial. */
  private val Every = LogCapture.everyThread

  import GraphQLApiFixture.{codes, errors, ids, json, meQuery, messages, postJson, ready, roundIds, userId, withAuthzLog}

  override protected def buildFixture(app: Application): GraphQLApiFixture.Fixture = GraphQLApiFixture.setUp()

  override protected def fixtureRows(f: GraphQLApiFixture.Fixture): FixtureRows.Roots =
    FixtureRows.Roots(contests = Set(f.first, f.second, f.retired),
      emails = Set(f.rootEmail, f.adminEmail,
        f.organizerEmail, f.jurorEmail, f.outsiderEmail, f.inactiveEmail, f.retiredEmail))

  "the endpoint without credentials" should {
    "answer 401 with WWW-Authenticate and the REST API's body, also to introspection" in {
      readApp { app =>
        val f = fixture
        forall(Seq(meQuery, "{ __schema { queryType { name } } }", "{ __type(name: \"Contest\") { name } }")) { query =>
          val result = f.gql(app, query)
          status(result) === UNAUTHORIZED
          header(WWW_AUTHENTICATE, result) === Some("Bearer")
          (json(result) \ "error").as[String] === "unauthenticated"
          codes(result) === Seq("UNAUTHENTICATED")
          (json(result) \ "data").toOption must beNone
        }
      }
    }
  }

  "the endpoint's methods and body" should {
    "answer 405 to GET and other methods, running nothing" in {
      readApp { app =>
        val f = fixture
        forall(Seq(GET, PUT, DELETE)) { method =>
          val result = route(app,
            FakeRequest(method, "/api/graphql?query=%7Bme%7Bid%7D%7D")
              .withSession(f.signedIn(f.rootEmail): _*))
            .get
          status(result) === METHOD_NOT_ALLOWED
          header("Allow", result) === Some("POST")
          (json(result) \ "data").toOption must beNone
        }
      }
    }

    "answer 401 to any method without a caller: the router's guard runs before the endpoint" in {
      readApp { app =>
        forall(Seq(GET, PUT, DELETE, POST)) { method =>
          val result = route(app, FakeRequest(method, "/api/graphql?query=%7Bme%7Bid%7D%7D")).get
          status(result) === UNAUTHORIZED
          header(WWW_AUTHENTICATE, result) === Some("Bearer")
          codes(result) === Seq("UNAUTHENTICATED")
        }
      }
    }

    "refuse a batch (an array body) with 400, and a document with two operations" in {
      readApp { app =>
        val f = fixture
        val batch = postJson(app, Json.arr(Json.obj("query" -> meQuery), Json.obj("query" -> meQuery)),
          session = f.signedIn(f.rootEmail))
        status(batch) === BAD_REQUEST
        (json(batch) \ "error").as[String] === "bad_request"
        messages(batch) === Seq("batch_not_supported")

        val two = postJson(app,
          Json.obj("query" -> "query A { me { id } } query B { me { isRoot } }",
            "operationName" -> "A"),
          session = f.signedIn(f.rootEmail))
        status(two) === OK
        messages(two) === Seq("one_operation_only")
        (json(two) \ "data").toOption must beNone
      }
    }

    "refuse another content type (415) and a body over the limit (413)" in {
      readApp { app =>
        val f = fixture
        val text = route(app,
          FakeRequest(POST, "/api/graphql").withSession(f.signedIn(f.rootEmail): _*)
            .withTextBody(Json.obj("query" -> meQuery).toString))
          .get
        status(text) === UNSUPPORTED_MEDIA_TYPE
        forall(Seq("application/graphql", "application/x-www-form-urlencoded", "multipart/form-data; boundary=x")) {
          ct =>
            val result = route(app,
              FakeRequest(POST, "/api/graphql").withSession(f.signedIn(f.rootEmail): _*)
                .withHeaders(CONTENT_TYPE -> ct).withBody(ByteString(meQuery)))
              .get
            status(result) === UNSUPPORTED_MEDIA_TYPE
            codes(result) === Seq("BAD_INPUT")
        }

        val oversized =
          postJson(app, Json.obj("query" -> ("{ me { id } }" + " " * 70000)), session = f.signedIn(f.rootEmail))
        status(oversized) === REQUEST_ENTITY_TOO_LARGE
        (json(oversized) \ "error").as[String] === "payload_too_large"
      }
    }
  }

  "me" should {
    "show a juror and an organizer themselves, their own email included" in {
      readApp { app =>
        val f = fixture
        forall(Seq(f.jurorEmail, f.organizerEmail)) { email =>
          val me = json(f.gql(app, meQuery, as = Some(email))) \ "data" \ "me"
          (me \ "id").as[String] === userId(email).toString
          (me \ "email").as[String] === email
          (me \ "isRoot").as[Boolean] must beFalse
          (me \ "currentContestId").as[String] === f.first.toString
          (me \ "authMethod").as[String] === "SESSION"
        }
      }
    }
  }

  "contests" should {
    "page with offset and limit, a limit over 200 clamped" in {
      readApp { app =>
        val f = fixture
        val page = json(f.gql(app, "{ contests(offset: 1, limit: 1) { totalCount offset limit items { id } } }",
          as = Some(f.rootEmail))) \ "data" \ "contests"
        (page \ "totalCount").as[Int] === 3
        ids((page \ "items").get) === Seq(f.retired) // the middle year, not the middle id
        val clamped = json(f.gql(app, "{ contests(limit: 100000) { limit items { id } } }", as = Some(f.rootEmail)))
        (clamped \ "data" \ "contests" \ "limit").as[Int] === 200
      }
    }
  }

  "contest(id)" should {
    "answer a contest the caller is not in as a missing one, logging the denial with the error's reference" in {
      readApp { app =>
        val f = fixture
        val cases = Seq(f.jurorEmail -> f.second, f.outsiderEmail -> f.first, f.inactiveEmail -> f.first,
          f.retiredEmail -> f.retired).map { case (email, id) => email -> id.toString }
        forall(cases) { case (email, id) =>
          val (result, lines) = withAuthzLog(Every)(ready(f.ask(app, email, id)))
          status(result) === OK
          (json(result) \ "data" \ "contest").get === JsNull
          codes(result) === Seq("NOT_FOUND")
          messages(result) === Seq("not_found")
          val reference = (errors(result).head \ "extensions" \ "reference").as[String]
          reference must beMatching("[0-9a-f]{8}")
          lines.filter(_.contains(s"ref=$reference")) must haveSize(1)
          lines.find(_.contains(s"ref=$reference")).get must (startWith("WARN") and contain(s"contest:$id") and
            contain("auth=session"))
        }
      }
    }

    "answer a missing contest and an id that is no number the same way, with a reference, logging no denial" in {
      readApp { app =>
        val f = fixture
        forall(Seq("999", "abc", "-1")) { id =>
          val (result, lines) = withAuthzLog(Every)(ready(f.ask(app, f.jurorEmail, id)))
          (json(result) \ "data" \ "contest").get === JsNull
          codes(result) === Seq("NOT_FOUND")
          (errors(result).head \ "extensions" \ "reference").as[String] must beMatching("[0-9a-f]{8}")
          lines must beEmpty
        }
      }
    }

    "show a juror only their rounds once distributed; the organizer, the admin and root all rounds" in {
      readApp { app =>
        val f = fixture
        val r = f.rounds
        val first = f.first.toString
        roundIds(f.ask(app, f.jurorEmail, first)) === Seq(r.open)
        roundIds(f.ask(app, f.organizerEmail, first)) === Seq(r.open, r.distributing, r.others)
        roundIds(f.ask(app, f.adminEmail, first)) === Seq(r.open, r.distributing, r.others)
        roundIds(f.ask(app, f.rootEmail, first)) === Seq(r.open, r.distributing, r.others)
        val retired = f.ask(app, f.rootEmail, f.retired.toString)
        (json(retired) \ "data" \ "contest" \ "id").as[String] === f.retired.toString
      }
    }

    "log one denial line per request, however many fields are denied, all carrying its reference" in {
      readApp { app =>
        val f = fixture
        val (result, lines) = withAuthzLog(Every)(ready(f.gql(app,
          s"{ a: contest(id: ${f.second}) { id } b: contest(id: ${f.second}) { id } c: contest(id: ${f.retired}) { id } }",
          as = Some(f.jurorEmail))))
        codes(result) === Seq("NOT_FOUND", "NOT_FOUND", "NOT_FOUND")
        val references = errors(result).map(e => (e \ "extensions" \ "reference").as[String]).distinct
        references must haveSize(1)
        lines.filter(_.contains("authorization_denied ")) must haveSize(1)
        lines.filter(_.contains("authorization_denied_repeated")) === Seq(
          s"WARN authorization_denied_repeated ref=${references.head} accountId=${userId(f.jurorEmail)} " +
            "more=2 resource=\"api:graphql\" auth=session")
      }
    }

    "judge each contest in its own role, two contests in one request" in {
      readApp { app =>
        val f = fixture
        val r = f.rounds
        val both =
          f.gql(app, s"{ a: contest(id: ${f.first}) { rounds { id } } b: contest(id: ${f.second}) { rounds { id } } }",
            as = Some(f.adminEmail))
        roundIds(both, "a") === Seq(r.open, r.distributing, r.others)
        roundIds(both, "b") === Seq(r.mineSecond)
      }
    }
  }

  "a session's mutation" should {
    "pass the token rule and fail validation: the schema has no mutations yet" in {
      readApp { app =>
        val f = fixture
        val result = f.gql(app, "mutation { me { id } }", as = Some(f.rootEmail))
        status(result) === OK
        codes(result) === Seq("BAD_INPUT")
        messages(result) === Seq("invalid_query")
      }
    }
  }

  "introspection" should {
    "be open to a signed-in juror (the schema is not secret)" in {
      readApp { app =>
        val f = fixture
        val result = f.gql(app, RenderSchema.IntrospectionQuery, as = Some(f.jurorEmail))
        status(result) === OK
        errors(result) must beEmpty
        (json(result) \ "data" \ "__schema" \ "queryType" \ "name").as[String] === "Query"
      }
    }
  }

  "the limits" should {
    "refuse a deep query, an alias flood, deep introspection and an over-complex query before running them" in {
      readApp { app =>
        val f = fixture
        val deep = f.gql(app, "{ a { b { c { d { e { f { g { h { i } } } } } } } } }", as = Some(f.rootEmail))
        messages(deep) === Seq("query_too_deep")
        val aliases = f.gql(app, (1 to 31).map(i => s"a$i: me { id }").mkString("{ ", " ", " }"), as = Some(f.rootEmail))
        messages(aliases) === Seq("too_many_aliases")
        val introspection =
          f.gql(app, "{ __type(name: \"Query\") { fields { type { fields { type { fields { name } } } } } } }",
            as = Some(f.jurorEmail))
        messages(introspection) === Seq("introspection_too_deep")
        // 200 contests, each with 20 rounds of 5 fields: over the budget of 5000
        val complex = f.gql(app, "{ contests(limit: 200) { items { id rounds { id number title status kind } } } }",
          as = Some(f.rootEmail))
        messages(complex) === Seq("query_too_complex")
        codes(complex) === Seq("BAD_INPUT")
        (json(complex) \ "data").toOption must beNone
        // the same with a smaller page passes
        errors(f.gql(app, "{ contests(limit: 20) { items { id rounds { id number title status kind } } } }",
          as = Some(f.rootEmail))) must beEmpty
      }
    }

    // which brackets count, and the document rules (unused or duplicate fragments): GraphQLSchemaSpec's, as values
    "refuse a document nested deeper than the parser should see, the app still answering" in {
      readApp { app =>
        val f = fixture
        val result = f.gql(app, "{a" * 30000, as = Some(f.jurorEmail))
        status(result) === OK
        messages(result) === Seq("query_too_deep")
        status(f.gql(app, meQuery, as = Some(f.jurorEmail))) === OK
      }
    }

    "refuse a fragment bomb of spreads only, and count a limit given as a variable" in {
      readApp { app =>
        val f = fixture
        val bomb = (0 until 40).map(i => s"fragment F$i on Query { ...F${i + 1} ...F${i + 1} }").mkString(" ") +
          " fragment F40 on Query { me { id } } query { ...F0 }"
        messages(f.gql(app, bomb, as = Some(f.jurorEmail))) === Seq("query_too_large")
        val byVariable = f.gql(app,
          "query Q($n: Int) { contests(limit: $n) { items { id rounds { id number title status kind } } } }",
          as = Some(f.rootEmail), variables = Json.obj("n" -> 200))
        messages(byVariable) === Seq("query_too_complex")
      }
    }

    "answer a variable of the wrong type and an unknown operation name with a key, never their text" in {
      readApp { app =>
        val f = fixture
        val coercion = f.gql(app, "query Q($id: ID!) { contest(id: $id) { id } }", as = Some(f.jurorEmail),
          variables = Json.obj("id" -> Json.obj("x" -> "secret-text")))
        codes(coercion) === Seq("BAD_INPUT")
        contentAsString(coercion) must not(contain("secret-text"))
        val unknownOperation =
          postJson(app, Json.obj("query" -> "query Q { me { id } }", "operationName" -> "secret-name"),
            session = f.signedIn(f.jurorEmail))
        codes(unknownOperation) === Seq("BAD_INPUT")
        contentAsString(unknownOperation) must not(contain("secret-name"))
      }
    }

    "answer a syntax or validation error with a key, never the query's text" in {
      readApp { app =>
        val f = fixture
        val syntax = f.gql(app, "{ me { id \"injected-text", as = Some(f.rootEmail))
        messages(syntax) === Seq("query_syntax")
        contentAsString(syntax) must not(contain("injected-text"))
        val invalid = f.gql(app, "{ me { injectedField } }", as = Some(f.rootEmail))
        messages(invalid) === Seq("invalid_query")
        (errors(invalid).head \ "extensions" \ "rule").as[String] === "UndefinedField"
        contentAsString(invalid) must not(contain("injectedField"))
      }
    }

    "time out a slow run, the pool usable afterwards" in {
      readApp { app =>
        val f = fixture
        val controller = app.injector.instanceOf[GraphQLController]
        val never = Promise[Int]().future
        val outcome = Await.ready(controller.withTimeout(never, 50.millis), 5.seconds).value.get
        outcome.failed.get must beAnInstanceOf[TimeoutException]
        controller.settings.timeout === 20.seconds
        status(f.gql(app, meQuery, as = Some(f.rootEmail))) === OK
      }
    }
  }
}
