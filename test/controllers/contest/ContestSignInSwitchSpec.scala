package controllers
package contest

import controllers.account.own.OwnProfileRequests
import db.scalikejdbc.{ContestChangeJdbc, ContestJuryJdbc, PasswordUse, PoolTxRunner, User}
import modules.BlockingExecutionContext
import org.jsoup.nodes.Document
import org.specs2.matcher.MatchResult
import play.api.Application
import play.api.libs.json.Json
import play.api.mvc.{ControllerComponents, Result, Session}
import play.api.test.CSRFTokenHelper._
import play.api.test._
import services.oauth.{OAuthProviders, OAuthSettings}
import services.series.{ContestSeries, SeriesAdmins}
import testkit.SignIn.sessionFor
import testkit.{AuthzCast, CsrfTestApp, LogCapture, ScopedAppDbSpec, TestData, Unique}

import java.time.Year
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** A contest's page to switch its passwords off and on ([[SignInSwitchController]]): who would be left without a way
  * to sign in, and what the switch writes. Who may open and send it: the contest's admins and root.
  */
class ContestSignInSwitchSpec extends ScopedAppDbSpec with OwnProfileRequests {

  private val NoProvider = "Passwords can't be switched off: this address offers no other way to sign in."

  private def switch(offered: OAuthSettings, passwords: PasswordUse)(implicit
      app: Application): SignInSwitchController =
    new SignInSwitchController(app.injector.instanceOf[ControllerComponents],
      app.injector.instanceOf[BlockingExecutionContext], offered, passwords, PoolTxRunner)

  private def path(contestId: Long) = s"/admin/contests/$contestId/sign-in"

  private def session(by: User, current: Option[Long]): Session = Session(sessionFor(by, current).toMap)

  private def page(contestId: Long, by: Session, offered: OAuthSettings = settings,
      passwords: PasswordUse = PasswordUse.On)(implicit app: Application): Future[Result] =
    call(switch(offered, passwords).contest(contestId), get(path(contestId), session = by).withCSRFToken)

  private def send(contestId: Long, by: Session, fields: Seq[(String, String)], offered: OAuthSettings = settings,
      passwords: PasswordUse = PasswordUse.On)(implicit app: Application): Future[Result] =
    call(switch(offered, passwords).saveContest(contestId),
      FakeRequest(POST, path(contestId)).withHeaders(HOST -> Host).withSession(by.data.toSeq: _*)
        .withFormUrlEncodedBody(fields: _*).withCSRFToken)

  private val Off = Seq("passwords" -> "off")
  private val On = Seq("passwords" -> "on")

  private def isOn(contestId: Long): Boolean = ContestJuryJdbc.passwordsOn(contestId).get

  private def changes(contestId: Long) =
    ContestChangeJdbc.findByContestOf(contestId, Seq(ContestChangeJdbc.Passwords), 10).sortBy(_.id)

  private def admin(contestId: Long, password: Option[String] = Some(Secret)): User =
    account(Unique.email("admin"), Some(contestId), "admin", password)

  private def named(name: String, contestId: Long, password: Option[String]): User =
    person(Unique.name(name), Unique.email("named"), Some(contestId), password = password)

  /** The value the page's button sends, if it has one. */
  private def button(page: Document): Option[String] =
    Option(page.selectFirst("form#sign-in-switch input[name=passwords]")).map(_.attr("value"))

  "the page of a contest's passwords [A-46]" should {

    "show its admin and root the state, and who would be left out, told apart, with a link to each" in testDbApp {
      implicit app =>
        val id = contestWith(passwordsOn = true)
        val by = admin(id)
        val (password, never) = (named("With password", id, Some(Secret)), named("Never", id, None))
        val linked = named("Linked", id, Some(Secret))
        link(linked, OAuthProviders.Google): Unit

        forall(Seq(session(by, Some(id)), session(TestData.createRoot(), None))) { session =>
          val result = page(id, session)
          val html = pageOf(result)
          val rows = html.select("#sign-in-left-out-list li").asScala
          def row(user: User) = rows.find(_.text.contains(user.fullname)).get
          (status(result) === OK) and (header(CACHE_CONTROL, result) === Some("no-store")) and
            (html.select("h1").text must startWith("Passwords in this contest")) and
            (html.select("#sign-in-state").text === "Passwords are switched on in this contest.") and
            (html.select(
              "#sign-in-left-out").text === "Active members with no way to sign in without a password: 3") and
            (rows.size === 3) and
            (html.select("#sign-in-left-out-may").text ===
              "Someone whose confirmed email address belongs to a Google or Wikimedia account may still be able to " +
              "sign in with it; this list can't tell.") and
            (row(password).text must contain("has only a password")) and
            (row(never).text must contain("has no sign-in yet")) and
            (row(never).select("a").attr("href") === routes.UserController.editUser(never.getId, Some(id)).url) and
            (html.text must not(contain(linked.fullname))) and (html.text must not(contain("contest.sign.in"))) and
            (button(html) === Some("off")) and
            (html.select("form#sign-in-switch button").text === "Switch passwords off")
        }
    }

    "say that every member has another way, where all have" in testDbApp { implicit app =>
      val id = contestWith(passwordsOn = true)
      val by = admin(id)
      link(by, OAuthProviders.Wikimedia): Unit
      val html = pageOf(page(id, session(by, Some(id))))
      (html.select("#sign-in-left-out").text === "Nobody would be left without a way to sign in.") and
        (html.select("#sign-in-left-out-list, #sign-in-left-out-help, #sign-in-left-out-may").size === 0)
    }

    "mark the admin's own row, who stays signed in and can switch it on again" in testDbApp { implicit app =>
      val id = contestWith(passwordsOn = true)
      val by = admin(id)
      val other = named("Other", id, Some(Secret))
      val before = session(by, Some(id))
      val list = pageOf(page(id, before)).select("#sign-in-left-out-list li").asScala
      val own = list.filter(_.select(".sign-in-you").size > 0)

      val off = after(send(id, before, Off), before)
      val html = pageOf(page(id, off))
      (own.map(_.select("a").text) === Seq(by.fullname)) and (own.head.select(".sign-in-you").text === "you") and
        (own.head.text must not(contain(other.fullname))) and
        (isOn(id) must beFalse) and (html.select("#sign-in-state").text must contain("switched off")) and
        (button(html) === Some("on")) and
        // the list reads the same before and after
        (html.select("#sign-in-left-out-list li").asScala.map(_.text) === list.map(_.text)) and
        (status(send(id, off, On)) === SEE_OTHER) and (isOn(id) must beTrue)
    }

    "say so while the installation's switch is off, and still change the contest's" in testDbApp { implicit app =>
      val id = contestWith(passwordsOn = true)
      val by = session(admin(id), Some(id))
      val html = pageOf(page(id, by, passwords = PasswordUse.Off))
      (html.select("#sign-in-installation-off").size === 1) and
        (pageOf(page(id, by)).select("#sign-in-installation-off").size === 0) and
        (status(send(id, by, Off, passwords = PasswordUse.Off)) === SEE_OTHER) and (isOn(id) must beFalse) and
        (status(send(id, by, On, passwords = PasswordUse.Off)) === SEE_OTHER) and (isOn(id) must beTrue)
    }

    "be linked from the contest's users page" in testDbApp { implicit app =>
      val id = contestWith(passwordsOn = true)
      val users = pageOf(call(profiles().users(Some(id)),
        get("/admin/users", session = session(admin(id), Some(id))).withCSRFToken))
      users.select(s"a[href='${path(id)}']").text === "Passwords in this contest"
    }
  }

  "switching a contest's passwords [A-46]" should {

    "write the column, a change-log entry and a log line each way, and say so" in testDbApp { implicit app =>
      val id = contestWith(passwordsOn = true)
      val by = admin(id)
      val before = session(by, Some(id))
      val (sent, logs) = LogCapture.ids(contests = Seq(id))("security.account") {
        Seq(Off, On).map { fields =>
          val result = send(id, before, fields)
          (redirectLocation(result), isOn(id), flash(result))
        }
      }
      val notices = sent.map { case (_, _, flash) =>
        pageOf(call(switch(settings, PasswordUse.On).contest(id),
          get(path(id), session = before).withFlash(flash.data.toSeq: _*).withCSRFToken))
          .select("#sign-in-notice[role=status]").text
      }
      (sent.map { case (to, on, _) => to -> on } ===
        Seq(Some(path(id)) -> false, Some(path(id)) -> true)) and
        (changes(id).map(c => (c.actorId, c.detail)) === Seq(
          by.getId -> Json.obj("from" -> true, "to" -> false),
          by.getId -> Json.obj("from" -> false, "to" -> true))) and
        (logs("security.account") === Seq(
          s"contest_passwords contestId=$id by=${by.getId} on=false",
          s"contest_passwords contestId=$id by=${by.getId} on=true")) and
        (notices === Seq("Passwords are now switched off in this contest.",
          "Passwords are now switched on in this contest."))
    }

    "write nothing for the state it already has" in testDbApp { implicit app =>
      val id = contestWith(passwordsOn = true)
      val by = session(admin(id), Some(id))
      val first = status(send(id, by, On))
      val none = changes(id)
      status(send(id, by, Off)): Unit
      (first === SEE_OTHER) and (none must beEmpty) and (status(send(id, by, Off)) === SEE_OTHER) and
        (changes(id).size === 1)
    }

    "be refused where the host offers no provider, with no button to do it, but only off" in testDbApp {
      implicit app =>
        val id = contestWith(passwordsOn = true)
        val by = session(admin(id), Some(id))
        val none = OAuthSettings.disabled
        val opened = pageOf(page(id, by, offered = none))
        val refused = send(id, by, Off, offered = none)
        val refusedPage = pageOf(refused)
        val unchanged = isOn(id) && changes(id).isEmpty
        ContestJuryJdbc.setPasswordsOn(id, on = false): Unit
        (opened.select("#sign-in-no-provider").text === NoProvider) and (button(opened) must beNone) and
          // somebody is listed, but no advice to use what the host doesn't offer
          (opened.select("#sign-in-left-out-list li").size === 1) and
          (opened.select("#sign-in-left-out-help, #sign-in-left-out-may").size === 0) and
          (status(refused) === CONFLICT) and (refusedPage.select("#sign-in-no-provider").text === NoProvider) and
          (unchanged must beTrue) and
          (button(pageOf(page(id, by, offered = none))) === Some("on")) and
          (status(send(id, by, On, offered = none)) === SEE_OTHER) and (isOn(id) must beTrue)
    }

    "be done already for off where the host offers no provider but the contest is off" in testDbApp { implicit app =>
      val id = contestWith(passwordsOn = false)
      val result = send(id, session(admin(id), Some(id)), Off, offered = OAuthSettings.disabled)
      (redirectLocation(result) === Some(path(id))) and (isOn(id) must beFalse) and (changes(id) must beEmpty)
    }

    "be refused for another value, or none" in testDbApp { implicit app =>
      val id = contestWith(passwordsOn = true)
      val by = session(admin(id), Some(id))
      forall(Seq(Nil, Seq("passwords" -> ""), Seq("passwords" -> "false"), Seq("passwords" -> "OFF"))) { fields =>
        (status(send(id, by, fields)) === BAD_REQUEST) and (isOn(id) must beTrue) and (changes(id) must beEmpty)
      }
    }

    "leave \"Undo batch\" of a series assignment made before it possible" in testDbApp { implicit app =>
      val contest = newContest()
      val root = TestData.createRoot()
      val batch = ContestSeries.confirm(
        Seq(ContestSeries.Choice(None, Unique.name("Series"), None, None, None, Seq(contest.getId))),
        root.getId).toOption.get
      val series = ContestJuryJdbc.findById(contest.getId).flatMap(_.seriesId)
      (status(send(contest.getId, session(root, None), Off)) === SEE_OTHER) and (series must beSome) and
        (changes(contest.getId).map(_.seriesId) === Seq(series)) and
        (ContestSeries.undoBatch(batch, root.getId) === Right((Seq(contest.getId), Nil))) and
        (ContestJuryJdbc.findById(contest.getId).flatMap(_.seriesId) must beNone)
    }

    "be in the change log of the contest's page for root" in testDbApp { implicit app =>
      val id = contestWith(passwordsOn = true)
      val by = admin(id)
      status(send(id, session(by, Some(id)), Off)): Unit
      val log = pageOf(route(app,
        get(s"/admin/contests/$id/series", session = session(TestData.createRoot(), None))
          .withHeaders(HOST -> "localhost").withCSRFToken)
        .get)
      val entry = log.select("#contest-changes tr[data-kind=passwords]")
      (entry.size === 1) and (entry.text must contain("Passwords switched on or off")) and
        (entry.text must contain(by.fullname)) and (entry.text must contain("""{"from":true,"to":false}"""))
    }
  }

  "who may open and send it" should {

    /** Refused with `check`, the page and both values: nothing written, the session's contest as it was. */
    def refusedBoth(id: Long, by: Session)(check: Future[Result] => MatchResult[Any])(implicit
        app: Application): MatchResult[Any] =
      forall(Seq(page(id, by), send(id, by, Off), send(id, by, On))) { result =>
        check(result) and
          (after(result, by).get(Secured.CurrentContestId) === by.get(Secured.CurrentContestId)) and
          (isOn(id) must beTrue) and (changes(id) must beEmpty)
      }

    "not be another contest's admin, an organizer, a juror or an inactive admin" in testDbApp { implicit app =>
      val Seq(id, other) = Seq.fill(2)(contestWith(passwordsOn = true))
      val cast = AuthzCast(id, other, inactive = AuthzCast.Inactive.NoRoleHere("admin"), tag = Unique.tag()).create()
      forall(Seq(cast.otherAdmin -> other, cast.organizer -> id, cast.juror -> id, cast.inactive.get -> other)) {
        case (user, current) => refusedBoth(id, session(user, Some(current)))(r => status(r) === FORBIDDEN)
      }
    }

    "be a series admin whose grant reaches the contest, and no other" in testDbApp { implicit app =>
      val root = TestData.createRoot()
      val year = Year.now().getValue

      /** A series' contests of these years and its admin (from last year on), with no membership left. */
      def series(country: String, years: Int*): (Seq[Long], User) = {
        val seriesId = ContestSeries.createSeriesTx(Unique.name(country), Some("wlm"), Some(country), None,
          root.getId).toOption.get
        val contests = years.map { y =>
          val contest = TestData.insertContest("Wiki Loves Monuments", y, country).getId
          ContestSeries.setSeries(contest, Some(seriesId), root.getId, None) must beRight
          contest
        }
        val by = account(Unique.email("series"), contests.lastOption, "organizer")
        SeriesAdmins.grant(root, seriesId, by.getId, None, None) must beRight
        TestData.removeMembership(by.getId, contests.last)
        (contests, by)
      }
      val (Seq(old, now), by) = series("Nepal", 2019, year)
      val (_, another) = series("Bhutan", year)
      val reaching = session(by, None)

      // a year before the grant's: an organizer there; another series' admin: nobody here
      val refused = refusedBoth(old, reaching)(r => status(r) === FORBIDDEN) and
        refusedBoth(now, session(another, None))(r => status(r) === FORBIDDEN)
      refused and (status(page(now, reaching)) === OK) and (status(send(now, reaching, Off)) === SEE_OTHER) and
        (isOn(now) must beFalse) and (changes(now).map(_.actorId) === Seq(by.getId)) and
        (status(send(now, reaching, On)) === SEE_OTHER) and (isOn(now) must beTrue)
    }

    "need a signed-in user" in testDbApp { implicit app =>
      val id = contestWith(passwordsOn = true)
      refusedBoth(id, Session())(r => redirectLocation(r) must beSome(startWith("/auth")))
    }

    "be in the contest the page is for: the page switches the session's to it, the form doesn't" in testDbApp {
      implicit app =>
        val Seq(id, other) = Seq.fill(2)(contestWith(passwordsOn = true))
        val by = admin(id)
        TestData.addMembership(by.getId, other, "admin")
        val before = session(by, Some(other))
        val sent = send(id, before, Off)
        (status(sent) === SEE_OTHER) and (isOn(id) must beFalse) and (isOn(other) must beTrue) and
          (after(sent, before).get(Secured.CurrentContestId) === Some(other.toString)) and
          (after(page(id, before), before).get(Secured.CurrentContestId) === Some(id.toString))
    }

    "get a 404 for a contest that doesn't exist, as root" in testDbApp { implicit app =>
      val root = session(TestData.createRoot(), None)
      // a contest id below the database's 1,000,000 (testing practices §2.1a): no contest has it
      forall(Seq(page(999999L, root), send(999999L, root, Off), send(999999L, root, On)))(r => status(r) === NOT_FOUND)
    }

    "send the CSRF token" in CsrfTestApp.withCsrfApp { implicit app =>
      val id = contestWith(passwordsOn = false)
      val token = CsrfTestApp.token(app)
      val by = session(admin(id), Some(id)) + ("csrfToken" -> token)
      def post(fields: (String, String)*) =
        status(route(app,
          FakeRequest(POST, path(id)).withHeaders(ACCEPT -> "text/html").withSession(by.data.toSeq: _*)
            .withFormUrlEncodedBody(On ++ fields: _*))
          .get)
      val refused = post()
      val unchanged = !isOn(id)
      (refused === FORBIDDEN) and (unchanged must beTrue) and (post("csrfToken" -> token) === SEE_OTHER) and
        (isOn(id) must beTrue)
    }
  }
}
