package controllers
package site.http

import controllers.site.http.DenialContestReasonFixture.{fixture, label, names}
import db.scalikejdbc.{Round, User}
import play.api.Application
import play.api.libs.json.JsObject
import play.api.libs.json.Json
import play.api.mvc.RequestHeader
import play.api.mvc.{ControllerComponents, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.LogCapture
import testkit.ScopedAppDbSpec
import testkit.TestData
import testkit.TestData.memberOf
import testkit.Unique

import java.util.regex.Pattern
import scala.concurrent.Future

/** The denial page of a page of a contest the account has no role in (a link to a round of
  * another contest): it says so first, without naming that contest, lists the account's own
  * contests with its role in each, and says whom to ask; it no longer puts "this page is for:
  * Admin" beside "your role in <the account's contest>: Admin" (26.11.5, reference 5b176f4a). The examples without the
  * Play app are in [[DenialContestReasonDbSpec]].
  */
class DenialContestReasonSpec extends ScopedAppDbSpec {

  private def get(path: String, user: User, currentContest: Option[Long], headers: (String, String)*)(implicit
      app: Application
  ): Future[Result] =
    route(app,
      FakeRequest(GET, path)
        .withSession(
          Seq(Secured.UserName -> user.email) ++ currentContest.map(Secured.CurrentContestId -> _.toString): _*)
        .withHeaders(headers: _*)
        .withCSRFToken
    ).get

  private def gallery(round: Round) = s"/gallery/round/${round.getId}/user/0/page/1"

  "a page of a contest the account has no role in" should {
    "say so, list the account's contests with its roles, and whom to ask, without naming that contest" in {
      testDbApp { implicit app =>
        val f = fixture()
        val round = f.round
        val admin = memberOf(Unique.email("ann"), f.own.getId -> "admin")

        val (result, log) = LogCapture.ids(accounts = admin.id).lines("security.authz") {
          val result = get(gallery(round), admin, f.own.id)
          status(result)
          result
        }
        val html = contentAsString(result)

        status(result) === FORBIDDEN
        html must contain(s"You are signed in as ${admin.email}.")
        html must contain("The requested page belongs to a contest in which this account has no role.")
        html must contain("This account’s roles:")
        html must contain(s"<li>Admin in “${label(f.own)}”</li>")
        html must contain("If you need this page, ask an admin of that contest to add this account to it.")
        html must beMatching("""(?s).*Reference: [0-9a-f]{8}, \d{4}-\d\d-\d\d \d\d:\d\d UTC.*""")
        // what the page needs in the other contest beside the account's role was the contradiction
        html must not(contain("This page is for"))
        html must not(contain("Your role in"))
        html must not(contain("ask your contest admin"))
        html must not(contain("does not have permission to open"))
        // the other contest and its round are not named
        names(html, f.other) must beFalse
        html must not(contain("Round of twenty"))
        // the way forward: the account's own contest, and signing in with another account
        html must contain(routes.GalleryController.contestFiles(f.own.getId).url)
        html must contain("Sign out and sign in with another account")
        // the log line has the target contest and the reason
        log.count(line =>
          line.contains(s"currentContestId=${f.own.getId} targetContestId=${f.other.getId} ") && line.contains(
            s"resource=\"round:${round.getId}\"") &&
            line.contains("targetContestMembershipState=missing") && line.endsWith("reason=not_member")) === 1
      }
    }

    "list every contest of the account, the current one first, in each language" in {
      testDbApp { implicit app =>
        val f = fixture()
        val round = f.round
        val third = newContest()
        val user = memberOf(Unique.email("ann"), f.own.getId -> "jury", third.getId -> "organizer")

        def page(lang: String) =
          contentAsString(get(gallery(round), user, f.own.id, "Accept-Language" -> lang))

        page("en") must beMatching(
          s"""(?s).*<li>Juror in “${Pattern.quote(label(f.own))}”</li>\\s*<li>Organizer in """ +
            s"""“${Pattern.quote(label(third))}”</li>.*""")
        val uk = page("uk")
        uk must contain("Запитана сторінка належить конкурсу, у якому цей обліковий запис не має ролі.")
        uk must contain("Ролі цього облікового запису:")
        uk must contain(s"<li>Член журі у «${label(f.own)}»</li>")
        uk must contain(s"<li>Організатор у «${label(third)}»</li>")
        uk must contain(
          "Якщо вам потрібна ця сторінка, попросіть адміністратора того конкурсу додати до нього цей обліковий запис.")
        val ru = page("ru")
        ru must contain("Запрошенная страница относится к конкурсу, в котором у этой учётной записи нет роли.")
        ru must contain("Роли этой учётной записи:")
        ru must contain(s"<li>Член жюри в «${label(f.own)}»</li>")
        ru must contain(s"<li>Организатор в «${label(third)}»</li>")
        ru must contain(
          "Если вам нужна эта страница, попросите администратора того конкурса добавить в него эту учётную запись.")
        val fr = page("fr")
        fr must contain("La page demandée appartient à un concours dans lequel ce compte n’a aucun rôle.")
        fr must contain("Rôles de ce compte :")
        fr must contain(s"<li>Juré dans « ${label(f.own)} »</li>")
        fr must contain(s"<li>Organisateur dans « ${label(third)} »</li>")
        fr must contain(
          "Si vous avez besoin de cette page, demandez à un administrateur de ce concours d’y ajouter ce compte.")
        Seq(uk, ru, fr).foreach(names(_, f.other) must beFalse)
        ok
      }
    }

    "tell a former member of that contest it was deactivated" in {
      testDbApp { implicit app =>
        val f = fixture()
        val round = f.round
        val user = memberOf(Unique.email("ann"), f.own.getId -> "admin", f.other.getId -> User.NO_ROLE)
        val html = contentAsString(get(gallery(round), user, f.own.id))

        html must contain("The requested page belongs to a contest in which this account has no role.")
        html must contain("Your membership in this contest has been deactivated.")
        html must contain("This account’s roles:")
        html must contain(s"<li>Admin in “${label(f.own)}”</li>")
        names(html, f.other) must beFalse
      }
    }

    "answer a script with the JSON denial, no contest named, logged with the target contest" in {
      testDbApp { implicit app =>
        val f = fixture()
        val admin = memberOf(Unique.email("ann"), f.own.getId -> "admin")

        val (result, log) = LogCapture.ids(accounts = admin.id).lines("security.authz") {
          val result =
            get(s"/contest/${f.other.getId}/files/regions", admin, f.own.id, "X-Requested-With" -> "XMLHttpRequest")
          status(result)
          result
        }

        status(result) === FORBIDDEN
        val json = contentAsJson(result)
        (json \ "error").as[String] === "forbidden"
        (json \ "reference").as[String] must beMatching("[0-9a-f]{8}")
        json.as[JsObject].keys === Set("error", "reference")
        Json.stringify(json) must not(contain("contest"))
        log.count(line =>
          line.contains(s"targetContestId=${f.other.getId} resource=\"contest:${f.other.getId}\"") && line.endsWith(
            "reason=not_member")) === 1
      }
    }
  }

  "a page of another of the account's contests" should {
    "open in that contest when the account's role there lets it in: no denial" in {
      testDbApp { implicit app =>
        val f = fixture()
        val round = f.round
        val user = memberOf(Unique.email("ann"), f.own.getId -> "admin", f.other.getId -> "admin")
        val result = get(gallery(round), user, f.own.id)

        status(result) === OK
        session(result).get(Secured.CurrentContestId) must beSome(f.other.getId.toString)
        // a script's request is let in too, without switching the session's contest
        status(get(s"/contest/${f.other.getId}/files/regions", user, f.own.id,
          "X-Requested-With" -> "XMLHttpRequest")) === OK
      }
    }

    "give the account's role in that contest, not in the session's current one" in {
      testDbApp { implicit app =>
        val f = fixture()
        val user = memberOf(Unique.email("ann"), f.own.getId -> "admin", f.other.getId -> "jury")
        val result = get(s"/admin/rounds?contestId=${f.other.getId}", user, f.own.id)
        val html = contentAsString(result)

        status(result) === FORBIDDEN
        html must contain("This page is for: Admin, Root.")
        html must contain(s"Your role in ${label(f.other)}: Juror.")
        html must contain("If you need access, ask your contest admin.")
        html must not(contain(s"Your role in ${label(f.own)}"))
        html must not(contain("belongs to a contest in which this account has no role"))
      }
    }
  }

  "root" should {
    "open a round of any contest" in {
      testDbApp { implicit app =>
        val f = fixture()
        val round = f.round
        val root = TestData.createAccount(User("Root", Unique.email("root"), None, Set(User.ROOT_ROLE), Some("hash")))
        status(get(gallery(round), root, None)) === OK
      }
    }

    "keep what a refused vote needs: no list of contests" in {
      testDbApp { implicit app =>
        val f = fixture()
        val round = f.round
        val root = Secured.inCurrentContest(
          TestData.createAccount(User("Root", Unique.email("root"), None, Set(User.ROOT_ROLE), Some("hash"))), None)
        val controller = new SecuredController(app.injector.instanceOf[ControllerComponents]) {}
        val result = controller.onUnAuthorized(root, FakeRequest(GET, gallery(round)),
          Secured.Denial.round(round, User.VoterRoles))
        val html = contentAsString(Future.successful(result))

        html must contain("This page is for: Juror.")
        html must not(contain("belongs to a contest in which this account has no role"))
        html must not(contain("This account’s roles"))
      }
    }
  }

  "an account without an active role anywhere" should {
    "say it has no role in any contest" in {
      testDbApp { implicit app =>
        val f = fixture()
        val round = f.round
        val user = Secured.inCurrentContest(memberOf(Unique.email("ann"), f.own.getId -> User.NO_ROLE), None)
        val controller = new SecuredController(app.injector.instanceOf[ControllerComponents]) {}
        val result = controller.onUnAuthorized(user, FakeRequest(GET, gallery(round)),
          Secured.Denial.round(round, Secured.ViewerRoles))
        val html = contentAsString(Future.successful(result))

        html must contain("The requested page belongs to a contest in which this account has no role.")
        html must contain("This account has no role in any contest.")
        names(html, f.own) must beFalse
        names(html, f.other) must beFalse
      }
    }
  }

  "the denial page's roles" should {
    "fall back to the generic page, logged, if the contests can't be loaded: never a server error" in {
      testDbApp { implicit app =>
        val f = fixture()
        val round = f.round
        val user = Secured.inCurrentContest(memberOf(Unique.email("ann"), f.own.getId -> "admin"), None)
        var loads = 0
        val controller = new SecuredController(app.injector.instanceOf[ControllerComponents]) {
          override protected def deniedContests(ids: Seq[Long]) = {
            loads += 1
            throw new IllegalStateException("database down")
          }
        }

        val (result, log) =
          LogCapture.ids(accounts = user.id).lines("security.authz")(
            controller.onUnAuthorized(user, FakeRequest(GET, gallery(round)),
              Secured.Denial.round(round, Secured.ViewerRoles)))
        val html = contentAsString(Future.successful(result))

        result.header.status === FORBIDDEN
        loads === 1
        html must contain("This account does not have permission to open the requested page.")
        html must contain("This page is for: Admin, Juror, Organizer, Root.")
        html must not(contain("database down"))
        html must not(contain("This account’s roles"))
        val reference = "Reference: ([0-9a-f]{8})".r.findFirstMatchIn(html).map(_.group(1)).get
        log.count(line =>
          line.startsWith(s"denial_roles_unavailable ref=$reference ") &&
            line.contains("error=\"java.lang.IllegalStateException\"") && !line.contains("database down")) === 1
      }
    }

    "leave out the suggested destination, logged, if it can't be found: never a server error" in {
      testDbApp { implicit app =>
        val f = fixture()
        val round = f.round
        val user = Secured.inCurrentContest(memberOf(Unique.email("ann"), f.own.getId -> "admin"), None)
        val controller = new SecuredController(app.injector.instanceOf[ControllerComponents]) {
          override protected def suggestedAccess(user: User)(implicit request: RequestHeader) =
            throw new IllegalStateException("database down")
        }

        val (result, log) =
          LogCapture.ids(accounts = user.id).lines("security.authz")(
            controller.onUnAuthorized(user, FakeRequest(GET, gallery(round)),
              Secured.Denial.round(round, Secured.ViewerRoles)))
        val html = contentAsString(Future.successful(result))

        result.header.status === FORBIDDEN
        // the rest of the page as before: the reason, the account's roles, signing out
        html must contain("The requested page belongs to a contest in which this account has no role.")
        html must contain(s"<li>Admin in “${label(f.own)}”</li>")
        html must contain("Sign out and sign in with another account")
        html must not(contain(routes.GalleryController.contestFiles(f.own.getId).url))
        html must not(contain("database down"))
        val reference = "Reference: ([0-9a-f]{8})".r.findFirstMatchIn(html).map(_.group(1)).get
        log.count(line =>
          line.startsWith(s"denial_suggestion_unavailable ref=$reference ") &&
            line.contains("error=\"java.lang.IllegalStateException\"") && !line.contains("database down")) === 1
      }
    }

    "not be loaded for a stopped round's page, which names no roles" in {
      testDbApp { implicit app =>
        val f = fixture()
        val round = f.round
        val user = Secured.inCurrentContest(memberOf(Unique.email("ann"), f.own.getId -> "admin"), None)
        var loads = 0
        val controller = new SecuredController(app.injector.instanceOf[ControllerComponents]) {
          override protected def deniedContests(ids: Seq[Long]) = { loads += 1; Nil }
        }

        val result = controller.onUnAuthorized(user, FakeRequest(GET, gallery(round)),
          Secured.Denial.round(round, User.VoterRoles).copy(reason = Some("round_stopped")))

        result.header.status === FORBIDDEN
        contentAsString(Future.successful(result)) must contain("This round is stopped")
        loads === 0
      }
    }
  }
}
