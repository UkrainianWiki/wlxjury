package controllers
package site.assets

import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.{AccountTokenJdbc, ContestJuryJdbc, PasswordUse, SeriesJdbc, User, UserContestJdbc}
import modules.{BlockingExecutionContext, StyleCookieFilter}
import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.mockito.{ArgumentMatchersSugar, IdiomaticMockito}
import play.api.Application
import play.api.libs.streams.Accumulator
import play.api.mvc.{ControllerComponents, EssentialAction, Results}
import play.api.mvc.{Cookie, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.AccountTokenService
import services.{PasswordHasher, SMTPOrWikiMail, UserService}
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.ScopedAppDbSpec
import testkit.TestData
import testkit.TestPasswords
import testkit.Unique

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
class StyleSpec extends ScopedAppDbSpec with IdiomaticMockito with ArgumentMatchersSugar {

  /** What [[setUp]] built: the contests' ids and the accounts' emails, each the example's own. */
  private final case class World(wlm: Long, wle: Long, photo: Long, seriesPhoto: Long, email: String,
      otherEmail: String, rootEmail: String, loneEmail: String, seriesEmail: String, photoEmail: String) {

    /** The session's contest value of the contest. */
    def in(contest: Long): Option[String] = Some(contest.toString)
  }

  /** "Wiki Loves Monuments" (Autumn); "Wiki Loves Earth" (Spring); a "Photo contest" (Codex); another "Photo contest"
    * in a series of type WLE (Spring). Tina, a juror of the first and organizer of the second; Omar, a juror of the
    * first; Pat, a juror of the third; Sam, a juror of the fourth; root without a contest; and a user in no contest.
    */
  private def setUp(): World = {
    val wlm = TestData.insertContest("Wiki Loves Monuments", 2025, "Ukraine").getId
    val wle = TestData.insertContest("Wiki Loves Earth", 2025, "Ukraine").getId
    val photo = TestData.insertContest("Photo contest", 2025, "Ukraine").getId
    val seriesPhoto = TestData.insertContest("Photo contest", 2026, "Ukraine").getId
    val w = World(wlm, wle, photo, seriesPhoto, email = Unique.email("tina"), otherEmail = Unique.email("omar"),
      rootEmail = Unique.email("root"), loneEmail = Unique.email("lone"), seriesEmail = Unique.email("sam"),
      photoEmail = Unique.email("pat"))
    val hash = Some(TestPasswords.secretHash)
    val root = TestData.createAccountIn(User(w.rootEmail, w.rootEmail, password = hash, isRoot = true))
    val series = SeriesJdbc.create(Unique.name("Nature photos"), Some("wle"), Some("Ukraine"), None, root.getId)
    sql"UPDATE contest_jury SET series_id = $series WHERE id = $seriesPhoto".update.apply()
    val tina = TestData.createAccountIn(User(w.email, w.email, None, Set("jury"), hash, Some(wlm)))
    UserContestJdbc.createMembership(tina.getId, wle, "organizer")
    TestData.createAccountIn(User(w.otherEmail, w.otherEmail, None, Set("jury"), hash, Some(wlm)))
    TestData.createAccountIn(User(w.photoEmail, w.photoEmail, None, Set("jury"), hash, Some(photo)))
    TestData.createAccountIn(User(w.seriesEmail, w.seriesEmail, None, Set("jury"), hash, Some(seriesPhoto)))
    TestData.createAccountIn(User(w.loneEmail, w.loneEmail, password = hash))
    w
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
        val w = setUp()
        forall(Seq(
          (w.email, w.in(w.wlm), "autumn"), // Wiki Loves Monuments
          (w.email, w.in(w.wle), "spring"), // Wiki Loves Earth: the session's contest picks the page's
          (w.photoEmail, w.in(w.photo), "codex"), // a contest of no type
          (w.seriesEmail, w.in(w.seriesPhoto), "spring") // in a series of type WLE, whatever its name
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
        val w = setUp()
        forall(Seq(Style.Spring, Style.Codex, Style.Autumn)) { set =>
          User.updateStyle(idOf(w.email), Some(set))
          val result = page(app, w.email, w.in(w.wle))
          (shown(result) === set.value) and (styleCookie(result).map(_.value) === Some(set.value))
        }
        User.updateStyle(idOf(w.email), None)
        shown(page(app, w.email, w.in(w.wle))) === "spring"
      }
    }

    "show the contest's set whatever the cookie says, and write it over the cookie" in {
      testDbApp { implicit app =>
        val w = setUp()
        forall(Seq("spring", "codex", "SPRING", "\"><script>alert(1)</script>")) { value =>
          val result = page(app, w.email, w.in(w.wlm), Seq(Cookie(Style.CookieName, value)))
          (shown(result) === "autumn") and (styleCookie(result).map(_.value) === Some("autumn")) and
            (contentAsString(result) must not(contain("alert(1)")))
        }
      }
    }

    "write no cookie when the cookie holds the set shown already" in {
      testDbApp { implicit app =>
        val w = setUp()
        val result = page(app, w.email, w.in(w.wlm), Seq(Cookie(Style.CookieName, "autumn")))
        shown(result) === "autumn"
        styleCookie(result) must beNone
      }
    }

    "write the cookie HttpOnly, SameSite=Lax, path /, for a year, not Secure under the test's session" in {
      testDbApp { implicit app =>
        val w = setUp()
        val cookie = styleCookie(page(app, w.email, w.in(w.wlm)))
        cookie.map(_.httpOnly) === Some(true)
        cookie.flatMap(_.sameSite) === Some(Cookie.SameSite.Lax)
        cookie.map(_.path) === Some("/")
        cookie.flatMap(_.maxAge) === Some(365 * 24 * 3600)
        cookie.map(_.secure) === Some(false)
      }
    }

    "be Wikimedia Codex for root without a contest, and for a user in no contest" in {
      testDbApp { implicit app =>
        val w = setUp()
        val root = page(app, w.rootEmail, None, Seq(Cookie(Style.CookieName, "spring")))
        status(root) === OK
        shown(root) === "codex"
        styleCookie(root).map(_.value) === Some("codex")
        session(root).get(Secured.CurrentContestId) must beNone
        val lone = page(app, w.loneEmail, None)
        status(lone) === OK
        shown(lone) === "codex"
      }
    }

    "write no cookie for a script's request, a prefetch or a POST" in {
      testDbApp { implicit app =>
        val w = setUp()
        forall(Seq(Seq("X-Requested-With" -> "XMLHttpRequest"), Seq("Sec-Fetch-Mode" -> "cors"),
          Seq("Sec-Purpose" -> "prefetch"))) { headers =>
          styleCookie(page(app, w.email, w.in(w.wlm), headers = headers)) must beNone
        }
        val post = route(app,
          FakeRequest(POST, "/theme")
            .withSession(Secured.UserName -> w.email, Secured.CurrentContestId -> w.wlm.toString)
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
        val w = setUp()
        styleCookie(page(app, w.email, w.in(w.wlm))).map(_.secure) === Some(true)
      }
    }

    "not be written on a page a shared cache may keep (#393 review)" in {
      testDbApp { implicit app =>
        // the app's filter around a signed-in page GET's action whose result says Cache-Control: public: as the
        // session cookie, no style cookie, else a shared cache would hand one user's look to others
        val filter = app.injector.instanceOf[StyleCookieFilter]
        def pageWith(headers: (String, String)*) = EssentialAction(_ =>
          Accumulator.done(
            Results.Ok("page").withHeaders(headers: _*).addAttr(PageStyle.Shown, Style.Autumn: Style)))
        def run(headers: (String, String)*): Future[Result] =
          runChecked(filter(pageWith(headers: _*)))(FakeRequest(GET, "/x"))(app.materializer)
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
    * session's CSRF token and, if given, the contest; as Tina in the first contest unless `as` is given.
    */
  private def post(app: Application, sessionToken: String, w: World, as: Option[String] = None,
      contest: Option[Option[String]] = None, body: Seq[(String, String)]): Future[Result] =
    route(app,
      FakeRequest(POST, "/style")
        .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
        .withSession(Seq(Secured.UserName -> as.getOrElse(w.email), "csrfToken" -> sessionToken) ++
          contest.getOrElse(w.in(w.wlm)).map(Secured.CurrentContestId -> _): _*)
        .withFormUrlEncodedBody(body: _*))
      .get

  "POST /style" should {

    "be refused without the CSRF token, or with a forged one, changing nothing" in {
      withCsrfApp { app =>
        val w = setUp()
        val missing = post(app, token(app), w, body = Seq("style" -> "spring"))
        status(missing) === FORBIDDEN
        val forged = post(app, token(app), w, body = Seq("style" -> "spring", "csrfToken" -> "forged"))
        status(forged) === FORBIDDEN
        styleOf(w.email) must beNone
        styleCookie(missing) must beNone
      }
    }

    "treat a signed-out POST as other POSTs, changing nothing" in {
      withCsrfApp { app =>
        val w = setUp()
        def signedOut(path: String) =
          route(app,
            FakeRequest(POST, path).withHeaders(ACCEPT -> "text/html")
              .withFormUrlEncodedBody("style" -> "spring"))
            .get
        val style = signedOut("/style")
        val switch = signedOut(s"/switch-contest/${w.wle}")
        status(style) === status(switch)
        redirectLocation(style) === redirectLocation(switch)
        // signed out, no account's style is stored: none of the example's
        Seq(w.email, w.otherEmail, w.rootEmail, w.loneEmail, w.seriesEmail, w.photoEmail).flatMap(styleOf) must beEmpty
      }
    }

    "store the choice in the user's own row only, clear it for As the contest, and go back to the local page" in {
      withCsrfApp { app =>
        val w = setUp()
        val sessionToken = token(app)
        forall(Seq("spring" -> Some("spring"), "codex" -> Some("codex"), "autumn" -> Some("autumn"), "contest" -> None)) {
          case (value, stored) =>
            val result = post(app, sessionToken, w,
              body = Seq("style" -> value, "csrfToken" -> sessionToken,
                "returnTo" -> s"/contest/${w.wlm}/files?page=2",
                // a user id in the form changes nothing: only the session's user is updated
                "id" -> idOf(w.otherEmail).toString))
            (status(result) === SEE_OTHER) and
              (redirectLocation(result) === Some(s"/contest/${w.wlm}/files?page=2")) and
              (styleOf(w.email) === stored) and (styleOf(w.otherEmail) must beNone) and
              // the page it goes back to writes the cookie, not the POST; the session's contest stays
              (styleCookie(result) must beNone) and
              (session(result).get(Secured.CurrentContestId) must beNone.or(beSome(w.wlm.toString)))
        }
      }
    }

    "go to the start page for an external, protocol-relative or missing returnTo" in {
      withCsrfApp { app =>
        val w = setUp()
        val sessionToken = token(app)
        forall(Seq(Some("https://evil.example/"), Some("//evil.example/x"), Some("/\\evil.example"), None)) {
          returnTo =>
            val result = post(app, sessionToken, w,
              body = Seq("style" -> "autumn", "csrfToken" -> sessionToken) ++ returnTo.map("returnTo" -> _))
            (status(result) === SEE_OTHER) and (redirectLocation(result) === Some(routes.LoginController.index.url))
        }
        styleOf(w.email) === Some("autumn")
      }
    }

    "change nothing for any other value" in {
      withCsrfApp { app =>
        val w = setUp()
        val sessionToken = token(app)
        User.updateStyle(idOf(w.email), Some(Style.Spring))
        forall(Seq(Some("purple"), Some("\"><script>alert(1)</script>"), Some("SPRING"), Some("wle"), Some(" autumn"),
          Some(""), Some("dark"), None)) { value =>
          val result = post(app, sessionToken, w,
            body = Seq("csrfToken" -> sessionToken, "returnTo" -> s"/contest/${w.wlm}/files") ++ value.map("style" -> _))
          (status(result) === SEE_OTHER) and (redirectLocation(result) === Some(s"/contest/${w.wlm}/files")) and
            (styleOf(w.email) === Some("spring"))
        }
      }
    }

    "work for root without a contest and for a user in no contest" in {
      withCsrfApp { app =>
        val w = setUp()
        val sessionToken = token(app)
        val root = post(app, sessionToken, w, as = Some(w.rootEmail), contest = Some(None),
          body = Seq("style" -> "autumn", "csrfToken" -> sessionToken))
        status(root) === SEE_OTHER
        styleOf(w.rootEmail) === Some("autumn")
        session(root).get(Secured.CurrentContestId) must beNone

        val lone = post(app, sessionToken, w, as = Some(w.loneEmail), contest = Some(None),
          body = Seq("style" -> "spring", "csrfToken" -> sessionToken))
        status(lone) === SEE_OTHER
        styleOf(w.loneEmail) === Some("spring")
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
        val w = setUp()
        val result = route(app,
          FakeRequest(GET, "/users/edit/" + idOf(w.email))
            .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> w.email, Secured.CurrentContestId -> w.wlm.toString,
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
          (form.select("input[name=returnTo]").attr("value") === "/users/edit/" + idOf(w.email)) and
          (menuItems(d) === Seq(
            ("contest", "As the contest (Autumn)", true),
            ("codex", "Wikimedia Codex", false),
            ("spring", "Spring", false),
            ("autumn", "Autumn", false)))
      }
    }

    "mark the user's own choice, As the contest still naming the contest's set" in {
      testDbApp { implicit app =>
        val w = setUp()
        forall(Seq(Style.Codex -> "Wikimedia Codex", Style.Spring -> "Spring", Style.Autumn -> "Autumn")) {
          case (set, name) =>
            User.updateStyle(idOf(w.email), Some(set))
            val d = doc(page(app, w.email, w.in(w.wle), Seq(Cookie(Theme.CookieName, "light"))))
            (d.select("#theme-menu").attr("title") === s"Appearance: Light, $name") and
              (menuItems(d).map(_._2).head === "As the contest (Spring)") and
              (menuItems(d).filter(_._3).map(_._1) === Seq(set.value)) and
              (menuItems(d).map(_._1) === menuValues)
        }
      }
    }

    "name Wikimedia Codex for As the contest of root without a contest, and of a user in no contest" in {
      testDbApp { implicit app =>
        val w = setUp()
        User.updateStyle(idOf(w.rootEmail), Some(Style.Autumn))
        val root = doc(page(app, w.rootEmail, None))
        val lone = doc(page(app, w.loneEmail, None))
        (menuItems(root).head === (("contest", "As the contest (Wikimedia Codex)", false))) and
          (menuItems(root).filter(_._3).map(_._1) === Seq("autumn")) and
          (menuItems(lone).head === (("contest", "As the contest (Wikimedia Codex)", true)))
      }
    }

    "name no set for As the contest on an error page, whose set the builders didn't read" in {
      testDbApp { implicit app =>
        val w = setUp()
        val result = route(app,
          FakeRequest(GET, "/no-such-page")
            .withHeaders(ACCEPT -> "text/html")
            .withSession(Secured.UserName -> w.email, Secured.CurrentContestId -> w.wlm.toString))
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

    /** The profile form's POST as `as`, in the contest, for `user`'s row, with `extra` fields. */
    def save(app: Application, contest: Long, as: String, user: User, extra: (String, String)*) =
      route(app,
        FakeRequest(POST, "/users/save")
          .withSession(Secured.UserName -> as, Secured.CurrentContestId -> contest.toString)
          .withFormUrlEncodedBody(Seq(
            "id" -> user.getId.toString,
            "fullname" -> user.fullname,
            "email" -> user.email,
            "contest" -> contest.toString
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
        val w = setUp()
        val d = doc(page(app, w.email, w.in(w.wlm)))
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
        User.updateStyle(idOf(w.email), Some(Style.Spring))
        val chosen = radios(doc(page(app, w.email, w.in(w.wlm)))).filter(_._3).map(_._1) === Seq("spring")

        // another user's edit page has none
        val adminEmail = Unique.email("admin")
        val admin =
          TestData.createAccount(
            User(adminEmail, adminEmail, None, Set("admin"), Some("hash"), Some(w.wlm)))
        val other = route(app,
          FakeRequest(GET, "/users/edit/" + idOf(w.email))
            .withSession(Secured.UserName -> admin.email, Secured.CurrentContestId -> w.wlm.toString))
          .get
        own and chosen and (status(other) === OK) and (doc(other).select("input[name=style]").size === 0)
      }
    }

    "store the own profile's Colours, clear it for As the contest, and write no cookie" in {
      testDbApp { implicit app =>
        val w = setUp()
        val tina = User.findByEmail(w.email).head
        forall(Seq("spring" -> Some("spring"), "codex" -> Some("codex"), "autumn" -> Some("autumn"), "contest" -> None)) {
          case (value, stored) =>
            val result = save(app, w.wlm, w.email, tina, "style" -> value)
            (status(result) === SEE_OTHER) and (styleOf(w.email) === stored) and (styleCookie(result) must beNone)
        }
      }
    }

    "change nothing for another value, or without the field" in {
      testDbApp { implicit app =>
        val w = setUp()
        val tina = User.findByEmail(w.email).head
        User.updateStyle(tina.getId, Some(Style.Spring))
        forall(Seq(Some("purple"), Some("SPRING"), Some(""), Some("wle"), None)) { value =>
          val result = save(app, w.wlm, w.email, tina, value.map("style" -> _).toSeq: _*)
          (status(result) === SEE_OTHER) and (styleOf(w.email) === Some("spring"))
        }
      }
    }

    "not touch another user's choice when an admin saves their profile, which is saved" in {
      testDbApp { implicit app =>
        val w = setUp()
        val adminEmail = Unique.email("admin")
        val admin =
          TestData.createAccount(
            User(adminEmail, adminEmail, None, Set("admin"), Some("hash"), Some(w.wlm)))
        val omar = User.findByEmail(w.otherEmail).head
        User.updateStyle(omar.getId, Some(Style.Spring))
        forall(Seq("autumn", "contest")) { value =>
          // a new name too: the save went through (a refusal is a redirect as well)
          val result = save(app, w.wlm, admin.email, omar.copy(fullname = s"Omar $value"), "style" -> value)
          (status(result) === SEE_OTHER) and (User.findByEmail(w.otherEmail).head.fullname === s"Omar $value") and
            (styleOf(w.otherEmail) === Some("spring")) and (styleOf(admin.email) must beNone)
        }
      }
    }

    "not give a new account a set when an admin creates it with one" in {
      testDbApp { implicit app =>
        val w = setUp()
        val adminEmail = Unique.email("admin")
        val admin =
          TestData.createAccount(
            User(adminEmail, adminEmail, None, Set("admin"), Some("hash"), Some(w.wlm)))
        val newEmail = Unique.email("new")
        implicit val mat: Materializer = app.materializer
        // a mailer that sends nothing: a new member may get the contest's greeting
        val controller = new UserController(app.injector.instanceOf[ControllerComponents],
          new UserService(mock[SMTPOrWikiMail], app.configuration, passwords = PasswordUse.On, tx = PoolTxRunner,
            links = new RouteAccountLinks),
          app.injector.instanceOf[BlockingExecutionContext], passwords = PasswordUse.On, tx = PoolTxRunner,
          hasher = PasswordHasher.default)
        val result = call(controller.saveUser(),
          FakeRequest(POST, "/users/save")
            .withSession(Secured.UserName -> admin.email, Secured.CurrentContestId -> w.wlm.toString)
            .withFormUrlEncodedBody(
              "id" -> "0", "fullname" -> "New Juror", "email" -> newEmail, "roles" -> "jury",
              "contest" -> w.wlm.toString, "style" -> "spring").withCSRFToken)
        (status(result) === SEE_OTHER) and (User.findByEmail(newEmail).map(_.style) === Seq(None))
      }
    }

    "keep the Colours sent when the form comes back with an error, storing nothing" in {
      testDbApp { implicit app =>
        val w = setUp()
        val tina = User.findByEmail(w.email).head
        val result = save(app, w.wlm, w.email, tina.copy(fullname = ""), "style" -> "spring")
        (status(result) === BAD_REQUEST) and (styleOf(w.email) must beNone) and
          (radios(doc(result)).filter(_._3).map(_._1) === Seq("spring"))
      }
    }
  }

  "a signed-out page" should {

    "show the cookie's set, Codex with none or any other value, and never write the cookie" in {
      testDbApp { implicit app =>
        val w = setUp()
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
        val w = setUp()
        val result = route(app,
          FakeRequest(POST, "/logout")
            .withSession(Secured.UserName -> w.email, Secured.CurrentContestId -> w.wlm.toString)
            .withCookies(Cookie(Style.CookieName, "autumn")))
          .get
        status(result) === SEE_OTHER
        styleCookie(result) must beNone // neither written nor discarded
      }
    }

    "show an invitation's contest's set, whatever the cookie, and a link without a contest the cookie's" in {
      testDbApp { implicit app =>
        val w = setUp()
        val invitee = TestData.createAccount(User("Ivy", Unique.email("ivy"), None, Set.empty, None))
        def invitation(contest: Long) = TestData.createLink(invitee.getId, AccountTokenJdbc.Invitation,
          invitee.email, Some(contest), Some("jury"))._2
        def open(token: String) = route(app,
          FakeRequest(GET, s"/invitation/$token")
            .withCookies(Cookie(Style.CookieName, "spring")))
          .get
        forall(Seq(w.wlm -> "autumn", w.wle -> "spring", w.photo -> "codex", w.seriesPhoto -> "spring")) {
          case (contest, set) =>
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
        val w = setUp()
        val invitee = TestData.createAccount(User("Ivy", Unique.email("ivy"), None, Set.empty, None))
        val used = TestData.createLink(invitee.getId, AccountTokenJdbc.Invitation, invitee.email, Some(w.wle),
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
