package controllers
package contest.imports

import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, ThumbSizes}
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import services.ThumbSwitchHandler
import services.jobs.JobJdbc
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.{AuthzCast, ScopedAppDbSpec, TestData, Unique}

import scala.concurrent.Future

/** "Switch to standard sizes" on a contest's files page (the own-gallery plan §3.5, Q8): its cost and button on a
  * page of its own, its job queued by the contest's admins only, the contest switched once it has run (jobs run
  * inline here); refused, switching nothing, to another contest's admin, an organizer, a juror, an inactive
  * membership and the signed out, and without the CSRF token. The job itself: `services.ThumbSwitchHandlerSpec`.
  */
class ThumbSwitchSpec extends ScopedAppDbSpec {

  private case class Fixture(contest: ContestJury, admin: User, organizer: User, juror: User, adminB: User,
      inactive: User)

  private def fixture(): Fixture = {
    val contest = TestData.insertContest("Wiki Loves Earth", 2026, s"Ukraine ${Unique.tag()}")
    val other = TestData.insertContest("Wiki Loves Earth", 2026, s"Nepal ${Unique.tag()}")
    // the inactive member: an admin of the other contest whose membership in this one has no role
    val cast = AuthzCast(contest.getId, other.getId, inactive = AuthzCast.Inactive.NoRoleHere(User.ADMIN_ROLE),
      root = false, tag = Unique.tag()).create()
    Fixture(contest, cast.admin.get, cast.organizer, cast.juror, cast.otherAdmin, cast.inactive.get)
  }

  private def url(contestId: Long) = s"/contest/$contestId/images/thumb-switch"

  private def request(method: String, path: String, viewer: Option[User], contestId: Long) = {
    val r = FakeRequest(method, path)
    viewer.fold(r)(v => r.withSession(Secured.UserName -> v.email, Secured.CurrentContestId -> contestId.toString))
  }

  private def page(app: Application, viewer: Option[User], contestId: Long): Future[Result] =
    route(app, request(GET, url(contestId), viewer, contestId)).get

  private def start(app: Application, viewer: Option[User], contestId: Long): Future[Result] =
    route(app, request(POST, url(contestId), viewer, contestId).withCSRFToken).get

  private def filesPage(app: Application, viewer: User, contestId: Long) =
    Jsoup.parse(contentAsString(route(app, request(GET, s"/contest/$contestId/images", Some(viewer), contestId)).get))

  /** The contest's scheme as stored: its cached one dropped first. */
  private def sizes(contestId: Long) = {
    ContestThumbSizes.invalidate(contestId)
    ContestJuryJdbc.thumbSizes(contestId)
  }

  private def switchJob(contestId: Long) = JobJdbc.activeByDedupeKey(ThumbSwitchHandler.dedupeKey(contestId))

  "a contest's switch to standard sizes" should {

    "be offered on the files page of a legacy contest, its page telling the cost with its form" in {
      testDbApp { app =>
        val f = fixture()
        val id = f.contest.getId
        val files = filesPage(app, f.admin, id)
        val shown = page(app, Some(f.admin), id)
        val doc = Jsoup.parse(contentAsString(shown))
        (files.select("#thumb-switch-link").attr("href") === url(id)) and
          (files.select("#thumb-sizes-standard").size === 0) and (status(shown) === OK) and
          (doc.select("form#thumb-switch-form").attr("action") === url(id)) and
          (doc.select("form#thumb-switch-form").attr("method") === "post") and
          // no files: nothing to fill, or the cache still read after the start
          (doc.select("#thumb-switch-nothing, #thumb-switch-counting").size === 1) and
          (sizes(id) === ThumbSizes.Legacy)
      }
    }

    "switch the contest when its admin starts it, back at the cache section, which then says so" in {
      testDbApp { app =>
        val f = fixture()
        val id = f.contest.getId
        val started = start(app, Some(f.admin), id)
        val files = filesPage(app, f.admin, id)
        (status(started) === SEE_OTHER) and
          (redirectLocation(started) must beSome(s"/contest/$id/images#image-cache")) and
          (sizes(id) === ThumbSizes.Standard) and (switchJob(id) must beNone) and
          (files.select("#thumb-sizes-standard").size === 1) and (files.select("#thumb-switch-link").size === 0) and
          // a contest already standard: its page back at the section, a start refused saying so
          (redirectLocation(page(app, Some(f.admin), id)) must beSome(s"/contest/$id/images#image-cache")) and
          (flash(start(app, Some(f.admin), id)).get("error") must beSome)
      }
    }

    "be refused, switching nothing, to another contest's admin, an organizer, a juror, an inactive membership and the signed out" in {
      testDbApp { app =>
        val f = fixture()
        val id = f.contest.getId
        val others = Seq(f.adminB, f.organizer, f.juror, f.inactive)
        val pages = others.map(u => status(page(app, Some(u), id)))
        val starts = others.map(u => status(start(app, Some(u), id)))
        val signedOut = Seq(page(app, None, id), start(app, None, id))
        (pages === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and
          (starts === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and
          (signedOut.map(status(_)) === Seq(SEE_OTHER, SEE_OTHER)) and
          (signedOut.flatMap(redirectLocation(_)).count(_.startsWith("/auth")) === 2) and
          (sizes(id) === ThumbSizes.Legacy) and (switchJob(id) must beNone)
      }
    }

    "need the CSRF token" in {
      withCsrfApp { app =>
        val f = fixture()
        val id = f.contest.getId
        val csrf = token(app)
        def send(extra: (String, String)*) = route(app,
          FakeRequest(POST, url(id))
            .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> f.admin.email, Secured.CurrentContestId -> id.toString,
              "csrfToken" -> csrf)
            .withFormUrlEncodedBody(extra: _*))
          .get
        val missing = status(send())
        val forged = status(send("csrfToken" -> "forged"))
        (missing === FORBIDDEN) and (forged === FORBIDDEN) and (sizes(id) === ThumbSizes.Legacy) and
          (status(send("csrfToken" -> csrf)) === SEE_OTHER) and (sizes(id) === ThumbSizes.Standard)
      }
    }
  }
}
