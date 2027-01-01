package controllers
package account.own

import db.scalikejdbc.{ApiTokenJdbc, ApiTokenScope, User, UserContestJdbc}
import play.api.Application
import play.api.mvc.Result
import play.api.test.FakeRequest
import services.ApiTokenService
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.LogCapture
import testkit.ScopedAppDbSpec
import testkit.TestData
import testkit.TestPasswords
import testkit.Unique

import java.time.temporal.ChronoUnit
import scala.concurrent.Future

/** The own profile's personal API tokens (UserController.createApiToken / revokeApiToken,
  * apiTokens.scala.html): a signed-in session creates one with the CSRF token and sees it in
  * that response only; a user revokes only their own; a token signs nothing in here.
  */
class ApiTokenPageSpec extends ScopedAppDbSpec {

  /** An example's contest and the emails of its people: Tina (`email`), Omar (`otherEmail`), and a root and an admin
    * of the contest (Adam) where an example creates them; emails no other example has.
    */
  private final case class People(contestId: Long, email: String, otherEmail: String, rootEmail: String,
      adminEmail: String)

  /** Tina and Omar, members of a new contest: Omar a juror; Tina root if `tinaRoot` (only root has
    * API tokens on the profile for now, the user's decision of 2026-11-05), else a juror too.
    */
  private def setUp(tinaRoot: Boolean = true): People = {
    val people = People(newContest().getId, Unique.email("tina"), Unique.email("omar"), Unique.email("root"),
      Unique.email("adam"))
    for (e <- Seq(people.email, people.otherEmail)) {
      val user = TestData.createAccount(User(e, e, password = Some(TestPasswords.secretHash),
        isRoot = tinaRoot && e == people.email))
      TestData.addMembership(user.getId, people.contestId, User.JURY_ROLE)
    }
    people
  }

  private def userId(e: String): Long = User.findByEmail(e).head.getId

  private val tokenPattern = "wlxj_[A-Za-z0-9_-]{43}".r

  /** The create form's nonce as the profile page gave it ([[ApiTokensCard.NonceKey]]). */
  private val pageNonce = "page-nonce"

  /** A signed-in browser's POST: the session cookie (which makes the CSRF filter check it),
    * the session with its CSRF token and `sessionNonce`, and the form with that token if
    * `withToken` and with `nonce`.
    */
  private def post(app: Application, path: String, sessionToken: String, body: Seq[(String, String)] = Nil,
      withToken: Boolean = true, as: Option[String] = None, nonce: Option[String] = Some(pageNonce),
      sessionNonce: Option[String] = Some(pageNonce))(implicit people: People): Future[Result] =
    route(app,
      FakeRequest(POST, path)
        .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
        .withSession(Seq(Secured.UserName -> as.getOrElse(people.email),
          Secured.CurrentContestId -> people.contestId.toString, "csrfToken" -> sessionToken) ++
          sessionNonce.map(ApiTokensCard.NonceKey -> _): _*)
        .withFormUrlEncodedBody(body ++ (if (withToken) Seq("csrfToken" -> sessionToken) else Nil) ++
          nonce.map(ApiTokensCard.NonceKey -> _): _*))
      .get

  private def profile(app: Application, as: Option[String] = None)(implicit people: People): Future[Result] = {
    val who = as.getOrElse(people.email)
    route(app,
      FakeRequest(GET, s"/users/edit/${userId(who)}")
        .withSession(Secured.UserName -> who, Secured.CurrentContestId -> people.contestId.toString))
      .get
  }

  private val create = Seq("name" -> "laptop", "expiry" -> "90")

  "creating an API token" should {

    "need the CSRF token, changing nothing without it" in {
      withCsrfApp { app =>
        implicit val people: People = setUp()
        import people._
        val result = post(app, "/users/tokens", token(app), create, withToken = false)
        status(result) === FORBIDDEN
        ApiTokenJdbc.findByUser(userId(email)) must beEmpty
      }
    }

    "need a session: signed out or with a token, nothing is created" in {
      testDbApp { app =>
        implicit val people: People = setUp()
        import people._
        val existing = TestData.createApiToken(userId(email), "cli", Some(90))
        def signedOut(headers: (String, String)*) =
          route(app,
            FakeRequest(POST, "/users/tokens").withHeaders(Seq(ACCEPT -> "text/html") ++ headers: _*)
              .withFormUrlEncodedBody(create: _*))
            .get
        val without = signedOut()
        val withBearer = signedOut(AUTHORIZATION -> s"Bearer $existing")
        status(without) === SEE_OTHER
        status(withBearer) === status(without)
        redirectLocation(withBearer) === redirectLocation(without)
        ApiTokenJdbc.findByUser(userId(email)).map(_.name) === Seq("cli")
      }
    }

    "show the new token once, store only its hash, and list it on the profile" in {
      withCsrfApp { app =>
        implicit val people: People = setUp()
        import people._
        val result = post(app, "/users/tokens", token(app), create)
        status(result) === OK
        header(CACHE_CONTROL, result) === Some("no-store")
        val shown = tokenPattern.findAllIn(contentAsString(result)).toSeq.distinct
        shown must haveSize(1)
        val plain = shown.head

        // not in a cookie, the flash or the session either
        (cookies(result).toSeq.map(_.value) ++ flash(result).data.values ++ session(result).data.values)
          .exists(_.contains(plain)) must beFalse

        val stored = ApiTokenJdbc.findByUser(userId(email))
        stored.map(_.name) === Seq("laptop")
        stored.map(_.prefix) === Seq(plain.take(11))
        ApiTokenJdbc.findByHash(ApiTokenService.hash(plain)).map(_.id) === stored.headOption.map(_.id)

        val reloaded = contentAsString(profile(app))
        reloaded must not(contain(plain))
        reloaded must contain("laptop")
        reloaded must contain(plain.take(11))
        reloaded must contain("api-token-form")
      }
    }

    "take a create once: reloading its response, or a form without the page's nonce, creates nothing" in {
      withCsrfApp { app =>
        implicit val people: People = setUp()
        import people._
        val sessionToken = token(app)
        val first = post(app, "/users/tokens", sessionToken, create)
        status(first) === OK
        val nextNonce = session(first).get(ApiTokensCard.NonceKey)
        nextNonce must beSome(not(be_==(pageNonce)))
        contentAsString(first) must contain(s"""value="${nextNonce.get}"""")

        // the browser re-posts the form, with the nonce it had, and the session the response set
        val reload = post(app, "/users/tokens", sessionToken, create, sessionNonce = nextNonce)
        status(reload) === CONFLICT
        contentAsString(reload) must contain("This form was already submitted")
        tokenPattern.findFirstIn(contentAsString(reload)) must beNone

        status(post(app, "/users/tokens", sessionToken, create, nonce = None)) === CONFLICT
        status(post(app, "/users/tokens", sessionToken, create, sessionNonce = None)) === CONFLICT
        ApiTokenJdbc.findByUser(userId(email)) must haveSize(1)

        // the refusal's page has a new nonce, which creates
        val again = post(app, "/users/tokens", sessionToken, Seq("name" -> "desktop", "expiry" -> "90"),
          nonce = session(reload).get(ApiTokensCard.NonceKey),
          sessionNonce = session(reload).get(ApiTokensCard.NonceKey))
        status(again) === OK
        ApiTokenJdbc.findByUser(userId(email)) must haveSize(2)
      }
    }

    "leave one usable token of a double click, the one the last response shows" in {
      withCsrfApp { app =>
        implicit val people: People = setUp()
        import people._
        val sessionToken = token(app)
        def shown(result: Future[Result]): Option[String] = tokenPattern.findFirstIn(contentAsString(result))
        def usable(name: String) = ApiTokenJdbc.findByUser(userId(email)).filter(t => t.usable && t.name == name)

        val first = post(app, "/users/tokens", sessionToken, create)
        status(first) === OK
        // the second click's request: the same session (its nonce unchanged) and form, the same
        // submit; the browser shows its response, and the first token, which nobody saw, is revoked
        val second = post(app, "/users/tokens", sessionToken, create)
        status(second) === OK
        val token2 = shown(second).get
        usable("laptop").map(_.id) === ApiTokenJdbc.findByHash(ApiTokenService.hash(token2)).map(_.id).toSeq
        ApiTokenService.authenticate(shown(first).get) must beNone
        ApiTokenService.authenticate(token2) must beSome // and now it is used

        // a used token is kept, even by a repeat of its submit
        status(post(app, "/users/tokens", sessionToken, create)) === OK
        usable("laptop") must haveSize(2)

        // five at once: each answers with a token, one of them usable
        val clicks = (1 to 5).map(_ => post(app, "/users/tokens", sessionToken, Seq("name" -> "burst", "expiry" -> "90")))
        clicks.map(status(_)).distinct === Seq(OK)
        val burst = usable("burst")
        burst must haveSize(1)
        clicks.flatMap(shown).flatMap(t => ApiTokenJdbc.findByHash(ApiTokenService.hash(t))).filter(_.usable).map(
          _.id) ===
          burst.map(_.id)
      }
    }

    "keep a token copied from a create when another of the same name follows from the new page" in {
      withCsrfApp { app =>
        implicit val people: People = setUp()
        import people._
        val sessionToken = token(app)
        val first = post(app, "/users/tokens", sessionToken, create)
        status(first) === OK
        val copied = tokenPattern.findFirstIn(contentAsString(first)).get
        // the response page's create form: its new nonce, in the form and the session
        val next = session(first).get(ApiTokensCard.NonceKey)
        val second = post(app, "/users/tokens", sessionToken, create, nonce = next, sessionNonce = next)
        status(second) === OK
        val other = tokenPattern.findFirstIn(contentAsString(second)).get
        (ApiTokenService.authenticate(copied) must beSome) and (ApiTokenService.authenticate(other) must beSome) and
          (ApiTokenJdbc.findByUser(userId(email)).count(t => t.usable && t.name == "laptop") === 2)
      }
    }

    "refuse a token over the 20 usable ones, creating nothing" in {
      withCsrfApp { app =>
        implicit val people: People = setUp()
        import people._
        val id = userId(email)
        val tokens = (1 to ApiTokenService.MaxActive).map(i => TestData.createApiToken(id, s"cli$i", Some(90)))
        val sessionToken = token(app)
        val refused = post(app, "/users/tokens", sessionToken, create)
        status(refused) === CONFLICT
        contentAsString(refused) must contain(s"You have ${ApiTokenService.MaxActive} usable tokens already")
        ApiTokenJdbc.findByUser(id) must haveSize(ApiTokenService.MaxActive)

        // a revoked one no longer counts
        ApiTokenJdbc.revoke(ApiTokenJdbc.findByHash(ApiTokenService.hash(tokens.head)).get.id, id)
        status(post(app, "/users/tokens", sessionToken, create)) === OK
        ApiTokenService.activeCount(id) === ApiTokenService.MaxActive
      }
    }

    "refuse a missing name or an expiry not offered, creating nothing" in {
      withCsrfApp { app =>
        implicit val people: People = setUp()
        import people._
        val sessionToken = token(app)
        forall(Seq(Seq("name" -> " ", "expiry" -> "90"), Seq("name" -> "cli", "expiry" -> "7"),
          Seq("name" -> "x" * 101, "expiry" -> "never"), Seq("name" -> "cli"))) { body =>
          val result = post(app, "/users/tokens", sessionToken, body)
          status(result) === BAD_REQUEST
          tokenPattern.findFirstIn(contentAsString(result)) must beNone
        }
        ApiTokenJdbc.findByUser(userId(email)) must beEmpty
      }
    }

    "expire after the days chosen, or never" in {
      withCsrfApp { app =>
        implicit val people: People = setUp()
        import people._
        val sessionToken = token(app)
        status(post(app, "/users/tokens", sessionToken, Seq("name" -> "forever", "expiry" -> "never"))) === OK
        status(post(app, "/users/tokens", sessionToken, Seq("name" -> "month", "expiry" -> "30"))) === OK
        val byName = ApiTokenJdbc.findByUser(userId(email)).map(t => t.name -> t).toMap
        byName("forever").expiresAt must beNone
        byName("month").expiresAt.map(ChronoUnit.DAYS.between(byName("month").createdAt, _)) === Some(
          30L)
      }
    }

    "make a full token unless read-only, server-only is chosen; refuse a scope not offered (D-1b)" in {
      withCsrfApp { app =>
        implicit val people: People = setUp()
        import people._
        val sessionToken = token(app)
        // the form offers both, full selected
        val form = contentAsString(profile(app))
        form must contain("""<option value="full" selected>""")
        form must contain("""<option value="local_read">""")
        // each create from its own page (nonce), so that none replaces another
        def create(name: String, scope: Option[String], nonce: String) =
          post(app, "/users/tokens", sessionToken, Seq("name" -> name, "expiry" -> "90") ++ scope.map("scope" -> _),
            nonce = Some(nonce), sessionNonce = Some(nonce))
        status(create("diag", Some("local_read"), "n1")) === OK
        status(create("tool", Some("full"), "n2")) === OK
        // an older page without the field: full, as before
        status(create("older", None, "n3")) === OK
        forall(Seq("Full", "local-read", "readonly")) { scope =>
          val result = create("bad", Some(scope), s"n-$scope")
          status(result) === BAD_REQUEST
          tokenPattern.findFirstIn(contentAsString(result)) must beNone
        }
        val byName = ApiTokenJdbc.findByUser(userId(email)).map(t => t.name -> t.scope).toMap
        byName === Map("diag" -> Some(ApiTokenScope.LocalRead), "tool" -> Some(ApiTokenScope.Full),
          "older" -> Some(ApiTokenScope.Full))
        // the lists show each token's scope
        val listed = contentAsString(profile(app))
        listed must contain("<td>Read-only, server only</td>")
        listed must contain("<td>Full</td>")
      }
    }
  }

  "the profile" should {
    "give the create form a nonce, also in the session" in {
      withCsrfApp { app =>
        implicit val people: People = setUp()
        import people._
        val page = profile(app)
        val nonce = session(page).get(ApiTokensCard.NonceKey)
        nonce must beSome
        contentAsString(page) must contain(s"""name="${ApiTokensCard.NonceKey}" value="${nonce.get}"""")
      }
    }

    "keep the tokens card when saving the own profile fails" in {
      withCsrfApp { app =>
        implicit val people: People = setUp()
        import people._
        TestData.createApiToken(userId(email), "tina-cli", Some(90))
        val sessionToken = token(app)
        val base = Seq("id" -> userId(email).toString, "email" -> email, "contest" -> contestId.toString, "lang" -> "en")
        forall(Seq(base :+ ("fullname" -> ""),
          base.map {
            case ("email", _) => "email" -> otherEmail // another account's
            case field        => field
          } :+ ("fullname" -> "Tina"))) { body =>
          val result = post(app, "/users/save", sessionToken, body, nonce = None, sessionNonce = None)
          status(result) === BAD_REQUEST
          contentAsString(result) must contain("api-tokens")
          contentAsString(result) must contain("tina-cli")
        }
        User.findByEmail(email).head.fullname === email
      }
    }

    "show the tokens card on the user's own profile only" in {
      withCsrfApp { app =>
        implicit val people: People = setUp()
        import people._
        TestData.createApiToken(userId(otherEmail), "omar-cli", Some(90))
        contentAsString(profile(app)) must contain("api-tokens")
        contentAsString(profile(app)) must not(contain("omar-cli"))

        // root editing Omar's account sees no tokens card, Omar's or theirs
        TestData.createAccount(
          User(rootEmail, rootEmail, password = Some(TestPasswords.secretHash), isRoot = true))
        val asRoot = route(app,
          FakeRequest(GET, s"/users/edit/${userId(otherEmail)}")
            .withSession(Secured.UserName -> rootEmail))
          .get
        status(asRoot) === OK
        contentAsString(asRoot) must not(contain("api-tokens"))
        contentAsString(asRoot) must not(contain("omar-cli"))
      }
    }

    "show no tokens card, nor the sessions' note on tokens, to anyone but root, and refuse their create, creating nothing" in {
      withCsrfApp { app =>
        implicit val people: People = setUp()
        import people._
        // a juror (Omar), a contest admin and an organizer of the contest
        val olgaEmail = Unique.email("olga")
        for ((e, role) <- Seq(adminEmail -> User.ADMIN_ROLE, olgaEmail -> "organizer")) {
          val user = TestData.createAccount(User(e, e, password = Some(TestPasswords.secretHash)))
          TestData.addMembership(user.getId, contestId, role)
        }
        val tokensNote = "API tokens are not affected" // sessions.help.tokens
        forall(Seq(otherEmail, adminEmail, olgaEmail)) { as =>
          val own = profile(app, as = Some(as))
          (status(own) === OK) and
            (contentAsString(own) must not(contain("api-tokens"))) and
            (contentAsString(own) must not(contain(tokensNote))) and
            (status(post(app, "/users/tokens", token(app), create, as = Some(as))) === FORBIDDEN) and
            (ApiTokenJdbc.findByUser(userId(as)) must beEmpty)
        } and {
          // root's own profile has both
          val root = contentAsString(profile(app))
          (root must contain("api-tokens")) and (root must contain(tokensNote))
        }
      }
    }
  }

  "root revoking another user's API tokens" should {
    def setUpWithRoot(): People = {
      val people = setUp(tinaRoot = false)
      import people._
      TestData.createAccount(User(rootEmail, rootEmail, password = Some(TestPasswords.secretHash), isRoot = true))
      val admin = TestData.createAccount(User(adminEmail, adminEmail, password = Some(TestPasswords.secretHash)))
      TestData.addMembership(admin.getId, contestId, User.ADMIN_ROLE)
      people
    }

    def page(app: Application, ownerId: Long, as: String)(implicit people: People): Future[Result] =
      route(app,
        FakeRequest(GET, s"/admin/users/$ownerId/tokens")
          .withSession(Secured.UserName -> as, Secured.CurrentContestId -> people.contestId.toString))
        .get

    "list them for root, linked from their account, and revoke one, logged with ids only" in {
      withCsrfApp { app =>
        implicit val people: People = setUpWithRoot()
        import people._
        val omar = userId(otherEmail)
        // the example's own token names: no other spec's line can name them
        val (cliName, ciName) = (s"omar-cli${Unique.tag()}", s"omar-ci${Unique.tag()}")
        val plain = TestData.createApiToken(omar, cliName, Some(90))
        val kept = TestData.createApiToken(omar, ciName, Some(90))
        val id = ApiTokenJdbc.findByHash(ApiTokenService.hash(plain)).get.id

        val edit = route(app, FakeRequest(GET, s"/users/edit/$omar").withSession(Secured.UserName -> rootEmail)).get
        contentAsString(edit) must contain(routes.ApiTokenAdminController.tokens(omar).url)
        // the link is inside the form's column (#edit-user), not a column of the centred row
        // beside it, which would shift the form
        val html = contentAsString(edit)
        val column = html.substring(html.indexOf("id=\"edit-user\""))
        val link = column.indexOf(routes.ApiTokenAdminController.tokens(omar).url)
        link must be_>(0)
        // the first closing of the row's last div after the column's start comes after the link
        column.substring(0, link).split("<div").length must be_>=(column.substring(0, link).split("</div>").length)
        val listed = page(app, omar, rootEmail)
        status(listed) === OK
        contentAsString(listed) must contain(cliName)
        contentAsString(listed) must contain(routes.ApiTokenAdminController.revoke(omar, id).url)

        val ((result, named), lines) = LogCapture.ids(accounts = Seq(omar)).lines("services.ApiTokenService") {
          LogCapture.byValues.lines("services.ApiTokenService") {
            val r = post(app, s"/admin/users/$omar/tokens/$id/revoke", token(app), as = Some(rootEmail)); status(r); r
          }
        }
        status(result) === SEE_OTHER
        redirectLocation(result) === Some(routes.ApiTokenAdminController.tokens(omar).url)
        ApiTokenService.authenticate(plain) must beNone
        ApiTokenService.authenticate(kept) must beSome
        val line = lines.find(_.startsWith("api_token_revoked")).getOrElse("")
        line must contain(s"userId=$omar")
        line must contain(s"tokenIds=$id")
        // no line the service logs meanwhile on any thread, not only the revoke's, names an account or a token
        named.naming(rootEmail, otherEmail, cliName, ciName, plain.take(11), kept.take(11)) must beEmpty
      }
    }

    "revoke all of them" in {
      withCsrfApp { app =>
        implicit val people: People = setUpWithRoot()
        import people._
        val omar = userId(otherEmail)
        val plains = Seq("a", "b", "c").map(n => TestData.createApiToken(omar, n, Some(90)))
        val tina = TestData.createApiToken(userId(email), "tina-cli", Some(90))
        val result = post(app, s"/admin/users/$omar/tokens/revoke", token(app), as = Some(rootEmail))
        status(result) === SEE_OTHER
        flash(result).get("api-tokens-revoked") === Some("3")
        plains.flatMap(ApiTokenService.authenticate) must beEmpty
        ApiTokenService.authenticate(tina) must beSome
      }
    }

    "refuse anyone but root, a contest admin and the owner included, changing nothing" in {
      withCsrfApp { app =>
        implicit val people: People = setUpWithRoot()
        import people._
        val omar = userId(otherEmail)
        val plain = TestData.createApiToken(omar, "omar-cli", Some(90))
        val id = ApiTokenJdbc.findByHash(ApiTokenService.hash(plain)).get.id
        forall(Seq(adminEmail, email, otherEmail)) { as =>
          status(page(app, omar, as)) === FORBIDDEN
          status(post(app, s"/admin/users/$omar/tokens/$id/revoke", token(app), as = Some(as))) === FORBIDDEN
          status(post(app, s"/admin/users/$omar/tokens/revoke", token(app), as = Some(as))) === FORBIDDEN
        }
        // signed out: to the sign-in page; root without the CSRF token: refused
        val signedOut =
          route(app, FakeRequest(GET, s"/admin/users/$omar/tokens").withHeaders(ACCEPT -> "text/html")).get
        status(signedOut) === SEE_OTHER
        status(
          post(app, s"/admin/users/$omar/tokens/revoke", token(app), as = Some(rootEmail),
            withToken = false)) === FORBIDDEN
        // a token under another user's id, or none: not found
        status(
          post(app, s"/admin/users/${userId(email)}/tokens/$id/revoke", token(app), as = Some(rootEmail))) === NOT_FOUND
        status(post(app, s"/admin/users/$omar/tokens/9999/revoke", token(app), as = Some(rootEmail))) === NOT_FOUND
        status(page(app, 9999, rootEmail)) === NOT_FOUND
        ApiTokenService.authenticate(plain) must beSome
      }
    }
  }

  "revoking an API token" should {

    "revoke the user's own token, which then lets nobody in" in {
      withCsrfApp { app =>
        implicit val people: People = setUp()
        import people._
        val plain = TestData.createApiToken(userId(email), "cli", Some(90))
        val id = ApiTokenJdbc.findByHash(ApiTokenService.hash(plain)).get.id
        val result = post(app, s"/users/tokens/$id/revoke", token(app))
        status(result) === SEE_OTHER
        redirectLocation(result) === Some(routes.UserController.editUser(userId(email)).url)
        ApiTokenJdbc.find(id).get.revoked must beTrue
        ApiTokenService.authenticate(plain) must beNone
      }
    }

    "not revoke another user's token: not found, unchanged" in {
      withCsrfApp { app =>
        implicit val people: People = setUp()
        import people._
        val plain = TestData.createApiToken(userId(otherEmail), "omar-cli", Some(90))
        val id = ApiTokenJdbc.findByHash(ApiTokenService.hash(plain)).get.id
        val result = post(app, s"/users/tokens/$id/revoke", token(app))
        status(result) === NOT_FOUND
        status(post(app, "/users/tokens/9999/revoke", token(app))) === NOT_FOUND
        ApiTokenJdbc.find(id).get.revoked must beFalse
      }
    }

    "need the CSRF token and a session, not a token" in {
      withCsrfApp { app =>
        implicit val people: People = setUp()
        import people._
        val plain = TestData.createApiToken(userId(email), "cli", Some(90))
        val id = ApiTokenJdbc.findByHash(ApiTokenService.hash(plain)).get.id
        status(post(app, s"/users/tokens/$id/revoke", token(app), withToken = false)) === FORBIDDEN
        val withBearer = route(app,
          FakeRequest(POST, s"/users/tokens/$id/revoke")
            .withHeaders(AUTHORIZATION -> s"Bearer $plain", ACCEPT -> "text/html"))
          .get
        // the CSRF filter checks a request with an Authorization header outside /api
        status(withBearer) === FORBIDDEN
        ApiTokenJdbc.find(id).get.revoked must beFalse
      }
    }
  }
}
