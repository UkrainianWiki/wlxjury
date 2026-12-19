package controllers
package site.assets

import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.{AccountTokenJdbc, ContestJuryJdbc, SeriesJdbc, SharedTestDb, User, UserContestJdbc}
import modules.{BlockingExecutionContext, StyleCookieFilter}
import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.specs2.mock.Mockito
import play.api.Application
import play.api.libs.streams.Accumulator
import play.api.mvc.{ControllerComponents, EssentialAction, Results}
import play.api.mvc.{Cookie, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.AccountTokenService
import services.{SMTPOrWikiMail, UserService}
import testkit.AppDbSpec
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.TestData
import testkit.TestPasswords

import scala.concurrent.Future

/** The contest's default colour set and the user's choice (docs/plans/2026-12-10-contest-themes.md,
  * step 3), through the router and the filters: a signed-in page shows the user's choice
  * (`users.style`), else its contest's set (WLM Autumn, WLE Spring, a series' type first, any other
  * Wikimedia Codex), else Codex without a contest, never the cookie's; such a page GET writes the
  * `style` cookie of what it showed when that changed (HttpOnly, Lax, path /, a year), and nothing
  * else writes it. POST `/style` stores the choice in the user's own row (CSRF, signed in, a fixed
  * value). The signed-out pages show the cookie's set, Codex with none; an invitation its contest's.
  * The rules without the router: [[PageStyleSpec]].
  */
class StyleSpec extends AppDbSpec with Mockito {

  private val email = "tina@example.com"
  private val otherEmail = "omar@example.com"
  private val rootEmail = "root@example.com"
  private val loneEmail = "lone@example.com"
  private val seriesEmail = "sam@example.com"
  private val photoEmail = "pat@example.com"

  /** Contest 10, "Wiki Loves Monuments" (Autumn); 20, "Wiki Loves Earth" (Spring); 30, a "Photo
    * contest" (Codex); 40, another "Photo contest" in a series of type WLE (Spring). Tina, a juror
    * of 10 and organizer of 20; Omar, a juror of 10; Pat, a juror of 30; Sam, a juror of 40; root
    * without a contest; and a user in no contest.
    */
  private def setUp(): Unit = {
    TestData.insertContest(Some(10), "Wiki Loves Monuments", 2025, "Ukraine")
    TestData.insertContest(Some(20), "Wiki Loves Earth", 2025, "Ukraine")
    TestData.insertContest(Some(30), "Photo contest", 2025, "Ukraine")
    TestData.insertContest(Some(40), "Photo contest", 2026, "Ukraine")
    val hash = Some(TestPasswords.secretHash)
    val root = TestData.createAccountIn(User(rootEmail, rootEmail, password = hash, isRoot = true))
    val series = SeriesJdbc.create("Nature photos", Some("wle"), Some("Ukraine"), None, root.getId)
    sql"UPDATE contest_jury SET series_id = $series WHERE id = 40".update.apply()
    val tina = TestData.createAccountIn(User(email, email, None, Set("jury"), hash, Some(10L)))
    UserContestJdbc.createMembership(tina.getId, 20, "organizer")
    TestData.createAccountIn(User(otherEmail, otherEmail, None, Set("jury"), hash, Some(10L)))
    TestData.createAccountIn(User(photoEmail, photoEmail, None, Set("jury"), hash, Some(30L)))
    TestData.createAccountIn(User(seriesEmail, seriesEmail, None, Set("jury"), hash, Some(40L)))
    TestData.createAccountIn(User(loneEmail, loneEmail, password = hash))
    ()
  }

  private def idOf(userEmail: String): Long = User.findByEmail(userEmail).head.getId

  private def styleOf(userEmail: String): Option[String] = User.findByEmail(userEmail).head.style

  /** The own profile page, signed in as `as` in `contest`, with `cookies`. */
  private def page(app: Application, as: String, contest: Option[String], cookies: Seq[Cookie] = Nil,
      headers: Seq[(String, String)] = Nil): Future[Result] =
    route(app,
      FakeRequest(GET, "/users/edit/" + idOf(as))
        .withHeaders(headers: _*)
        .withSession(Seq(Secured.UserName -> as) ++ contest.map(Secured.CurrentContestId -> _): _*)
        .withCookies(cookies: _*))
      .get

  /** The <html> start tag. */
  private def htmlTag(result: Future[Result]): String = {
    val html = contentAsString(result)
    val start = html.indexOf("<html")
    html.substring(start, html.indexOf('>', start) + 1)
  }

  /** The set the page shows, by its root's attribute: codex without one. */
  private def shown(result: Future[Result]): String =
    """ data-wlx-style="([a-z]+)"""".r.findFirstMatchIn(htmlTag(result)).fold("codex")(_.group(1))

  private def styleCookie(result: Future[Result]): Option[Cookie] = cookies(result).get(Style.CookieName)

  "a signed-in page" should {

    "show its contest's set, by the series' type first, and write it to the cookie" in {
      testDbApp { implicit app =>
        setUp()
        forall(Seq(
          (email, Some("10"), "autumn"), // Wiki Loves Monuments
          (email, Some("20"), "spring"), // Wiki Loves Earth: the session's contest picks the page's
          (photoEmail, Some("30"), "codex"), // a contest of no type
          (seriesEmail, Some("40"), "spring") // in a series of type WLE, whatever its name
        )) { case (as, contest, set) =>
          val result = page(app, as, contest)
          status(result) === OK
          shown(result) === set
          htmlTag(result).split("data-wlx-style").length must be_<=(2) // once at most
          styleCookie(result).map(_.value) === Some(set)
        }
      }
    }

    "show the user's own choice over the contest's, and As the contest again once it is cleared" in {
      testDbApp { implicit app =>
        setUp()
        forall(Seq(Style.Spring, Style.Codex, Style.Autumn)) { set =>
          DB.autoCommit(implicit s => User.updateStyle(idOf(email), Some(set)))
          val result = page(app, email, Some("20"))
          (shown(result) === set.value) and (styleCookie(result).map(_.value) === Some(set.value))
        }
        DB.autoCommit(implicit s => User.updateStyle(idOf(email), None))
        shown(page(app, email, Some("20"))) === "spring"
      }
    }

    "show the contest's set whatever the cookie says, and write it over the cookie" in {
      testDbApp { implicit app =>
        setUp()
        forall(Seq("spring", "codex", "SPRING", "\"><script>alert(1)</script>")) { value =>
          val result = page(app, email, Some("10"), Seq(Cookie(Style.CookieName, value)))
          (shown(result) === "autumn") and (styleCookie(result).map(_.value) === Some("autumn")) and
            (contentAsString(result) must not(contain("alert(1)")))
        }
      }
    }

    "write no cookie when the cookie holds the set shown already" in {
      testDbApp { implicit app =>
        setUp()
        val result = page(app, email, Some("10"), Seq(Cookie(Style.CookieName, "autumn")))
        shown(result) === "autumn"
        styleCookie(result) must beNone
      }
    }

    "write the cookie HttpOnly, SameSite=Lax, path /, for a year, not Secure under the test's session" in {
      testDbApp { implicit app =>
        setUp()
        val cookie = styleCookie(page(app, email, Some("10")))
        cookie.map(_.httpOnly) === Some(true)
        cookie.flatMap(_.sameSite) === Some(Cookie.SameSite.Lax)
        cookie.map(_.path) === Some("/")
        cookie.flatMap(_.maxAge) === Some(365 * 24 * 3600)
        cookie.map(_.secure) === Some(false)
      }
    }

    "be Wikimedia Codex for root without a contest, and for a user in no contest" in {
      testDbApp { implicit app =>
        setUp()
        val root = page(app, rootEmail, None, Seq(Cookie(Style.CookieName, "spring")))
        status(root) === OK
        shown(root) === "codex"
        styleCookie(root).map(_.value) === Some("codex")
        session(root).get(Secured.CurrentContestId) must beNone
        val lone = page(app, loneEmail, None)
        status(lone) === OK
        shown(lone) === "codex"
      }
    }

    "write no cookie for a script's request, a prefetch or a POST" in {
      testDbApp { implicit app =>
        setUp()
        forall(Seq(Seq("X-Requested-With" -> "XMLHttpRequest"), Seq("Sec-Fetch-Mode" -> "cors"),
          Seq("Sec-Purpose" -> "prefetch"))) { headers =>
          styleCookie(page(app, email, Some("10"), headers = headers)) must beNone
        }
        val post = route(app,
          FakeRequest(POST, "/theme")
            .withSession(Secured.UserName -> email, Secured.CurrentContestId -> "10")
            .withFormUrlEncodedBody("theme" -> "dark", "returnTo" -> "/users/edit/1"))
          .get
        status(post) === SEE_OTHER
        styleCookie(post) must beNone
      }
    }
  }

  "the style cookie" should {
    "be Secure when the session cookie is" in {
      implicit val cfg: Map[String, String] = Map("play.http.session.secure" -> "true")
      testDbApp { implicit app =>
        // a fresh app with this config: the shared one's truncation doesn't run
        SharedTestDb.truncateAll()
        setUp()
        styleCookie(page(app, email, Some("10"))).map(_.secure) === Some(true)
      }
    }

    "not be written on a page a shared cache may keep (#393 review)" in {
      testDbApp { implicit app =>
        // the app's filter around a signed-in page GET's action whose result says Cache-Control: public: as the
        // session cookie, no style cookie, else a shared cache would hand one user's look to others
        val filter = app.injector.instanceOf[StyleCookieFilter]
        def pageWith(headers: (String, String)*) = EssentialAction(_ =>
          Accumulator.done(
            Results.Ok("page").withHeaders(headers: _*).addAttr(Style.Shown, Style.Autumn: Style)))
        def run(headers: (String, String)*): Future[Result] =
          filter(pageWith(headers: _*))(FakeRequest(GET, "/x")).run()(app.materializer)
        styleCookie(run(CACHE_CONTROL -> "public, max-age=60")) must beNone
        styleCookie(run(CACHE_CONTROL -> "max-age=60")) must beNone
        // the same page, private or not to be stored, gets it
        styleCookie(run(CACHE_CONTROL -> "private, max-age=60")).map(_.value) === Some("autumn")
        styleCookie(run(CACHE_CONTROL -> "no-store")).map(_.value) === Some("autumn")
        styleCookie(run()).map(_.value) === Some("autumn")
      }
    }
  }

  /** A signed-in browser's POST: a session cookie (which makes the CSRF filter check it), the
    * session's CSRF token and, if given, contest 10.
    */
  private def post(app: Application, sessionToken: String, as: String = email, contest: Option[String] = Some("10"),
      body: Seq[(String, String)]): Future[Result] =
    route(app,
      FakeRequest(POST, "/style")
        .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
        .withSession(Seq(Secured.UserName -> as, "csrfToken" -> sessionToken) ++
          contest.map(Secured.CurrentContestId -> _): _*)
        .withFormUrlEncodedBody(body: _*))
      .get

  "POST /style" should {

    "be refused without the CSRF token, or with a forged one, changing nothing" in {
      withCsrfApp { app =>
        setUp()
        val missing = post(app, token(app), body = Seq("style" -> "spring"))
        status(missing) === FORBIDDEN
        val forged = post(app, token(app), body = Seq("style" -> "spring", "csrfToken" -> "forged"))
        status(forged) === FORBIDDEN
        styleOf(email) must beNone
        styleCookie(missing) must beNone
      }
    }

    "treat a signed-out POST as other POSTs, changing nothing" in {
      withCsrfApp { app =>
        setUp()
        def signedOut(path: String) =
          route(app,
            FakeRequest(POST, path).withHeaders(ACCEPT -> "text/html")
              .withFormUrlEncodedBody("style" -> "spring"))
            .get
        val style = signedOut("/style")
        val switch = signedOut("/switch-contest/20")
        status(style) === status(switch)
        redirectLocation(style) === redirectLocation(switch)
        User.findAll().flatMap(_.style) must beEmpty
      }
    }

    "store the choice in the user's own row only, clear it for As the contest, and go back to the local page" in {
      withCsrfApp { app =>
        setUp()
        val sessionToken = token(app)
        forall(Seq("spring" -> Some("spring"), "codex" -> Some("codex"), "autumn" -> Some("autumn"), "contest" -> None)) {
          case (value, stored) =>
            val result = post(app, sessionToken,
              body = Seq("style" -> value, "csrfToken" -> sessionToken,
                "returnTo" -> "/contest/10/files?page=2",
                // a user id in the form changes nothing: only the session's user is updated
                "id" -> idOf(otherEmail).toString))
            (status(result) === SEE_OTHER) and
              (redirectLocation(result) === Some("/contest/10/files?page=2")) and
              (styleOf(email) === stored) and (styleOf(otherEmail) must beNone) and
              // the page it goes back to writes the cookie, not the POST; the session's contest stays
              (styleCookie(result) must beNone) and
              (session(result).get(Secured.CurrentContestId) must beNone.or(beSome("10")))
        }
      }
    }

    "go to the start page for an external, protocol-relative or missing returnTo" in {
      withCsrfApp { app =>
        setUp()
        val sessionToken = token(app)
        forall(Seq(Some("https://evil.example/"), Some("//evil.example/x"), Some("/\\evil.example"), None)) {
          returnTo =>
            val result = post(app, sessionToken,
              body = Seq("style" -> "autumn", "csrfToken" -> sessionToken) ++ returnTo.map("returnTo" -> _))
            (status(result) === SEE_OTHER) and (redirectLocation(result) === Some(routes.LoginController.index.url))
        }
        styleOf(email) === Some("autumn")
      }
    }

    "change nothing for any other value" in {
      withCsrfApp { app =>
        setUp()
        val sessionToken = token(app)
        DB.autoCommit(implicit s => User.updateStyle(idOf(email), Some(Style.Spring)))
        forall(Seq(Some("purple"), Some("\"><script>alert(1)</script>"), Some("SPRING"), Some("wle"), Some(" autumn"),
          Some(""), Some("dark"), None)) { value =>
          val result = post(app, sessionToken,
            body = Seq("csrfToken" -> sessionToken, "returnTo" -> "/contest/10/files") ++ value.map("style" -> _))
          (status(result) === SEE_OTHER) and (redirectLocation(result) === Some("/contest/10/files")) and
            (styleOf(email) === Some("spring"))
        }
      }
    }

    "work for root without a contest and for a user in no contest" in {
      withCsrfApp { app =>
        setUp()
        val sessionToken = token(app)
        val root = post(app, sessionToken, as = rootEmail, contest = None,
          body = Seq("style" -> "autumn", "csrfToken" -> sessionToken))
        status(root) === SEE_OTHER
        styleOf(rootEmail) === Some("autumn")
        session(root).get(Secured.CurrentContestId) must beNone

        val lone = post(app, sessionToken, as = loneEmail, contest = None,
          body = Seq("style" -> "spring", "csrfToken" -> sessionToken))
        status(lone) === SEE_OTHER
        styleOf(loneEmail) === Some("spring")
      }
    }
  }

  /** The page, parsed. */
  private def doc(result: Future[Result]): Document = Jsoup.parse(contentAsString(result))

  /** The Colours items of the navbar's Appearance menu: each one's value, text and whether it is marked current. */
  private def menuItems(d: Document): Seq[(String, String, Boolean)] = {
    import scala.jdk.CollectionConverters._
    d.select("form#style-switch button[name=style]").asScala.toSeq.map { b =>
      (b.attr("value"), b.text, b.hasClass("active") && b.attr("aria-current") == "true")
    }
  }

  private val menuValues = Seq("contest", "codex", "spring", "autumn")

  "the Appearance menu [J-30]" should {

    "offer Colours under Brightness, as a POST form with the token and this page, As the contest naming the contest's set and marked" in {
      withCsrfApp { app =>
        setUp()
        val result = route(app,
          FakeRequest(GET, "/users/edit/" + idOf(email))
            .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> email, Secured.CurrentContestId -> "10",
              "csrfToken" -> token(app)))
          .get
        status(result) === OK
        val d = doc(result)
        val form = d.select("form#style-switch")
        // the toggle names the mode (none chosen: dark) and the set the page shows
        (d.select("#theme-menu").attr("title") === "Appearance: Dark, Autumn") and
          (d.select("#theme-menu .visually-hidden").text === "Appearance: Dark, Autumn") and
          // one menu: Brightness, then Colours
          (d.select("#theme-menu + ul.dropdown-menu form").eachAttr(
            "id").toString === "[theme-switch, style-switch]") and
          (d.select("#theme-switch-label").text === "Brightness") and
          (form.attr("method") === "post") and (form.attr("action") === "/style") and
          (form.attr("role") === "group") and
          (d.select("#" + form.attr("aria-labelledby")).text === "Colours") and
          (form.select("input[name=csrfToken]").size === 1) and
          (form.select("input[name=returnTo]").attr("value") === "/users/edit/" + idOf(email)) and
          (menuItems(d) === Seq(
            ("contest", "As the contest (Autumn)", true),
            ("codex", "Wikimedia Codex", false),
            ("spring", "Spring", false),
            ("autumn", "Autumn", false)))
      }
    }

    "mark the user's own choice, As the contest still naming the contest's set" in {
      testDbApp { implicit app =>
        setUp()
        forall(Seq(Style.Codex -> "Wikimedia Codex", Style.Spring -> "Spring", Style.Autumn -> "Autumn")) {
          case (set, name) =>
            DB.autoCommit(implicit s => User.updateStyle(idOf(email), Some(set)))
            val d = doc(page(app, email, Some("20"), Seq(Cookie(Theme.CookieName, "light"))))
            (d.select("#theme-menu").attr("title") === s"Appearance: Light, $name") and
              (menuItems(d).map(_._2).head === "As the contest (Spring)") and
              (menuItems(d).filter(_._3).map(_._1) === Seq(set.value)) and
              (menuItems(d).map(_._1) === menuValues)
        }
      }
    }

    "name Wikimedia Codex for As the contest of root without a contest, and of a user in no contest" in {
      testDbApp { implicit app =>
        setUp()
        DB.autoCommit(implicit s => User.updateStyle(idOf(rootEmail), Some(Style.Autumn)))
        val root = doc(page(app, rootEmail, None))
        val lone = doc(page(app, loneEmail, None))
        (menuItems(root).head === (("contest", "As the contest (Wikimedia Codex)", false))) and
          (menuItems(root).filter(_._3).map(_._1) === Seq("autumn")) and
          (menuItems(lone).head === (("contest", "As the contest (Wikimedia Codex)", true)))
      }
    }

    "name no set for As the contest on an error page, whose set the builders didn't read" in {
      testDbApp { implicit app =>
        setUp()
        val result = route(app,
          FakeRequest(GET, "/no-such-page")
            .withHeaders(ACCEPT -> "text/html")
            .withSession(Secured.UserName -> email, Secured.CurrentContestId -> "10"))
          .get
        status(result) === NOT_FOUND
        menuItems(doc(result)) === Seq(
          ("contest", "As the contest", true),
          ("codex", "Wikimedia Codex", false),
          ("spring", "Spring", false),
          ("autumn", "Autumn", false))
      }
    }
  }

  "the profile's Appearance [J-30]" should {

    /** The profile form's POST as `as`, in contest 10, for `user`'s row, with `extra` fields. */
    def save(app: Application, as: String, user: User, extra: (String, String)*) =
      route(app,
        FakeRequest(POST, "/users/save")
          .withSession(Secured.UserName -> as, Secured.CurrentContestId -> "10")
          .withFormUrlEncodedBody(Seq(
            "id" -> user.getId.toString,
            "fullname" -> user.fullname,
            "email" -> user.email,
            "contest" -> "10"
          ) ++ extra: _*))
        .get

    /** The Colours radios of a profile page: each one's value, label and whether it is checked. */
    def radios(d: Document): Seq[(String, String, Boolean)] = {
      import scala.jdk.CollectionConverters._
      d.select("input[name=style]").asScala.toSeq.map { input =>
        (input.attr("value"), d.select(s"label[for=${input.id}]").text, input.hasAttr("checked"))
      }
    }

    "stack Colours under Brightness in the own profile's Appearance fieldset, the choice checked" in {
      testDbApp { implicit app =>
        setUp()
        val d = doc(page(app, email, Some("10")))
        val fieldset = d.select("fieldset#appearance")
        val legend = d.select("fieldset#appearance > legend")
        val own = (legend.text must startWith("Appearance")) and
          (legend.select("a.help-link").size === 1) and
          (d.select("fieldset#appearance fieldset > legend").eachText.toString === "[Brightness, Colours]") and
          (fieldset.select(".btn-group-vertical input[name=style]").size === 4) and
          (fieldset.select(".btn-group input[name=theme]").size === 3) and
          (radios(d) === Seq(
            ("contest", "As the contest (Autumn)", true),
            ("codex", "Wikimedia Codex", false),
            ("spring", "Spring", false),
            ("autumn", "Autumn", false)))
        DB.autoCommit(implicit s => User.updateStyle(idOf(email), Some(Style.Spring)))
        val chosen = radios(doc(page(app, email, Some("10")))).filter(_._3).map(_._1) === Seq("spring")

        // another user's edit page has none
        val admin =
          TestData.createAccount(
            User("admin@example.com", "admin@example.com", None, Set("admin"), Some("hash"), Some(10L)))
        val other = route(app,
          FakeRequest(GET, "/users/edit/" + idOf(email))
            .withSession(Secured.UserName -> admin.email, Secured.CurrentContestId -> "10"))
          .get
        own and chosen and (status(other) === OK) and (doc(other).select("input[name=style]").size === 0)
      }
    }

    "store the own profile's Colours, clear it for As the contest, and write no cookie" in {
      testDbApp { implicit app =>
        setUp()
        val tina = User.findByEmail(email).head
        forall(Seq("spring" -> Some("spring"), "codex" -> Some("codex"), "autumn" -> Some("autumn"), "contest" -> None)) {
          case (value, stored) =>
            val result = save(app, email, tina, "style" -> value)
            (status(result) === SEE_OTHER) and (styleOf(email) === stored) and (styleCookie(result) must beNone)
        }
      }
    }

    "change nothing for another value, or without the field" in {
      testDbApp { implicit app =>
        setUp()
        val tina = User.findByEmail(email).head
        DB.autoCommit(implicit s => User.updateStyle(tina.getId, Some(Style.Spring)))
        forall(Seq(Some("purple"), Some("SPRING"), Some(""), Some("wle"), None)) { value =>
          val result = save(app, email, tina, value.map("style" -> _).toSeq: _*)
          (status(result) === SEE_OTHER) and (styleOf(email) === Some("spring"))
        }
      }
    }

    "not touch another user's choice when an admin saves their profile, which is saved" in {
      testDbApp { implicit app =>
        setUp()
        val admin =
          TestData.createAccount(
            User("admin@example.com", "admin@example.com", None, Set("admin"), Some("hash"), Some(10L)))
        val omar = User.findByEmail(otherEmail).head
        DB.autoCommit(implicit s => User.updateStyle(omar.getId, Some(Style.Spring)))
        forall(Seq("autumn", "contest")) { value =>
          // a new name too: the save went through (a refusal is a redirect as well)
          val result = save(app, admin.email, omar.copy(fullname = s"Omar $value"), "style" -> value)
          (status(result) === SEE_OTHER) and (User.findByEmail(otherEmail).head.fullname === s"Omar $value") and
            (styleOf(otherEmail) === Some("spring")) and (styleOf(admin.email) must beNone)
        }
      }
    }

    "not give a new account a set when an admin creates it with one" in {
      testDbApp { implicit app =>
        setUp()
        val admin =
          TestData.createAccount(
            User("admin@example.com", "admin@example.com", None, Set("admin"), Some("hash"), Some(10L)))
        implicit val mat: Materializer = app.materializer
        // a mailer that sends nothing: a new member may get the contest's greeting
        val controller = new UserController(app.injector.instanceOf[ControllerComponents],
          new UserService(mock[SMTPOrWikiMail], app.configuration, tx = PoolTxRunner),
          app.injector.instanceOf[BlockingExecutionContext], tx = PoolTxRunner)
        val result = call(controller.saveUser(),
          FakeRequest(POST, "/users/save")
            .withSession(Secured.UserName -> admin.email, Secured.CurrentContestId -> "10")
            .withFormUrlEncodedBody(
              "id" -> "0", "fullname" -> "New Juror", "email" -> "new@example.com", "roles" -> "jury",
              "contest" -> "10", "style" -> "spring").withCSRFToken)
        (status(result) === SEE_OTHER) and (User.findByEmail("new@example.com").map(_.style) === Seq(None))
      }
    }

    "keep the Colours sent when the form comes back with an error, storing nothing" in {
      testDbApp { implicit app =>
        setUp()
        val tina = User.findByEmail(email).head
        val result = save(app, email, tina.copy(fullname = ""), "style" -> "spring")
        (status(result) === BAD_REQUEST) and (styleOf(email) must beNone) and
          (radios(doc(result)).filter(_._3).map(_._1) === Seq("spring"))
      }
    }
  }

  "a signed-out page" should {

    "show the cookie's set, Codex with none or any other value, and never write the cookie" in {
      testDbApp { implicit app =>
        setUp()
        def login(cookies: Cookie*) = route(app, FakeRequest(GET, "/auth").withCookies(cookies: _*)).get
        forall(Seq("spring", "autumn", "codex")) { set =>
          val result = login(Cookie(Style.CookieName, set))
          (status(result) === OK) and (shown(result) === set) and (styleCookie(result) must beNone)
        }
        shown(login()) === "codex"
        styleCookie(login()) must beNone
        shown(login(Cookie(Style.CookieName, "wle"))) === "codex"
      }
    }

    "keep the cookie when signing out" in {
      testDbApp { implicit app =>
        setUp()
        val result = route(app,
          FakeRequest(POST, "/logout")
            .withSession(Secured.UserName -> email, Secured.CurrentContestId -> "10")
            .withCookies(Cookie(Style.CookieName, "autumn")))
          .get
        status(result) === SEE_OTHER
        styleCookie(result) must beNone // neither written nor discarded
      }
    }

    "show an invitation's contest's set, whatever the cookie, and a link without a contest the cookie's" in {
      testDbApp { implicit app =>
        setUp()
        val invitee = TestData.createAccount(User("Ivy", "ivy@example.com", None, Set.empty, None))
        def invitation(contest: Long) = TestData.createLink(invitee.getId, AccountTokenJdbc.Invitation,
          invitee.email, Some(contest), Some("jury"))._2
        def open(token: String) = route(app,
          FakeRequest(GET, s"/invitation/$token")
            .withCookies(Cookie(Style.CookieName, "spring")))
          .get
        forall(Seq(10L -> "autumn", 20L -> "spring", 30L -> "codex", 40L -> "spring")) { case (contest, set) =>
          val result = open(invitation(contest))
          (status(result) === OK) and (shown(result) === set) and (styleCookie(result) must beNone)
        }
        val reset = TestData.createLink(invitee.getId, AccountTokenJdbc.PasswordReset, invitee.email)._2
        val resetPage = open(reset)
        status(resetPage) === OK
        shown(resetPage) === "spring"
      }
    }

    "show a refused link in the cookie's set, the same page whatever the reason" in {
      testDbApp { implicit app =>
        setUp()
        val invitee = TestData.createAccount(User("Ivy", "ivy@example.com", None, Set.empty, None))
        val used = TestData.createLink(invitee.getId, AccountTokenJdbc.Invitation, invitee.email, Some(20L),
          Some("jury"))
        sql"UPDATE account_token SET revoked_at = NOW(3) WHERE id = ${used._1}".update.apply()(AutoSession)
        val unknown = "A" * used._2.length
        val pages = Seq(used._2, unknown, "malformed").map { t =>
          val result =
            route(app, FakeRequest(GET, s"/invitation/$t").withCookies(Cookie(Style.CookieName, "autumn"))).get
          status(result) === NOT_FOUND
          htmlTag(result)
        }
        // a refused invitation of a WLE contest shows the cookie's set, not Spring, as an unknown or malformed token
        pages.distinct.size === 1
        pages.head must contain(""" data-wlx-style="autumn"""")
      }
    }
  }
}
