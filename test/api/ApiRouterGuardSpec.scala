package api

import db.scalikejdbc.{PlayTestDb, User}
import modules.BlockingExecutionContext
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import play.api.Application
import play.api.libs.json.{JsValue, Json}
import play.api.mvc.{EssentialAction, Handler, RequestHeader, Result, Results}
import play.api.routing.Router
import play.api.test.{FakeRequest, PlaySpecification}

import java.lang.reflect.Modifier
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/** A tripwire for routes under `/api` reached without a caller ([[ApiRouter]]), not a proof: the
  * router takes only Tapir's endpoints ([[Api]], each authorized by `Api.secured`,
  * `api.ApiEndpointScopeSpec`) and route groups whose handlers take the caller ([[CallerRoutes]]),
  * mounted through [[ApiRouter.guarded]], which resolves the caller first and never runs the handler
  * without one. It checks what the router does, never the text of its code (testing practices §4.1):
  * its dependencies by reflection; its answers, without a caller, to every method of a set of probe
  * paths (each of the app's routes, each API endpoint, each group's path, the docs, made-up ones): a
  * group's path gets the group's 401, any other the answer Tapir's API gives; Tapir's API answers
  * every probe but the docs with an endpoint's 401 or 400 or its JSON 404; a group's handler runs with the
  * request's own caller. It fails on another kind of dependency of the router, another composition
  * of its routes, a group mounted without the guard or with another resolver, an inline route or a
  * non-Tapir route in `Api.routes` at a probe path, and another `conf/routes` entry under `/api`. A
  * route at a path no probe uses passes: a reviewer still checks a new route.
  */
class ApiRouterGuardSpec extends PlaySpecification with PlayTestDb {

  /** A group whose handler records the caller it ran with, and answers 200. */
  private class Recording extends CallerRoutes {
    val ranWith = new AtomicReference[Option[ApiAuth.Caller]](None)
    def callerRoutes: PartialFunction[RequestHeader, ApiAuth.Caller => EssentialAction] = {
      case r if r.path == "/probe" => caller => EssentialAction { _ =>
        ranWith.set(Some(caller))
        play.api.libs.streams.Accumulator.done(Results.Ok("ran"))
      }
    }
    def noCaller: Result = Results.Unauthorized("no caller")
    def callerUnavailable(e: Throwable): Result = Results.InternalServerError("unavailable")
  }

  private val caller = ApiAuth.Caller(User("u", "u@example.com", Some(7L)), ApiAuth.BySession)

  private val rootEmail = "root@example.com"

  /** The router's constructor parameter types that are route groups. */
  private val groupTypes: Seq[Class[_]] =
    classOf[ApiRouter].getConstructors.toSeq.flatMap(_.getParameterTypes.toSeq)
      .filter(classOf[CallerRoutes].isAssignableFrom)

  private val methods = Seq(GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS)

  /** An answer, comparable: its status, headers and body (a log reference masked). */
  private case class Answer(status: Int, headers: Map[String, String], body: String) {
    def json: Option[JsValue] = Try(Json.parse(body)).toOption
    def error: Option[String] = json.flatMap(j => (j \ "error").asOpt[String])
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

  /** The paths probed below `/api`: each of the app's routes (an action someone might mount here
    * inline), each API endpoint, each group's path, the docs, and made-up ones; dynamic parts as `1`.
    */
  private def probePaths(app: Application, api: Api): Seq[String] = {
    val appRoutes = app.injector.instanceOf[Router].documentation.map(_._2)
      .map(_.replaceAll("""\$[A-Za-z0-9_]+<[^>]*>""", "1"))
    val endpoints = api.apiEndpoints.map(_.endpoint.showPathTemplate(showPathParam = (_, _) => "1", showQueryParam = None))
    val groups = Seq("/graphql", "/graphql/", "/graphql/1", "/GraphQL")
    val docs = Seq("/docs", "/docs/", "/docs/index.html", "/docs/docs.yaml", "/docs/swagger-initializer.js")
    val madeUp = Seq("/", "/api", "/admin", "/upload", "/export", "/webhook", "/health", "/metrics", "/token",
      "/tokens", "/graphiql", "/v1/contests", "/contests/1/rounds", "/rounds/1", "/users", "/me",
      s"/${UUID.randomUUID()}", s"/${UUID.randomUUID()}/${UUID.randomUUID()}")
    (appRoutes ++ endpoints ++ groups ++ docs ++ madeUp).distinct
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

    "mount every CallerRoutes group it takes, GraphQL's included" in {
      testDbApp { app =>
        val router = app.injector.instanceOf[ApiRouter]
        (groupTypes must contain(classOf[graphql.GraphQLController])) and
          forall(groupTypes)(t => router.callerRoutes.exists(t.isInstance) must beTrue)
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
          (runGuarded(_ => throw new RuntimeException("db down")) === ((INTERNAL_SERVER_ERROR, "unavailable", None))) and
          (runGuarded(_ => Some(caller)) === ((OK, "ran", Some(caller)))) and
          // a path the group doesn't serve is not taken
          (ApiRouter.guarded(new Recording, _ => Some(caller), ec).isDefinedAt(FakeRequest(GET, "/other")) must beFalse)
      }
    }

    "run GraphQL's handler with the request's own caller, and without one not at all" in {
      testDbApp { app =>
        implicit val mat: Materializer = app.materializer
        val root = User.create(User(rootEmail, rootEmail,
          password = Some(services.PasswordHasher.default.hash("secret")), isRoot = true))
        val router = app.injector.instanceOf[ApiRouter]
        val graphqlController = app.injector.instanceOf[graphql.GraphQLController]
        val query = ByteString(Json.obj("query" -> "{ me { id } }").toString)
        def post(request: FakeRequest[_]) = {
          val withType = request.withHeaders(CONTENT_TYPE -> "application/json", CONTENT_LENGTH -> query.length.toString)
          run(router.routes(withType), withType, query)
        }
        val signedIn = post(FakeRequest(POST, "/graphql").withSession(controllers.Secured.UserName -> rootEmail))
        val signedOut = post(FakeRequest(POST, "/graphql"))
        (signedIn.status === OK) and
          (signedIn.json.flatMap(j => (j \ "data" \ "me" \ "id").asOpt[String]) === Some(root.getId.toString)) and
          (signedOut === answer(Future.successful(graphqlController.noCaller)))
      }
    }
  }

  "the API" should {

    "answer, without a caller, every path but the docs as Tapir's endpoints: an endpoint's 401, its 400 for " +
      "an undecodable path, or its JSON 404" in {
      testDbApp { app =>
        implicit val mat: Materializer = app.materializer
        val api = app.injector.instanceOf[Api]
        // HEAD has no body to read the error from
        val requests = for (path <- probePaths(app, api).filterNot(isDocs); method <- methods if method != HEAD)
          yield FakeRequest(method, path)
        val answers = requests.map(r => r -> (if (api.routes.isDefinedAt(r)) Some(run(api.routes(r), r)) else None))
        def tapirs(a: Answer) =
          (a.status == UNAUTHORIZED && a.error.contains("unauthenticated") &&
            a.headers.get(WWW_AUTHENTICATE).contains("Bearer")) ||
            // a contest id that is not a number (`/contests/save`): Tapir's decode failure, before the caller
            (a.status == BAD_REQUEST && a.error.contains("bad_request")) ||
            (a.status == NOT_FOUND && a.error.contains("not_found"))
        (answers.exists(_._2.exists(_.status == UNAUTHORIZED)) must beTrue) and
          (answers.exists(_._2.exists(_.status == NOT_FOUND)) must beTrue) and
          (answers.collect { case (r, a) if !a.exists(tapirs) => s"${r.method} ${r.path}: $a" } must beEmpty)
      }
    }
  }

  "the app" should {

    "route /api to the API router: a group's path gets its 401, another path the API's JSON 404" in {
      testDbApp { app =>
        implicit val mat: Materializer = app.materializer
        val graphqlController = app.injector.instanceOf[graphql.GraphQLController]
        val noCaller = answer(route(app, FakeRequest(POST, "/api/graphql")).get)
        val elsewhere = answer(route(app, FakeRequest(GET, s"/api/${UUID.randomUUID()}")).get)
        val expected = answer(Future.successful(graphqlController.noCaller))
        (noCaller.status === expected.status) and (noCaller.body === expected.body) and
          (elsewhere.status === NOT_FOUND) and (elsewhere.error === Some("not_found"))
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
