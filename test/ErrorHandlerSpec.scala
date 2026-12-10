import db.scalikejdbc.PlayTestDb
import play.api.test.{FakeRequest, PlaySpecification}

/** Error pages show a message from conf/messages, never the error's own text. */
class ErrorHandlerSpec extends PlaySpecification with PlayTestDb {

  sequential

  "the round form's link back (ErrorHandler.formBack, review of #269)" should {
    "be a same-host File rules or Add round Referer's path and query only, else none (the round form's pages since design D, step 5)" in {
      def back(referer: Option[String]) = {
        val request = FakeRequest(POST, "/admin/rounds/save").withHeaders("Host" -> "localhost")
        ErrorHandler.formBack(referer.fold(request)(r => request.withHeaders("Referer" -> r)))
      }
      (back(Some("http://localhost/admin/rounds/2/rules?status=active")) must beSome("/admin/rounds/2/rules?status=active")) and
        (back(Some("http://localhost/admin/rounds/new?contestId=1&submitToken=x")) must
          beSome("/admin/rounds/new?contestId=1&submitToken=x")) and
        (back(Some("https://LOCALHOST/admin/rounds/new")) must beSome("/admin/rounds/new")) and
        // the same host, another path (the retired …/edit and …/info among them: they only redirect)
        (Seq("/admin/rounds/save", "/contests", "/admin/rounds/edit", "/admin/rounds/2/info", "/admin/rounds/2/rules/x",
          "/admin/rounds/x/rules", "/admin/rounds/new/", "/admin/rounds/newfiles", "/")
          .map(p => back(Some(s"http://localhost$p"))) must contain(beNone).forall) and
        // another host, or a path that isn't exactly the form's
        (Seq("http://evil.example/admin/rounds/new", "//evil.example/admin/rounds/2/rules",
          "http://localhost//admin/rounds/new", "http://localhost/%2F%2Fadmin/rounds/new",
          "http://localhost/admin%2Frounds%2Fnew", "http://localhost.evil.example/admin/rounds/2/rules")
          .map(r => back(Some(r))) must contain(beNone).forall) and
        // what a URI can't be, a script, relative, malformed, none
        (Seq("http://localhost\\admin\\rounds\\new", "http://localhost/admin/rounds/new\r\nX: y",
          "javascript:alert(1)//localhost/admin/rounds/new", "/admin/rounds/new?contestId=1",
          "admin/rounds/new", "http://[::1/admin/rounds/new", "%%%")
          .map(r => back(Some(r))) must contain(beNone).forall) and
        (back(None) must beNone)
    }

    "for a source preview's POST, be a same-host File rules or Add round Referer only: its form is File rules' Which files since the source edit page was retired (task B5 of the frame-and-file-rules plan)" in {
      def back(path: String, referer: String) =
        ErrorHandler.formBack(FakeRequest(POST, path).withHeaders("Host" -> "localhost", "Referer" -> referer))
      val preview = "/admin/rounds/7/source/preview"
      (back(preview, "http://localhost/admin/rounds/7/rules?status=active") must beSome("/admin/rounds/7/rules?status=active")) and
        (Seq("http://localhost/admin/rounds/7/source/edit", "http://evil.example/admin/rounds/7/rules",
          "http://localhost/admin/rounds/7/rules/x", "http://localhost/admin/rounds/x/rules")
          .map(back(preview, _)) must contain(beNone).forall) and
        (ErrorHandler.isSourcePreviewPost(FakeRequest(GET, preview)) must beFalse) and
        (ErrorHandler.isSourcePreviewPost(FakeRequest(POST, preview)) must beTrue)
    }
  }

  "the round form's link back on its error page (review I3)" should {
    "say Back to File rules for a round's File rules, Back to adding a round for Add round, in its words" in {
      testDbApp { implicit app =>
        val handler = app.injector.instanceOf[ErrorHandler]
        def link(referer: String) = org.jsoup.Jsoup.parse(contentAsString(handler.onClientError(
          FakeRequest(POST, "/admin/rounds/save").withHeaders("Host" -> "localhost", "Referer" -> referer),
          REQUEST_ENTITY_TOO_LARGE, ""))).select("a.btn-primary")
        val rules = link("http://localhost/admin/rounds/2/rules?status=active")
        val added = link("http://localhost/admin/rounds/new?contestId=1")
        (rules.attr("href") === "/admin/rounds/2/rules?status=active") and (rules.text === "Back to File rules") and
          (added.attr("href") === "/admin/rounds/new?contestId=1") and (added.text === "Back to adding a round") and
          (ErrorHandler.formBackKey("/admin/rounds/2/rules") === ErrorHandler.RulesBackKey) and
          (ErrorHandler.formBackKey("/admin/rounds/new?contestId=1&from=/x/rules") === ErrorHandler.NewRoundBackKey)
      }
    }
  }

  "a server error [S-05]" should {
    "show a reference, not the exception's message" in {
      testDbApp { implicit app =>
        val handler = app.injector.instanceOf[ErrorHandler]
        val result = handler.onServerError(FakeRequest(GET, "/rounds"), new RuntimeException("jdbc:mariadb://secret-host"))

        status(result) === INTERNAL_SERVER_ERROR
        val page = contentAsString(result)
        page must not(contain("secret-host"))
        page must beMatching("(?s).*tell the organizers this reference: [0-9a-f]{8}\\..*")
      }
    }
  }

  "an error under /api" should {
    "be the API's JSON: a server error with a logged reference, a client error by its status" in {
      testDbApp { implicit app =>
        val handler = app.injector.instanceOf[ErrorHandler]
        val server = handler.onServerError(FakeRequest(GET, "/api/contests"), new RuntimeException("jdbc:mariadb://secret-host"))
        status(server) === INTERNAL_SERVER_ERROR
        contentType(server) === Some("application/json")
        (contentAsJson(server) \ "error").as[String] === "server_error"
        (contentAsJson(server) \ "reference").as[String] must beMatching("[0-9a-f]{8}")
        contentAsString(server) must not(contain("secret-host"))

        val tooLarge = handler.onClientError(FakeRequest(POST, "/api/contests"), REQUEST_ENTITY_TOO_LARGE, "<b>raw</b>")
        status(tooLarge) === REQUEST_ENTITY_TOO_LARGE
        contentAsJson(tooLarge) === play.api.libs.json.Json.obj("error" -> "payload_too_large")
        val badRequest = handler.onClientError(FakeRequest(GET, "/api/x"), BAD_REQUEST, "For input string: \"abc\"")
        contentAsJson(badRequest) === play.api.libs.json.Json.obj("error" -> "bad_request")
        val codes = Seq(UNAUTHORIZED, FORBIDDEN, METHOD_NOT_ALLOWED, IM_A_TEAPOT).map { code =>
          (contentAsJson(handler.onClientError(FakeRequest(GET, "/api/x"), code, "")) \ "error").as[String]
        }
        codes === Seq("unauthenticated", "forbidden", "method_not_allowed", "client_error")

        // /apidocs is not under /api/
        contentType(handler.onClientError(FakeRequest(GET, "/apidocs"), NOT_FOUND, "")) === Some("text/html")
      }
    }
  }

  "a client error [S-05]" should {
    "show the status's message, not the error's text" in {
      testDbApp { implicit app =>
        val handler = app.injector.instanceOf[ErrorHandler]
        val notFound = handler.onClientError(FakeRequest(GET, "/nowhere"), NOT_FOUND, "<b>raw</b>")
        status(notFound) === NOT_FOUND
        contentAsString(notFound) must contain("The page you asked for was not found.")
        contentAsString(notFound) must not(contain("<b>raw</b>"))

        val badRequest = handler.onClientError(FakeRequest(GET, "/x"), BAD_REQUEST, "For input string: \"abc\"")
        status(badRequest) === BAD_REQUEST
        contentAsString(badRequest) must not(contain("input string"))
      }
    }
  }
}
