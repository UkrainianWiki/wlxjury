package graphql

import play.api.Application
import play.api.libs.json.{JsNull, Json}
import play.api.test.FakeRequest
import testkit.ReadOnlyFixtureSpec

import scala.concurrent.duration._
import scala.concurrent.{Await, Promise, TimeoutException}

/** The examples of [[GraphQLApiSpec]] that only read: `POST /api/graphql` without credentials, its
  * methods and bodies, what a juror and an organizer see of `me`, paging `contests`, a contest's rounds
  * by role and the denials logged with the error's reference, a session's mutation, introspection and
  * the limits. The fixture is built once ([[testkit.ReadOnlyFixtureSpec]]); a token's request writes
  * (`api_token.last_used_at`), so those examples stay in [[GraphQLApiSpec]].
  */
class GraphQLApiReadSpec extends ReadOnlyFixtureSpec[GraphQLApiFixture.Rounds] {

  import GraphQLApiFixture.{
    Rounds,
    adminEmail,
    ask,
    codes,
    errors,
    gql,
    ids,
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
    signedIn,
    userId,
    withAuthzLog
  }

  override protected def buildFixture(app: Application): Rounds = GraphQLApiFixture.setUp()

  "the endpoint without credentials" should {
    "answer 401 with WWW-Authenticate and the REST API's body, also to introspection" in {
      readApp { app =>
        forall(Seq(meQuery, "{ __schema { queryType { name } } }", "{ __type(name: \"Contest\") { name } }")) { query =>
          val result = gql(app, query)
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
        forall(Seq(GET, PUT, DELETE)) { method =>
          val result = route(app,
            FakeRequest(method, "/api/graphql?query=%7Bme%7Bid%7D%7D")
              .withSession(signedIn(rootEmail): _*))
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
        val batch = postJson(app, Json.arr(Json.obj("query" -> meQuery), Json.obj("query" -> meQuery)),
          session = signedIn(rootEmail))
        status(batch) === BAD_REQUEST
        (json(batch) \ "error").as[String] === "bad_request"
        messages(batch) === Seq("batch_not_supported")

        val two = postJson(app,
          Json.obj("query" -> "query A { me { id } } query B { me { isRoot } }",
            "operationName" -> "A"),
          session = signedIn(rootEmail))
        status(two) === OK
        messages(two) === Seq("one_operation_only")
        (json(two) \ "data").toOption must beNone
      }
    }

    "refuse another content type (415) and a body over the limit (413)" in {
      readApp { app =>
        val text = route(app,
          FakeRequest(POST, "/api/graphql").withSession(signedIn(rootEmail): _*)
            .withTextBody(Json.obj("query" -> meQuery).toString))
          .get
        status(text) === UNSUPPORTED_MEDIA_TYPE
        forall(Seq("application/graphql", "application/x-www-form-urlencoded", "multipart/form-data; boundary=x")) {
          ct =>
            val result = route(app,
              FakeRequest(POST, "/api/graphql").withSession(signedIn(rootEmail): _*)
                .withHeaders(CONTENT_TYPE -> ct).withBody(org.apache.pekko.util.ByteString(meQuery)))
              .get
            status(result) === UNSUPPORTED_MEDIA_TYPE
            codes(result) === Seq("BAD_INPUT")
        }

        val oversized = postJson(app, Json.obj("query" -> ("{ me { id } }" + " " * 70000)), session = signedIn(rootEmail))
        status(oversized) === REQUEST_ENTITY_TOO_LARGE
        (json(oversized) \ "error").as[String] === "payload_too_large"
      }
    }
  }

  "me" should {
    "show a juror and an organizer themselves, their own email included" in {
      readApp { app =>
        forall(Seq(jurorEmail, organizerEmail)) { email =>
          val me = json(gql(app, meQuery, as = Some(email))) \ "data" \ "me"
          (me \ "id").as[String] === userId(email).toString
          (me \ "email").as[String] === email
          (me \ "isRoot").as[Boolean] must beFalse
          (me \ "currentContestId").as[String] === "10"
          (me \ "authMethod").as[String] === "SESSION"
        }
      }
    }
  }

  "contests" should {
    "page with offset and limit, a limit over 200 clamped" in {
      readApp { app =>
        val page = json(gql(app, "{ contests(offset: 1, limit: 1) { totalCount offset limit items { id } } }",
          as = Some(rootEmail))) \ "data" \ "contests"
        (page \ "totalCount").as[Int] === 3
        ids((page \ "items").get) === Seq(20)
        val clamped = json(gql(app, "{ contests(limit: 100000) { limit items { id } } }", as = Some(rootEmail)))
        (clamped \ "data" \ "contests" \ "limit").as[Int] === 200
      }
    }
  }

  "contest(id)" should {
    "answer a contest the caller is not in as a missing one, logging the denial with the error's reference" in {
      readApp { app =>
        val cases = Seq(jurorEmail -> "20", outsiderEmail -> "10", inactiveEmail -> "10", retiredEmail -> "30")
        forall(cases) { case (email, id) =>
          val (result, lines) = withAuthzLog(ready(ask(app, email, id)))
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
        forall(Seq("999", "abc", "-1")) { id =>
          val (result, lines) = withAuthzLog(ready(ask(app, jurorEmail, id)))
          (json(result) \ "data" \ "contest").get === JsNull
          codes(result) === Seq("NOT_FOUND")
          (errors(result).head \ "extensions" \ "reference").as[String] must beMatching("[0-9a-f]{8}")
          lines must beEmpty
        }
      }
    }

    "show a juror only their rounds once distributed; the organizer, the admin and root all rounds" in {
      readApp { app =>
        fixture match {
          case Rounds(open10, distributing10, others10, _, _) =>
            roundIds(ask(app, jurorEmail, "10")) === Seq(open10)
            roundIds(ask(app, organizerEmail, "10")) === Seq(open10, distributing10, others10)
            roundIds(ask(app, adminEmail, "10")) === Seq(open10, distributing10, others10)
            roundIds(ask(app, rootEmail, "10")) === Seq(open10, distributing10, others10)
            val retired = ask(app, rootEmail, "30")
            (json(retired) \ "data" \ "contest" \ "id").as[String] === "30"
        }
      }
    }

    "log one denial line per request, however many fields are denied, all carrying its reference" in {
      readApp { app =>
        val (result, lines) = withAuthzLog(ready(gql(app,
          "{ a: contest(id: 20) { id } b: contest(id: 20) { id } c: contest(id: 30) { id } }", as = Some(jurorEmail))))
        codes(result) === Seq("NOT_FOUND", "NOT_FOUND", "NOT_FOUND")
        val references = errors(result).map(e => (e \ "extensions" \ "reference").as[String]).distinct
        references must haveSize(1)
        lines.filter(_.contains("authorization_denied ")) must haveSize(1)
        lines.filter(_.contains("authorization_denied_repeated")) === Seq(
          s"WARN authorization_denied_repeated ref=${references.head} " +
            "more=2 resource=\"api:graphql\" auth=session")
      }
    }

    "judge each contest in its own role, two contests in one request" in {
      readApp { app =>
        val r = fixture
        val both = gql(app, "{ a: contest(id: 10) { rounds { id } } b: contest(id: 20) { rounds { id } } }",
          as = Some(adminEmail))
        roundIds(both, "a") === Seq(r.open10, r.distributing10, r.others10)
        roundIds(both, "b") === Seq(r.mine20)
      }
    }
  }

  "a session's mutation" should {
    "pass the token rule and fail validation: the schema has no mutations yet" in {
      readApp { app =>
        val result = gql(app, "mutation { me { id } }", as = Some(rootEmail))
        status(result) === OK
        codes(result) === Seq("BAD_INPUT")
        messages(result) === Seq("invalid_query")
      }
    }
  }

  "introspection" should {
    "be open to a signed-in juror (the schema is not secret)" in {
      readApp { app =>
        val result = gql(app, RenderSchema.IntrospectionQuery, as = Some(jurorEmail))
        status(result) === OK
        errors(result) must beEmpty
        (json(result) \ "data" \ "__schema" \ "queryType" \ "name").as[String] === "Query"
      }
    }
  }

  "the limits" should {
    "refuse a deep query, an alias flood, deep introspection and an over-complex query before running them" in {
      readApp { app =>
        val deep = gql(app, "{ a { b { c { d { e { f { g { h { i } } } } } } } } }", as = Some(rootEmail))
        messages(deep) === Seq("query_too_deep")
        val aliases = gql(app, (1 to 31).map(i => s"a$i: me { id }").mkString("{ ", " ", " }"), as = Some(rootEmail))
        messages(aliases) === Seq("too_many_aliases")
        val introspection =
          gql(app, "{ __type(name: \"Query\") { fields { type { fields { type { fields { name } } } } } } }",
            as = Some(jurorEmail))
        messages(introspection) === Seq("introspection_too_deep")
        // 200 contests, each with 20 rounds of 5 fields: over the budget of 5000
        val complex = gql(app, "{ contests(limit: 200) { items { id rounds { id number title status kind } } } }",
          as = Some(rootEmail))
        messages(complex) === Seq("query_too_complex")
        codes(complex) === Seq("BAD_INPUT")
        (json(complex) \ "data").toOption must beNone
        // the same with a smaller page passes
        errors(gql(app, "{ contests(limit: 20) { items { id rounds { id number title status kind } } } }",
          as = Some(rootEmail))) must beEmpty
      }
    }

    "refuse a document nested deeper than the parser should see, the app still answering" in {
      readApp { app =>
        forall(Seq("{a" * 30000, "{ contest(id: " + "[" * 30000 + ") { id } }")) { query =>
          val result = gql(app, query, as = Some(jurorEmail))
          status(result) === OK
          messages(result) === Seq("query_too_deep")
        }
        status(gql(app, meQuery, as = Some(jurorEmail))) === OK
      }
    }

    "refuse an unused fragment bomb before validation" in {
      readApp { app =>
        val unused = (0 until 40).map(i => s"fragment F$i on Query { ...F${i + 1} ...F${i + 1} }").mkString(" ") +
          " fragment F40 on Query { me { id } } query { me { id } }"
        messages(gql(app, unused, as = Some(jurorEmail))) === Seq("unused_fragment")
      }
    }

    "refuse a fragment bomb of spreads only, and count a limit given as a variable" in {
      readApp { app =>
        val bomb = (0 until 40).map(i => s"fragment F$i on Query { ...F${i + 1} ...F${i + 1} }").mkString(" ") +
          " fragment F40 on Query { me { id } } query { ...F0 }"
        messages(gql(app, bomb, as = Some(jurorEmail))) === Seq("query_too_large")
        val byVariable = gql(app,
          "query Q($n: Int) { contests(limit: $n) { items { id rounds { id number title status kind } } } }",
          as = Some(rootEmail), variables = Json.obj("n" -> 200))
        messages(byVariable) === Seq("query_too_complex")
      }
    }

    "answer a variable of the wrong type and an unknown operation name with a key, never their text" in {
      readApp { app =>
        val coercion = gql(app, "query Q($id: ID!) { contest(id: $id) { id } }", as = Some(jurorEmail),
          variables = Json.obj("id" -> Json.obj("x" -> "secret-text")))
        codes(coercion) === Seq("BAD_INPUT")
        contentAsString(coercion) must not(contain("secret-text"))
        val unknownOperation =
          postJson(app, Json.obj("query" -> "query Q { me { id } }", "operationName" -> "secret-name"),
            session = signedIn(jurorEmail))
        codes(unknownOperation) === Seq("BAD_INPUT")
        contentAsString(unknownOperation) must not(contain("secret-name"))
      }
    }

    "answer a syntax or validation error with a key, never the query's text" in {
      readApp { app =>
        val syntax = gql(app, "{ me { id \"injected-text", as = Some(rootEmail))
        messages(syntax) === Seq("query_syntax")
        contentAsString(syntax) must not(contain("injected-text"))
        val invalid = gql(app, "{ me { injectedField } }", as = Some(rootEmail))
        messages(invalid) === Seq("invalid_query")
        (errors(invalid).head \ "extensions" \ "rule").as[String] === "UndefinedField"
        contentAsString(invalid) must not(contain("injectedField"))
      }
    }

    "time out a slow run, the pool usable afterwards" in {
      readApp { app =>
        val controller = app.injector.instanceOf[GraphQLController]
        val never = Promise[Int]().future
        val outcome = Await.ready(controller.withTimeout(never, 50.millis), 5.seconds).value.get
        outcome.failed.get must beAnInstanceOf[TimeoutException]
        controller.settings.timeout === 20.seconds
        status(gql(app, meQuery, as = Some(rootEmail))) === OK
      }
    }
  }
}
