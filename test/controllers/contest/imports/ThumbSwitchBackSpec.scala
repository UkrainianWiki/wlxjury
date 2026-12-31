package controllers
package contest.imports

import db.scalikejdbc._
import org.jsoup.Jsoup
import play.api.Application
import play.api.i18n.{Lang, MessagesApi}
import play.api.libs.json.Json
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import services.jobs.{JobJdbc, JobStatus, Progress}
import services.{ThumbSwitchHandler, ThumbSwitchState}
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.{AuthzCast, RoundPhaseFixtures, ScopedAppDbSpec, TestData, Unique}
import ua.org.wikimedia.wlx.jury.{ContestJury, ThumbSizes}

import scala.concurrent.Future

/** "Switch back to legacy sizes" on a standard contest's files page (the own-gallery plan §3.5): no job, the contest
  * flipped back by its admins only (root and a series admin among them), and switched forward again after; refused,
  * changing nothing, while a switch runs, to another contest's admin, an organizer, a juror, an inactive membership
  * and the signed out, and without the CSRF token. Its pages after it:
  * `controllers.gallery.image.ThumbSwitchBackPagesSpec`.
  */
class ThumbSwitchBackSpec extends ScopedAppDbSpec with RoundPhaseFixtures {

  private case class Fixture(contest: ContestJury, admin: User, organizer: User, juror: User, adminB: User,
      inactive: User)

  /** A standard contest with the cast of an authorization spec. */
  private def fixture(): Fixture = {
    val contest = TestData.insertContest("Wiki Loves Earth", 2026, s"Ukraine ${Unique.tag()}")
    val other = TestData.insertContest("Wiki Loves Earth", 2026, s"Nepal ${Unique.tag()}")
    // the inactive member: an admin of the other contest whose membership in this one has no role
    val cast = AuthzCast(contest.getId, other.getId, inactive = AuthzCast.Inactive.NoRoleHere(User.ADMIN_ROLE),
      root = false, tag = Unique.tag()).create()
    standard(contest.getId)
    Fixture(contest, cast.admin.get, cast.organizer, cast.juror, cast.otherAdmin, cast.inactive.get)
  }

  private def standard(contestId: Long): Unit = {
    PoolTxRunner.localTx(implicit s => ContestJuryJdbc.setThumbSizes(contestId, ThumbSizes.Standard))
    ContestThumbSizes.invalidate(contestId)
  }

  private def backUrl(contestId: Long) = s"/contest/$contestId/images/thumb-switch-back"

  private def request(method: String, path: String, viewer: Option[User], contestId: Long) = {
    val r = FakeRequest(method, path)
    viewer.fold(r)(v => r.withSession(Secured.UserName -> v.email, Secured.CurrentContestId -> contestId.toString))
  }

  private def back(app: Application, viewer: Option[User], contestId: Long): Future[Result] =
    route(app, request(POST, backUrl(contestId), viewer, contestId).withCSRFToken).get

  private def start(app: Application, viewer: Option[User], contestId: Long): Future[Result] =
    route(app, request(POST, s"/contest/$contestId/images/thumb-switch", viewer, contestId).withCSRFToken).get

  /** The files page, read with the flash of `after` (its redirect followed). */
  private def filesPage(app: Application, viewer: User, contestId: Long, after: Option[Future[Result]] = None) = {
    val r = request(GET, s"/contest/$contestId/images", Some(viewer), contestId)
    Jsoup.parse(contentAsString(route(app, after.fold(r)(a => r.withFlash(flash(a).data.toSeq: _*))).get))
  }

  private def message(app: Application, key: String) = app.injector.instanceOf[MessagesApi].apply(key)(Lang("en"))

  /** The refusal said in the cache section of the files page that `refused` redirects to. */
  private def refusedNotice(app: Application, viewer: User, contestId: Long, refused: Future[Result]) =
    filesPage(app, viewer, contestId, after = Some(refused)).select(
      "#image-cache-section [role=alert]#thumb-switch-refused")
      .text

  /** The contest's scheme as stored: its cached one dropped first. */
  private def sizes(contestId: Long) = {
    ContestThumbSizes.invalidate(contestId)
    ContestJuryJdbc.thumbSizes(contestId)
  }

  "a standard contest's switch back to legacy sizes" should {

    "be offered on its files page, switch it back for its admin, then offer the switch again, which works" in {
      testDbApp { app =>
        val f = fixture()
        val id = f.contest.getId
        val offered = filesPage(app, f.admin, id).select("form#thumb-legacy-form")
        val done = back(app, Some(f.admin), id)
        val doneStatus = status(done) // switched back before the page is read
        // the redirect followed: the notice said in the cache section
        val after = filesPage(app, f.admin, id, after = Some(done))
        val notice = after.select("#image-cache-section [role=status]#thumb-legacy-done")
        val reread = filesPage(app, f.admin, id)
        val again = refusedNotice(app, f.admin, id, back(app, Some(f.admin), id))
        val legacy = sizes(id)
        val forward = status(start(app, Some(f.admin), id))
        (offered.attr("action") === backUrl(id)) and (offered.attr("method") === "post") and
          (doneStatus === SEE_OTHER) and (redirectLocation(done) must beSome(s"/contest/$id/images#image-cache")) and
          (notice.text === message(app, "thumbs.legacy.done")) and
          (reread.select("#thumb-legacy-done").size === 0) and (legacy === ThumbSizes.Legacy) and
          (after.select("#thumb-switch-link").size === 1) and (after.select("#thumb-legacy-form").size === 0) and
          // a contest already legacy: refused, saying so
          (again === message(app, "thumbs.legacy.already")) and
          (forward === SEE_OTHER) and (sizes(id) === ThumbSizes.Standard)
      }
    }

    "switch it back for root and for a series admin of the contest" in {
      testDbApp { app =>
        val byRoot = phaseContest(files = 0, smallFiles = 0, jurors = 0, organizer = false, adminJuror = false)
        val bySeries = phaseContest(files = 0, smallFiles = 0, jurors = 0, organizer = false, adminJuror = false)
        val grantee = seriesAdmin(bySeries)
        Seq(byRoot.id, bySeries.id).foreach(standard)
        val done = Seq(back(app, Some(byRoot.root), byRoot.id), back(app, Some(grantee), bySeries.id))
        (done.map(status(_)) === Seq(SEE_OTHER, SEE_OTHER)) and
          (done.map(flash(_).get(ImageController.ThumbsRefusedFlash)) === Seq(None, None)) and
          (Seq(byRoot.id, bySeries.id).map(sizes) === Seq(ThumbSizes.Legacy, ThumbSizes.Legacy))
      }
    }

    "be refused, changing nothing, while a switch is queued or running, and not offered then" in {
      testDbApp { app =>
        val (running, queued) = (fixture(), fixture())
        PoolTxRunner.localTx { implicit s =>
          val job = JobJdbc.insert(ThumbSwitchHandler.newJob(running.contest.getId, running.admin.getId), owner = None)
          JobJdbc.update(job, JobStatus.Running, Json.toJsObject(ThumbSwitchState()), Progress(), None)
          // queued, as inserted
          JobJdbc.insert(ThumbSwitchHandler.newJob(queued.contest.getId, queued.admin.getId), owner = None)
        }
        val refused = Seq(running, queued).map(f => back(app, Some(f.admin), f.contest.getId))
        (refused.map(status(_)) === Seq(SEE_OTHER, SEE_OTHER)) and
          (Seq(running, queued).zip(refused).map { case (f, r) => refusedNotice(app, f.admin, f.contest.getId, r) } ===
            Seq.fill(2)(message(app, "thumbs.switch.running"))) and
          (Seq(running, queued).map(f => sizes(f.contest.getId)) === Seq(ThumbSizes.Standard, ThumbSizes.Standard)) and
          (Seq(running, queued).map(f => filesPage(app, f.admin, f.contest.getId).select("#thumb-legacy-form").size) ===
            Seq(0, 0))
      }
    }

    "be refused, changing nothing, to another contest's admin, an organizer, a juror, an inactive membership and the signed out" in {
      testDbApp { app =>
        val f = fixture()
        val id = f.contest.getId
        val others = Seq(f.adminB, f.organizer, f.juror, f.inactive)
        val refused = others.map(u => status(back(app, Some(u), id)))
        val signedOut = back(app, None, id)
        (refused === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut).exists(_.startsWith("/auth")) must beTrue) and
          (sizes(id) === ThumbSizes.Standard)
      }
    }

    "need the CSRF token" in {
      withCsrfApp { app =>
        val f = fixture()
        val id = f.contest.getId
        val csrf = token(app)
        def send(extra: (String, String)*) = route(app,
          FakeRequest(POST, backUrl(id))
            .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> f.admin.email, Secured.CurrentContestId -> id.toString,
              "csrfToken" -> csrf)
            .withFormUrlEncodedBody(extra: _*))
          .get
        val missing = status(send())
        val forged = status(send("csrfToken" -> "forged"))
        (missing === FORBIDDEN) and (forged === FORBIDDEN) and (sizes(id) === ThumbSizes.Standard) and
          (status(send("csrfToken" -> csrf)) === SEE_OTHER) and (sizes(id) === ThumbSizes.Legacy)
      }
    }
  }
}
