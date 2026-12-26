package api

import controllers.Secured
import db.scalikejdbc.User
import graphql.GraphQLController
import modules.BlockingExecutionContext
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import play.api.Application
import play.api.http.{HttpConfiguration, SecretConfiguration}
import play.api.libs.crypto.DefaultCookieSigner
import play.api.libs.json.{JsValue, Json}
import play.api.libs.streams.Accumulator
import play.api.mvc.{
  Cookie,
  DefaultSessionCookieBaker,
  EssentialAction,
  Handler,
  RequestHeader,
  Result,
  Results,
  Session
}
import play.api.routing.Router
import play.api.test.FakeRequest
import sttp.model.Method
import sttp.tapir.AnyEndpoint
import sttp.tapir.EndpointIO
import testkit.ScopedAppDbSpec
import testkit.TestData
import testkit.TestPasswords
import testkit.Unique

import java.lang.reflect.Modifier
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/** A tripwire for routes under `/api` reached without a caller ([[ApiRouter]]), not a proof: the
  * router takes only Tapir's endpoints ([[Api]], each authorized by `Api.secured`,
  * `api.ApiEndpointScopeSpec`) and route groups whose handlers take the caller ([[CallerRoutes]]),
  * mounted through [[ApiRouter.guarded]], which resolves the caller first and never runs the handler
  * without one. It checks what the router does and what its parts are as values, never the text of
  * the code (testing practices §4.1a):
  *
  *  - the router's dependencies by reflection, and its groups are exactly those it takes;
  *  - `Api.routes` is Tapir's Play interpreter itself (no route composed around it), and every
  *    endpoint it serves is an API endpoint with a security input, its 404, or a GET of the docs
  *    without one; each API endpoint, at its own method and path, is a 401 without a caller;
  *  - the router's answers, without a caller, to every method of a set of probe paths (each of the
  *    app's routes, each API endpoint, the groups' paths as listed here, each group serving one of
  *    them, the docs, made-up ones): a group's path gets the group's 401, any other the answer
  *    Tapir's API gives, which is an endpoint's 401, a 400 for a path that doesn't decode, or the
  *    JSON 404 (the docs aside);
  *  - a group's handler runs with the request's own caller, and forged or foreign credentials get
  *    the group's 401.
  *
  * What it does not catch: a route written into [[ApiRouter]] itself at a path no probe uses (a
  * partial function's paths can't be listed, and reading its structure would be reading the code), and
  * an endpoint passed to Tapir's interpreter without going through `Api.serverEndpoints`. A reviewer
  * still checks a new route.
  */
class ApiRouterGuardSpec extends ScopedAppDbSpec {

  /** A group whose handler records the caller it ran with, and answers 200. */
  private class Recording extends CallerRoutes {
    val ranWith = new AtomicReference[Option[ApiAuth.Caller]](None)
    def callerRoutes: PartialFunction[RequestHeader, ApiAuth.Caller => EssentialAction] = {
      case r if r.path == "/probe" =>
        caller =>
          EssentialAction { _ =>
            ranWith.set(Some(caller))
            Accumulator.done(Results.Ok("ran"))
          }
    }
    def noCaller: Result = Results.Unauthorized("no caller")
    def callerUnavailable(e: Throwable): Result = Results.InternalServerError("unavailable")
  }

  private val caller = ApiAuth.Caller(User("u", "u@example.com", Some(7L)), ApiAuth.BySession)

  /** The router's constructor parameter types that are route groups. */
  private val groupTypes: Seq[Class[_]] =
    classOf[ApiRouter].getConstructors.toSeq.flatMap(_.getParameterTypes.toSeq)
      .filter(classOf[CallerRoutes].isAssignableFrom)

  private val methods = Seq(GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS)

  /** The groups' paths, probed with every method; each group must serve one of them. */
  private val groupPaths = Seq("/graphql", "/graphql/", "/graphql/1", "/GraphQL")

  /** An answer, comparable: its status, headers and body (a log reference masked). */
  private case class Answer(status: Int, headers: Map[String, String], body: String) {
    def json: Option[JsValue] = Try(Json.parse(body)).toOption
    def error: Option[String] = json.flatMap(j => (j \ "error").asOpt[String])
    def unauthenticated: Boolean =
      status == UNAUTHORIZED && error.contains("unauthenticated") && headers.get(WWW_AUTHENTICATE).contains("Bearer")
  }

  private def answer(result: Future[Result])(implicit mat: Materializer): Answer =
    Answer(status(result), headers(result),
      contentAsString(result).replaceAll(""""reference"\s*:\s*"[^"]*"""", "\"reference\":\"_\""))

  /** `handler`'s answer to `request`, with `body`. */
  private def run(handler: Handler, request: RequestHeader, body: ByteString = ByteString.empty)(implicit
      mat: Materializer): Answer = handler match {
    case action: EssentialAction => answer(action(request).run(Source.single(body)))
    case other                   => throw new IllegalStateException(s"not an action: ${other.getClass.getName}")
  }

  /** An endpoint's path with each path parameter as `1`. */
  private def pathOf(
      e: AnyEndpoint): String = e.showPathTemplate(showPathParam = (_, _) => "1", showQueryParam = None)

  /** Whether `e` has a security input (`Api.secured`'s request): Tapir's default is empty. */
  private def hasSecurityInput(e: AnyEndpoint): Boolean = e.securityInput match {
    case _: EndpointIO.Empty[_] => false
    case _                      => true
  }

  /** The paths probed below `/api`: each of the app's routes (an action someone might mount here
    * inline), each API endpoint, the groups' paths, the docs, and made-up ones; dynamic parts as `1`.
    */
  private def probePaths(app: Application, api: Api): Seq[String] = {
    val appRoutes = app.injector.instanceOf[Router].documentation.map(_._2)
      .map(_.replaceAll("""\$[A-Za-z0-9_]+<[^>]*>""", "1"))
    val endpoints = api.apiEndpoints.map(e => pathOf(e.endpoint))
    val docs = Seq("/docs", "/docs/", "/docs/index.html", "/docs/docs.yaml", "/docs/swagger-initializer.js")
    val madeUp = Seq("/", "/api", "/admin", "/upload", "/export", "/webhook", "/health", "/metrics", "/token",
      "/tokens", "/graphiql", "/v1/contests", "/contests/1/rounds", "/rounds/1", "/users", "/me",
      "/contests/not-a-number", "/no-such-path", "/no-such/path/below")
    (appRoutes ++ endpoints ++ groupPaths ++ docs ++ madeUp).distinct
  }

  private def isDocs(path: String): Boolean = path == "/docs" || path.startsWith("/docs/")

  "the API router" should {

    "take only Tapir's API and CallerRoutes groups (and its execution contexts), its routes final" in {
      val allowed = Set[Class[_]](classOf[Api], classOf[BlockingExecutionContext], classOf[ExecutionContext],
        classOf[Materializer])
      val parameters = classOf[ApiRouter].getConstructors.toSeq.flatMap(_.getParameterTypes.toSeq)
      val others = parameters.filterNot(t => allowed(t) || classOf[CallerRoutes].isAssignableFrom(t))
      (others must beEmpty) and
        (groupTypes must not(beEmpty)) and
        (Modifier.isFinal(classOf[ApiRouter].getMethod("routes").getModifiers) must beTrue)
    }

    "mount exactly the CallerRoutes groups it takes, GraphQL's included" in {
      testDbApp { app =>
        val router = app.injector.instanceOf[ApiRouter]
        (groupTypes must contain(classOf[GraphQLController])) and
          // a group built inside the router, not taken, fails here
          (router.callerRoutes.map(_.getClass).toSet === groupTypes.toSet)
      }
    }

    "answer, without a caller, a group's path with the group's 401 and any other request as Tapir's API" in {
      testDbApp { app =>
        implicit val mat: Materializer = app.materializer
        val router = app.injector.instanceOf[ApiRouter]
        val api = app.injector.instanceOf[Api]
        // the groups as the injector gives them, not as the router lists them
        val groups = groupTypes.map(t => app.injector.instanceOf(t).asInstanceOf[CallerRoutes])
        val requests = for (path <- probePaths(app, api); method <- methods) yield FakeRequest(method, path)
        val compared = requests.map { request =>
          val expected = groups.find(_.callerRoutes.isDefinedAt(request)) match {
            case Some(group) => answer(Future.successful(group.noCaller))
            case None        => run(api.routes(request), request)
          }
          val actual = if (router.routes.isDefinedAt(request)) Some(run(router.routes(request), request)) else None
          (request, expected, actual)
        }
        def served(r: RequestHeader) = groups.exists(_.callerRoutes.isDefinedAt(r))
        // not vacuous: the probes reach each group, an endpoint's 401 and the API's 404
        forall(groups)(g => compared.exists { case (r, _, _) => g.callerRoutes.isDefinedAt(r) } must beTrue) and
          (compared.exists { case (r, e, _) => !served(r) && e.status == UNAUTHORIZED } must beTrue) and
          (compared.exists { case (_, e, _) => e.status == NOT_FOUND && e.error.contains("not_found") } must beTrue) and
          (compared.collect { case (r, e, _) if served(r) => e.status }.distinct === Seq(UNAUTHORIZED)) and
          (compared.collect { case (r, e, a) if !a.contains(e) => s"${r.method} ${r.path}: $a, expected $e" }
            must beEmpty)
      }
    }

    "run a group's handler only with a caller: none is the group's 401, a failure its server error" in {
      testDbApp { app =>
        implicit val mat: Materializer = app.materializer
        implicit val ec: ExecutionContext = app.actorSystem.dispatcher
        def runGuarded(resolve: RequestHeader => Option[ApiAuth.Caller]) = {
          val group = new Recording
          val routes = ApiRouter.guarded(group, resolve, ec)
          val request = FakeRequest(POST, "/probe")
          val result = run(routes(request), request)
          (result.status, result.body, group.ranWith.get)
        }
        (runGuarded(_ => None) === ((UNAUTHORIZED, "no caller", None))) and
          (runGuarded(_ => throw new RuntimeException("db down")) === ((INTERNAL_SERVER_ERROR, "unavailable",
            None))) and
          (runGuarded(_ => Some(caller)) === ((OK, "ran", Some(caller)))) and
          // a path the group doesn't serve is not taken
          (ApiRouter.guarded(new Recording, _ => Some(caller), ec).isDefinedAt(FakeRequest(GET, "/other")) must beFalse)
      }
    }

    "run GraphQL's handler with the request's own caller, and without one not at all" in {
      testDbApp { app =>
        implicit val mat: Materializer = app.materializer
        val rootEmail = Unique.email("root")
        val root = TestData.createAccount(User(rootEmail, rootEmail,
          password = Some(TestPasswords.secretHash), isRoot = true))
        val router = app.injector.instanceOf[ApiRouter]
        val graphqlController = app.injector.instanceOf[GraphQLController]
        val query = ByteString(Json.obj("query" -> "{ me { id } }").toString)
        def post(request: FakeRequest[_]) = {
          val withType = request.withHeaders(CONTENT_TYPE -> "application/json", CONTENT_LENGTH -> query.length.toString)
          run(router.routes(withType), withType, query)
        }
        val signedIn = post(FakeRequest(POST, "/graphql").withSession(Secured.UserName -> rootEmail))
        val signedOut = post(FakeRequest(POST, "/graphql"))
        (signedIn.status === OK) and
          (signedIn.json.flatMap(j => (j \ "data" \ "me" \ "id").asOpt[String]) === Some(root.getId.toString)) and
          (signedOut === answer(Future.successful(graphqlController.noCaller)))
      }
    }
  }

  "the API" should {

    "be Tapir's Play interpreter itself, over its own endpoints, the docs and its 404 only" in {
      testDbApp { app =>
        val api = app.injector.instanceOf[Api]
        val own = api.apiEndpoints.toSet
        val others = api.serverEndpoints.filterNot(e => own(e) || (e eq api.notFound))
        // a route composed around the interpreter (orElse, Router.from) is another class
        (api.routes.getClass.getName must startWith("sttp.tapir.server.play.")) and
          (api.serverEndpoints must contain(api.notFound)) and
          (api.serverEndpoints must containAllOf(api.apiEndpoints)) and
          forall(api.apiEndpoints)(e =>
            (e.endpoint.showDetail -> hasSecurityInput(e.endpoint)) === (e.endpoint.showDetail -> true)) and
          // anything else is a GET of the docs, public by design
          (others must not(beEmpty)) and
          forall(others) { e =>
            (e.endpoint.showDetail -> (e.endpoint.method.contains(Method.GET) && isDocs(pathOf(e.endpoint)) &&
              !hasSecurityInput(e.endpoint))) === (e.endpoint.showDetail -> true)
          }
      }
    }

    "answer each endpoint, at its own method and path, without a caller with 401" in {
      testDbApp { app =>
        implicit val mat: Materializer = app.materializer
        val api = app.injector.instanceOf[Api]
        val answers = api.apiEndpoints.map { e =>
          val request = FakeRequest(e.endpoint.method.fold(GET)(_.method), pathOf(e.endpoint))
          s"${request.method} ${request.path}" -> run(api.routes(request), request)
        }
        (answers must not(beEmpty)) and
          (answers.collect { case (r, a) if !a.unauthenticated => s"$r: $a" } must beEmpty)
      }
    }

    "answer, without a caller, every other probe but the docs with an endpoint's 401, a 400 for a path that " +
      "doesn't decode, or its JSON 404" in {
        testDbApp { app =>
          implicit val mat: Materializer = app.materializer
          val api = app.injector.instanceOf[Api]
          val own = api.apiEndpoints.map(e => e.endpoint.method.fold(GET)(_.method) -> pathOf(e.endpoint)).toSet
          // HEAD has no body to read the error from
          val requests = for {
            path <- probePaths(app, api).filterNot(isDocs)
            method <- methods if method != HEAD && !own((method, path))
          } yield FakeRequest(method, path)
          val answers = requests.map(r => r -> (if (api.routes.isDefinedAt(r)) Some(run(api.routes(r), r)) else None))
          def tapirs(a: Answer) =
            a.unauthenticated ||
              // a contest id that is not a number (`/contests/save`): Tapir's decode failure, before the caller
              (a.status == BAD_REQUEST && a.error.contains("bad_request")) ||
              (a.status == NOT_FOUND && a.error.contains("not_found"))
          // not vacuous: the probes reach the 404 and a path that doesn't decode (`/contests/not-a-number`)
          (answers.exists(_._2.exists(_.status == NOT_FOUND)) must beTrue) and
            (answers.exists(_._2.exists(_.status == BAD_REQUEST)) must beTrue) and
            (answers.collect { case (r, a) if !a.exists(tapirs) => s"${r.method} ${r.path}: $a" } must beEmpty)
        }
      }
  }

  "the app" should {

    "route /api to the API router: a group's path gets its 401, another path the API's JSON 404" in {
      testDbApp { app =>
        implicit val mat: Materializer = app.materializer
        val graphqlController = app.injector.instanceOf[GraphQLController]
        val noCaller = answer(route(app, FakeRequest(POST, "/api/graphql")).get)
        val elsewhere = answer(route(app, FakeRequest(GET, "/api/no-such-path")).get)
        val expected = answer(Future.successful(graphqlController.noCaller))
        (noCaller.status === expected.status) and (noCaller.body === expected.body) and
          (elsewhere.status === NOT_FOUND) and (elsewhere.error === Some("not_found"))
      }
    }

    "answer a group's path with its 401 to forged or foreign credentials, and run it for a signed session" in {
      testDbApp { app =>
        implicit val mat: Materializer = app.materializer
        val rootEmail = Unique.email("root")
        val root = TestData.createAccount(User(rootEmail, rootEmail,
          password = Some(TestPasswords.secretHash), isRoot = true))
        val graphqlController = app.injector.instanceOf[GraphQLController]
        val expected = answer(Future.successful(graphqlController.noCaller))
        val sessionConfig = app.injector.instanceOf[HttpConfiguration].session
        val wrongSecret = SecretConfiguration(secret = "a-secret-that-is-not-the-application-secret-0123456789")
        val forgedSession =
          new DefaultSessionCookieBaker(sessionConfig, wrongSecret, new DefaultCookieSigner(wrongSecret))
            .encodeAsCookie(Session(Map(Secured.UserName -> rootEmail)))
        val query = Json.obj("query" -> "{ me { id } }")
        def post(path: String, headers: (String, String)*)(cookies: Cookie*) =
          answer(route(app,
            FakeRequest(POST, path).withHeaders(headers: _*).withCookies(cookies: _*)
              .withJsonBody(query))
            .get)
        val hostile = Seq(
          "a bogus Bearer token" -> post("/api/graphql", AUTHORIZATION -> "Bearer wlxj_not-a-token")(),
          "a Basic header" -> post("/api/graphql", AUTHORIZATION -> "Basic cm9vdDpzZWNyZXQ=")(),
          "a garbage session cookie" -> post("/api/graphql")(Cookie(sessionConfig.cookieName, "garbage")),
          "a session signed with another secret" -> post("/api/graphql")(forgedSession),
          "X-Forwarded-User" -> post("/api/graphql", "X-Forwarded-User" -> rootEmail)(),
          "X-Authenticated-User" -> post("/api/graphql", "X-Authenticated-User" -> rootEmail)(),
          "?access_token=" -> post("/api/graphql?access_token=wlxj_not-a-token")()
        )
        val signedIn = answer(route(app,
          FakeRequest(POST, "/api/graphql")
            .withSession(Secured.UserName -> rootEmail).withJsonBody(query))
          .get)
        forall(hostile) { case (how, a) =>
          (how -> ((a.status, a.body))) === (how -> ((expected.status, expected.body)))
        } and
          // the control: the same request with the app's own session runs the handler as root
          (signedIn.json.flatMap(j => (j \ "data" \ "me" \ "id").asOpt[String]) === Some(root.getId.toString))
      }
    }

    "have no conf/routes entry under /api but the API router's" in {
      // conf/routes read as data: an included router that documents nothing (as ApiRouter) is not
      // in the app router's documentation, so no runtime API lists the `->` entries
      val underApi = new String(Files.readAllBytes(Paths.get("conf/routes")), UTF_8).linesIterator.map(_.trim)
        .filterNot(l => l.isEmpty || l.startsWith("#"))
        .map(_.split("""\s+""").toSeq)
        // any path starting with /api (a dynamic part included), not only /api/...
        .filter(fields => fields.lift(1).exists(_.startsWith("/api")))
        .toSeq
      underApi === Seq(Seq("->", "/api", "api.ApiRouter"))
    }
  }
}
