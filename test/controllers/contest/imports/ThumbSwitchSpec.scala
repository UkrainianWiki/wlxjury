package controllers
package contest.imports

import db.scalikejdbc._
import org.jsoup.Jsoup
import play.api.Application
import play.api.i18n.{Lang, MessagesApi}
import play.api.libs.json.Json
import play.api.mvc.{Flash, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import services.LocalImageCacheService.SwitchCost
import services.jobs.{JobJdbc, JobStatus, Progress}
import services.{ThumbSwitchHandler, ThumbSwitchState}
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.{AuthzCast, RoundPhaseFixtures, ScopedAppDbSpec, TestData, Unique}
import ua.org.wikimedia.wlx.jury.{ContestJury, ThumbSizes}

import scala.concurrent.Future

/** "Switch to standard sizes" on a contest's files page (the own-gallery plan §3.5, Q8): its cost, by the plural forms
  * of its counts, and button on a page of its own, its job queued by the contest's admins only (root and a series
  * admin among them), the contest switched once it has run (jobs run inline here), a switch that failed or was
  * cancelled shown with its Retry; refused, switching nothing, to another contest's admin, an organizer, a juror, an
  * inactive membership and the signed out, and without the CSRF token. The job itself:
  * `services.ThumbSwitchHandlerSpec`.
  */
class ThumbSwitchSpec extends ScopedAppDbSpec with RoundPhaseFixtures {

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

  /** The files page, read with the flash of `after` (its redirect followed). */
  private def filesPage(app: Application, viewer: User, contestId: Long, after: Option[Future[Result]] = None) = {
    val r = request(GET, s"/contest/$contestId/images", Some(viewer), contestId)
    Jsoup.parse(contentAsString(route(app, after.fold(r)(a => r.withFlash(flash(a).data.toSeq: _*))).get))
  }

  /** The contest's scheme as stored: its cached one dropped first. */
  private def sizes(contestId: Long) = {
    ContestThumbSizes.invalidate(contestId)
    ContestJuryJdbc.thumbSizes(contestId)
  }

  /** The refusal said in the cache section of the files page that `refused` redirects to. */
  private def refusedNotice(app: Application, viewer: User, contestId: Long, refused: Future[Result]) =
    filesPage(app, viewer, contestId, after = Some(refused)).select(
      "#image-cache-section [role=alert]#thumb-switch-refused")
      .text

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
        val startedStatus = status(started) // the switch done (inline) before the page is read
        val files = filesPage(app, f.admin, id)
        (startedStatus === SEE_OTHER) and
          (redirectLocation(started) must beSome(s"/contest/$id/images#image-cache")) and
          (sizes(id) === ThumbSizes.Standard) and (switchJob(id) must beNone) and
          (files.select("#thumb-sizes-standard").size === 1) and (files.select("#thumb-switch-link").size === 0) and
          // a contest already standard: its page back at the section, a start refused saying so
          (redirectLocation(page(app, Some(f.admin), id)) must beSome(s"/contest/$id/images#image-cache")) and
          (refusedNotice(app, f.admin, id, start(app, Some(f.admin), id)) ===
            app.injector.instanceOf[MessagesApi].apply("thumbs.switch.already")(Lang("en")))
      }
    }

    "switch the contest when root or a series admin of it starts it" in {
      testDbApp { app =>
        val byRoot = phaseContest(files = 0, smallFiles = 0, jurors = 0, organizer = false, adminJuror = false)
        val bySeries = phaseContest(files = 0, smallFiles = 0, jurors = 0, organizer = false, adminJuror = false)
        val grantee = seriesAdmin(bySeries)
        val started = Seq(start(app, Some(byRoot.root), byRoot.id), start(app, Some(grantee), bySeries.id))
        (started.map(status(_)) === Seq(SEE_OTHER, SEE_OTHER)) and
          (started.map(flash(_).get(ImageController.ThumbsRefusedFlash)) === Seq(None, None)) and
          (Seq(byRoot.id, bySeries.id).map(sizes) === Seq(ThumbSizes.Standard, ThumbSizes.Standard))
      }
    }

    "show the contest's last switch that failed, with its Retry, or was cancelled, beside the way to a new one; a running one first" in {
      testDbApp { app =>
        val failed = fixture()
        val cancelled = fixture()
        def ended(f: Fixture, st: String) = PoolTxRunner.localTx { implicit s =>
          val id = JobJdbc.insert(ThumbSwitchHandler.newJob(f.contest.getId, f.admin.getId), owner = None)
          JobJdbc.update(id, st, Json.toJsObject(ThumbSwitchState()), Progress(), None)
          id
        }
        val (failedId, cancelledId) = (ended(failed, JobStatus.Failed), ended(cancelled, JobStatus.Cancelled))
        // an older failed switch retried after a newer one was cancelled: the running one shown, by its key
        val retried = fixture()
        val older = ended(retried, JobStatus.Failed)
        ended(retried, JobStatus.Cancelled)
        PoolTxRunner.localTx(implicit s =>
          JobJdbc.update(older, JobStatus.Running, Json.toJsObject(ThumbSwitchState()), Progress(), None))
        val running = filesPage(app, retried.admin, retried.contest.getId)
        val pages = Seq(failed, cancelled).map(f => filesPage(app, f.admin, f.contest.getId))
        // (shown, hidden by the attribute) Retry forms: the failed switch's shown, the cancelled one's hidden
        val retry = pages.map(p =>
          (p.select("#thumb-switch-ended form.job-retry:not([hidden])").size,
            p.select("#thumb-switch-ended form.job-retry[hidden]").size))
        (pages.map(_.select("#thumb-switch-ended .job-status").attr("data-src")) ===
          Seq(s"/admin/jobs/$failedId", s"/admin/jobs/$cancelledId")) and
          (retry === Seq((1, 0), (0, 1))) and
          (pages.map(_.select("#thumb-switch-link").size) === Seq(1, 1)) and
          (pages.map(_.select("#thumb-switch-job").size) === Seq(0, 0)) and
          (running.select("#thumb-switch-job .job-status").attr("data-src") === s"/admin/jobs/$older") and
          (running.select("#thumb-switch-ended, #thumb-switch-link").size === 0)
      }
    }

    "tell its cost by the plural forms of its counts, and no time when nothing is downloaded" in {
      testDbApp { app =>
        val f = fixture()
        val api = app.injector.instanceOf[MessagesApi]
        val request = FakeRequest(GET, url(f.contest.getId)).withCSRFToken
        def cost(lang: String, c: SwitchCost) = Jsoup.parse(views.html.thumbSwitch(f.admin, f.contest, Some(c), 10)(
          Flash(), api.preferred(Seq(Lang(lang))), request).body)
          .select("#thumb-switch-cost").text()
        val ru = cost("ru", SwitchCost(files = 21, downloads = 0, bytes = 5000000L))
        val en = cost("en", SwitchCost(files = 2, downloads = 1, bytes = 5000000L))
        val many = cost("en", SwitchCost(files = 700, downloads = 601, bytes = 5000000L))
        (ru must contain("21 файлу")) and (ru must contain("ничего не скачивается")) and (ru must not(
          contain("мин"))) and
          (en must contain("1 file is downloaded")) and (en must contain("about 1 min at 10 a second")) and
          // 601 downloads at 10 a second: 61 s, told as about 2 min
          (many must contain("601 are downloaded")) and (many must contain("about 2 min"))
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
