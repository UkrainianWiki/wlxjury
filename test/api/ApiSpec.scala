package api

import controllers.Theme
import db.scalikejdbc.{ApiTokenJdbc, ContestJuryJdbc, User}
import org.apache.pekko.stream.Materializer
import org.intracer.wmua.{ContestJury, ThumbSizes}
import play.api.Application
import play.api.libs.json.Json
import play.api.libs.json.{JsNull, JsObject}
import play.api.mvc.{Cookie, Result}
import play.api.test.FakeRequest
import scalikejdbc._
import services.ApiTokenService
import testkit.CsrfTestApp.{token => csrfToken, withCsrfApp}
import testkit.LogCapture
import testkit.ScopedAppDbSpec

import scala.concurrent.Future

/** The REST API (`/api`, [[Api]]) through the router and the filters, as served: root's
  * session or token lets in; no credentials, a refused token, or a user who is not root
  * does not, and changes nothing. Errors are JSON without the request's text; CSRF is
  * checked for every session write, and skipped only for a Bearer request without the
  * session cookie.
  */
class ApiSpec extends ScopedAppDbSpec with ApiRequests {

  /** `f`'s result and every thread's lines logged meanwhile, at any logger, the API's and the tokens' DEBUG lines
    * included, read by the values of the example's own they name ([[LogCapture.byValues]]).
    */
  private def withLines[T](f: => T): (T, LogCapture.NamingLines) =
    LogCapture.byValues.all("api", "services.ApiTokenService")(f)

  /** `f`'s result and the lines logged meanwhile that name one of the tokens' ids ([[LogCapture.ids]]), as
    * [[withLines]] takes them, each as `LEVEL message`.
    */
  private def withTokenLog[T](tokens: Long*)(f: => T): (T, Seq[String]) = {
    val (result, events) = LogCapture.ids(tokens = tokens).all("api", "services.ApiTokenService")(f)
    (result, events.map(LogCapture.leveled))
  }

  "the API without credentials" should {
    "answer 401 with WWW-Authenticate, changing nothing" in {
      testDbApp { app =>
        val w = setUp()
        val before = contestNames(w)
        forall(endpoints(w)) { request =>
          isUnauthorized(send(app, request))
        }
        contestNames(w) === before
      }
    }
  }

  "the API for a user who is not root" should {
    "refuse a juror's and an admin's session (403, logged with its reference), changing nothing" in {
      testDbApp { app =>
        val w = setUp()
        val before = contestNames(w)
        forall(Seq(w.jurorEmail, w.adminEmail)) { email =>
          forall(endpoints(w)) { request =>
            val (result, lines) = withLines(done(send(app, request, contest = w.ten.getId, as = Some(email))))
            status(result) === FORBIDDEN
            val reference = (json(result) \ "reference").as[String]
            (json(result) \ "error").as[String] === "forbidden"
            // the request's own reference: on any thread, its denial once
            lines.naming(s"ref=$reference").count(line =>
              line.startsWith("WARN authorization_denied") && line.contains(s"ref=$reference") &&
                line.contains("auth=session") && line.contains("requiredRoles=\"root\"")) === 1
          }
        }
        contestNames(w) === before
      }
    }

    "refuse an admin's token, logging the token's id but never the token" in {
      testDbApp { app =>
        val w = setUp()
        val token = tokenOf(w.adminEmail)
        val (result, lines) = withLines(done(send(app, endpoints(w).head, Seq(bearer(token)))))
        status(result) === FORBIDDEN
        val reference = (json(result) \ "reference").as[String]
        lines.naming(s"ref=$reference").count(line =>
          line.contains(s"ref=$reference") && line.contains("auth=token") &&
            line.contains(s"tokenId=${tokenId(token)}")) === 1
        lines.naming(token) must beEmpty // on no thread
      }
    }
  }

  "a refused token" should {
    "answer 401 for a deleted user's token" in {
      testDbApp { app =>
        val w = setUp()
        val token = tokenOf(w.rootEmail)
        sql"UPDATE users SET deleted_at = NOW() WHERE id = ${userId(w.rootEmail)}".update.apply()
        val (result, lines) = withTokenLog(tokenId(token))(done(send(app, endpoints(w).head, Seq(bearer(token)))))
        isUnauthorized(result)
        lines must contain(s"WARN api_token_refused reason=user_missing tokenId=${tokenId(token)}")
      }
    }

    "not be rescued by root's session cookie" in {
      testDbApp { app =>
        val w = setUp()
        val before = contestNames(w)
        forall(endpoints(w)) { request =>
          isUnauthorized(
            send(app, request, Seq(bearer(ApiTokenService.generate())), contest = w.ten.getId, as = Some(w.rootEmail)))
        }
        contestNames(w) === before
      }
    }
  }

  "the API for root" should {
    "answer root's session on each endpoint" in {
      testDbApp { app =>
        val w = setUp()
        val list = send(app, endpoints(w).head, contest = w.ten.getId, as = Some(w.rootEmail))
        status(list) === OK
        // root's list is every contest: the example's two, in their order
        json(list).as[List[ContestJury]].filter(c => Set(w.ten.id, w.twenty.id).contains(c.id)).map(_.name) ===
          Seq(w.ten.name, w.twenty.name)
        forall(endpoints(w).tail) { request =>
          status(send(app, request, contest = w.ten.getId, as = Some(w.rootEmail))) === OK
        }
        ContestJuryJdbc.findById(w.ten.getId).map(_.name) === Some("renamed")
        contestNames(w) must contain(w.newContest.name)
      }
    }

    "answer root's token for each endpoint, and record the use" in {
      testDbApp { app =>
        val w = setUp()
        val token = tokenOf(w.rootEmail)
        val (list, lines) = withLines(done(send(app, endpoints(w).head, Seq(bearer(token)))))
        status(list) === OK
        lines.naming(token) must beEmpty // on no thread
        json(list).as[List[ContestJury]].map(_.id).filter(Set(w.ten.id, w.twenty.id)) === Seq(w.ten.id, w.twenty.id)
        ApiTokenJdbc.find(tokenId(token)).get.lastUsedAt must beSome

        val one = send(app, Req(GET, s"/api/contests/${w.twenty.getId}"), Seq(bearer(token)))
        status(one) === OK
        json(one).as[ContestJury].name === w.twenty.name

        // an id in the body does not pick the new contest's
        val created = send(app, Req(POST, "/api/contests", Some(Json.toJson(w.newContest.copy(id = w.ten.id)))),
          Seq(bearer(token)))
        status(created) === OK
        val createdId = json(created).as[ContestJury].id
        createdId must beSome
        createdId must not(beSome(w.ten.getId))
        ContestJuryJdbc.findById(w.ten.getId).map(_.name) === Some(w.ten.name)
        ContestJuryJdbc.findById(createdId.get).map(_.name) === Some(w.newContest.name)
        // at Wikimedia's own thumbnail widths (the own-gallery plan's Q10, services.ContestService)
        ContestJuryJdbc.storedThumbSizes(createdId.get) === ThumbSizes.Standard

        val updated = send(app,
          Req(PUT, "/api/contests", Some(Json.toJson(ContestJury(w.twenty.id, "renamed", 2026, "Ukraine", images = None)))),
          Seq(bearer(token)))
        status(updated) === OK
        ContestJuryJdbc.findById(w.twenty.getId).map(_.name) === Some("renamed")

        // a body from before `currentRound` was removed still updates, with the other fields as sent
        val stale =
          Json.toJson(ContestJury(w.twenty.id, "stale", 2026, "Ukraine", images = None)).as[JsObject] +
            ("currentRound" -> JsNull)
        status(send(app, Req(PUT, "/api/contests", Some(stale)), Seq(bearer(token)))) === OK
        ContestJuryJdbc.findById(w.twenty.getId).map(c => (c.name, c.year, c.country)) === Some(
          ("stale", 2026, "Ukraine"))
      }
    }
  }

  "an API error" should {
    "be JSON without the request's text" in {
      testDbApp { app =>
        val w = setUp()
        val token = tokenOf(w.rootEmail)
        val marker = "<script>marker-7f3a</script>"
        val malformed = route(app,
          FakeRequest(POST, "/api/contests")
            .withTextBody(s"""{"name": "$marker", """)
            .withHeaders(bearer(token), CONTENT_TYPE -> "application/json"))
          .get
        status(malformed) === BAD_REQUEST
        json(malformed) === Json.obj("error" -> "bad_request")
        contentAsString(malformed) must not(contain("marker-7f3a"))

        val wrongShape = send(app, Req(POST, "/api/contests", Some(Json.obj("name" -> marker))), Seq(bearer(token)))
        status(wrongShape) === BAD_REQUEST
        contentAsString(wrongShape) must not(contain("marker-7f3a"))

        val badId = send(app, Req(GET, "/api/contests/marker-7f3a"), Seq(bearer(token)))
        status(badId) === BAD_REQUEST
        json(badId) === Json.obj("error" -> "bad_request")

        // 999: an id the database never assigns (generated ids start at 1,000,000, testing practices §2.1a)
        val unknown = send(app, Req(GET, "/api/contests/999"), Seq(bearer(token)))
        status(unknown) === NOT_FOUND
        json(unknown) === Json.obj("error" -> "not_found")

        val updateUnknown = send(app,
          Req(PUT, "/api/contests", Some(Json.toJson(ContestJury(Some(999), "x", 2026, "Ukraine", images = None)))),
          Seq(bearer(token)))
        status(updateUnknown) === NOT_FOUND
        ContestJuryJdbc.findById(999) must beNone

        val updateWithoutId = send(app, Req(PUT, "/api/contests", Some(Json.toJson(w.newContest))), Seq(bearer(token)))
        status(updateWithoutId) === BAD_REQUEST
        contestNames(w) must not(contain(w.newContest.name))

        // over the parser's limit (play.http.parser.maxMemoryBuffer, 100 KB): Play answers,
        // through the app's error handler
        val oversized = send(app,
          Req(POST, "/api/contests",
            Some(Json.toJson(w.newContest.copy(images = Some("x" * 200000))))),
          Seq(bearer(token)))
        status(oversized) === REQUEST_ENTITY_TOO_LARGE
        json(oversized) === Json.obj("error" -> "payload_too_large")

        val otherPath = send(app, Req(GET, "/api/marker-7f3a"))
        status(otherPath) === NOT_FOUND
        json(otherPath) === Json.obj("error" -> "not_found")
      }
    }

    "be bad_request for a text longer than its column, on create and on update, nothing written" in {
      testDbApp { app =>
        val w = setUp()
        val token = tokenOf(w.rootEmail)
        val before = ContestJuryJdbc.findById(w.ten.getId)
        val exactName = "\uD83D\uDCF7" * ContestJuryJdbc.NameMaxLength
        val long = "N" * 600
        val tooLong = Seq(w.newContest.copy(name = long), w.newContest.copy(country = long),
          w.newContest.copy(images = Some("Category:" + "x" * ContestJuryJdbc.ImagesMaxLength)),
          w.newContest.copy(monumentIdTemplate = Some(long)), w.newContest.copy(campaign = Some(long)))
        val created = tooLong.map(c => send(app, Req(POST, "/api/contests", Some(Json.toJson(c))), Seq(bearer(token))))
        val updated = tooLong.map(c =>
          send(app, Req(PUT, "/api/contests", Some(Json.toJson(c.copy(id = w.ten.id)))),
            Seq(bearer(token))))
        val exact = send(app,
          Req(POST, "/api/contests",
            Some(Json.toJson(w.newContest.copy(name = exactName)))),
          Seq(bearer(token)))
        ((created ++ updated).map(r => (status(r), json(r))) === Seq.fill(10)(
          (BAD_REQUEST, Json.obj("error" -> "bad_request")))) and
          // nothing of the example's written but the exact one: the contests are the example's (testing practices §2.1a)
          (ContestJuryJdbc.findById(w.ten.getId) === before) and (contestNames(w) === Seq(w.ten.name,
            w.twenty.name).sorted) and
          (status(exact) === OK) and
          // the exact one written whole, read by the id the API answered: the example's own row
          (json(exact).as[ContestJury].id.flatMap(ContestJuryJdbc.findById(_)).map(_.name) === Some(exactName))
      }
    }
  }

  "the API docs" should {
    "be served without credentials, with both security schemes, from this server only" in {
      testDbApp { app =>
        // Swagger UI's files are streamed
        implicit val materializer: Materializer = app.materializer
        val redirect = send(app, Req(GET, "/api/docs"))
        status(redirect) === PERMANENT_REDIRECT
        redirectLocation(redirect) === Some("./docs/")

        val page = send(app, Req(GET, "/api/docs/"))
        status(page) === OK
        val html = contentAsString(page)
        html must contain("swagger-ui")
        // the production CSP allows this server's scripts and styles only ('self')
        """(?:src|href)="(?:[a-z]+:)?//""".r.findAllIn(html).toSeq must beEmpty
        html must contain("src=\"./swagger-ui-bundle.js\"")

        val initializer = send(app, Req(GET, "/api/docs/swagger-initializer.js"))
        status(initializer) === OK
        contentAsString(initializer) must contain("url: \"./docs.yaml\"")
        contentAsString(initializer) must contain("validatorUrl: null")
        """https?://""".r.findFirstIn(contentAsString(initializer)) must beNone

        val yaml = send(app, Req(GET, "/api/docs/docs.yaml"))
        status(yaml) === OK
        val spec = contentAsString(yaml)
        spec must contain("bearerToken")
        spec must contain("sessionCookie")
        spec must contain("/contests")
        spec must contain("url: /api")
      }
    }
  }

  "CSRF on the API" should {

    /** A signed-in browser's script request to `req`: the session cookie (which makes the
      * filter check it), root's session (in the world's first contest) with its CSRF token, and the `headers`.
      */
    def browser(app: Application, w: World, req: Req, sessionToken: String, headers: (String, String)*)
        : Future[Result] =
      send(app, req, Seq(COOKIE -> "PLAY_SESSION=signed-in", "X-Requested-With" -> "XMLHttpRequest") ++ headers,
        contest = w.ten.getId, as = Some(w.rootEmail), session = Seq("csrfToken" -> sessionToken))

    "refuse a session's write without the Csrf-Token header, changing nothing" in {
      withCsrfApp { app =>
        val w = setUp()
        val sessionToken = csrfToken(app)
        val before = contestNames(w)
        forall(endpoints(w).filter(r => r.method == POST || r.method == PUT)) { request =>
          val result = browser(app, w, request, sessionToken)
          status(result) === FORBIDDEN
          (json(result) \ "error").as[String] === "csrf"
        }
        contestNames(w) === before
      }
    }

    "answer a refusal as JSON under /api, also to a request not sent by script" in {
      withCsrfApp { app =>
        val w = setUp()
        val result = send(app, endpoints(w)(2), Seq(COOKIE -> "PLAY_SESSION=signed-in"), contest = w.ten.getId,
          as = Some(w.rootEmail),
          session = Seq("csrfToken" -> csrfToken(app)))
        status(result) === FORBIDDEN
        (json(result) \ "error").as[String] === "csrf"
        (json(result) \ "reference").as[String] must beMatching("[0-9a-f]{8}")
      }
    }

    "let a session's writes in with the Csrf-Token header" in {
      withCsrfApp { app =>
        val w = setUp()
        val sessionToken = csrfToken(app)
        val created = browser(app, w, endpoints(w)(2), sessionToken, "Csrf-Token" -> sessionToken)
        status(created) === OK
        contestNames(w) must contain(w.newContest.name)
        val updated = browser(app, w, endpoints(w)(3), sessionToken, "Csrf-Token" -> sessionToken)
        status(updated) === OK
        ContestJuryJdbc.findById(w.ten.getId).map(_.name) === Some("renamed")
      }
    }

    "let a Bearer write in without a CSRF token only without the session cookie" in {
      withCsrfApp { app =>
        val w = setUp()
        val token = tokenOf(w.rootEmail)
        val tool = send(app, endpoints(w)(2), Seq(bearer(token)))
        status(tool) === OK
        contestNames(w).count(_ == w.newContest.name) === 1

        val withCookie =
          browser(app, w, Req(POST, "/api/contests", Some(Json.toJson(w.newContest.copy(name = s"${w.name} second")))),
            csrfToken(app), bearer(token))
        status(withCookie) === FORBIDDEN
        (json(withCookie) \ "error").as[String] === "csrf"
        contestNames(w) must not(contain(s"${w.name} second"))

        // the session cookie, even invalid or empty, makes a Bearer write need the CSRF token
        forall(Seq("not-a-signed-session", "")) { value =>
          val result = send(app, Req(POST, "/api/contests", Some(Json.toJson(w.newContest.copy(name = s"${w.name} third")))),
            Seq(bearer(token)), cookies = Seq(Cookie("PLAY_SESSION", value)))
          status(result) === FORBIDDEN
          (json(result) \ "error").as[String] === "csrf"
        }
        contestNames(w) must not(contain(s"${w.name} third"))

        // another cookie (the theme's) does not
        val withTheme = send(app,
          Req(POST, "/api/contests", Some(Json.toJson(w.newContest.copy(name = s"${w.name} fourth")))),
          Seq(bearer(token)), cookies = Seq(Cookie(Theme.CookieName, "dark")))
        status(withTheme) === OK
        contestNames(w) must contain(s"${w.name} fourth")

        // a Bearer POST outside /api is checked as any other
        val page = route(app,
          FakeRequest(POST, "/theme").withHeaders(bearer(token))
            .withFormUrlEncodedBody("theme" -> "dark"))
          .get
        status(page) === FORBIDDEN
        User.findByEmail(w.rootEmail).head.theme must beNone
      }
    }
  }

  "a token on a page route" should {
    "not sign in: the same answer as without credentials" in {
      testDbApp { app =>
        val w = setUp()
        val token = tokenOf(w.rootEmail)
        val requests = Seq(
          Req(GET, "/admin/rounds"),
          Req(GET, "/contests"),
          Req(POST, "/rate/round/1/pageid/1/select/1"),
          Req(POST, "/theme", Some(Json.obj("theme" -> "dark")))
        )
        forall(requests) { request =>
          val without = send(app, request)
          val withToken = send(app, request, Seq(bearer(token)))
          status(withToken) === status(without)
          redirectLocation(withToken) === redirectLocation(without)
        }
        User.findByEmail(w.rootEmail).head.theme must beNone
        ApiTokenJdbc.find(tokenId(token)).get.lastUsedAt must beNone
      }
    }
  }
}
