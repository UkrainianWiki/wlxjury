package controllers
package jobs

import db.scalikejdbc._
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.imports.{CommonsSource, FakeCommonsSource, FakeFile, FirstUploadBackfillHandler}
import services.jobs.{JobJdbc, JobStatus}
import testkit.CleanTablesEachExample
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.SharedWikimedia.Fakes
import testkit.{AppDbSpec, AuthzCast, Unique}
import testkit.{SerialGroup, TestData}
import ua.org.wikimedia.wlx.jury.Image

import java.time.Instant
import scala.concurrent.Future

/** Root's "Check first uploads" (`first_upload_backfill`): started by root only, with the CSRF token;
  * refused to another contest's admin, a contest's admin, organizer and juror, an inactive membership
  * and the signed out. Its job (no contest) is root's: its status, Retry and Cancel are refused to the
  * others as a missing job, and its card and button are on root's rounds page only.
  */
class FirstUploadBackfillAuthorizationSpec extends AppDbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "queues the first-upload backfill, whose one global dedupe key another spec's job would hold"

  override protected def cleanTablesReason: String =
    "the first uploads' backfill is one root-wide job with no contest, the rounds page shows its latest run, " +
      "and the examples count every job of its kind"

  /** The example's contests, file and cast: the ids the database assigns, a unique page id and the cast's tag. */
  private final case class World(cast: AuthzCast, pageId: Long) {
    def contestId: Long = cast.contest
    def email(name: String): String = cast.email(name)
  }

  /** The first contest's admin, organizer and juror; the second contest's admin and a juror of the second with a
    * "no" membership of the first; root. The file's page id is picked before the app, whose fake Commons answers it.
    */
  private def setUp(pageId: Long): World = {
    val Seq(contest, other) = newContests(2)
    TestData.insertImages(Seq(Image(pageId, "File:One.jpg", None, None, 640, 480)))
    val cast = AuthzCast(contest.getId, other = other.getId, inactive = AuthzCast.Inactive.NoRoleHere(User.JURY_ROLE),
      tag = Unique.tag())
    cast.create()
    World(cast, pageId)
  }

  /** Commons answers the file; with `failFirst`, not in its first batch (the job's first run fails). */
  private def commons(pageId: Long, failFirst: Boolean = false) = {
    val fake = new FakeCommonsSource(Seq(FakeFile(Image(pageId, "File:One.jpg", None, None, 640, 480),
      firstUpload = Some(
        CommonsSource.FirstUpload(Some(Instant.parse("2020-05-01T12:00:00Z")), Some("Uploader"))))))
    if (failFirst) fake.failFirstUploadBatches = Set(1)
    fake
  }

  private def jobs(): Seq[(Long, String)] =
    sql"SELECT id, status FROM job WHERE kind = ${FirstUploadBackfillHandler.Kind} ORDER BY id".map(rs =>
      rs.long(1) -> rs.string(2)).list()

  private def signedIn[A](w: World, request: FakeRequest[A], email: Option[String]): FakeRequest[A] =
    email.fold(request)(e =>
      request.withSession(Secured.UserName -> e, Secured.CurrentContestId -> w.contestId.toString))

  private def post(app: Application, w: World, path: String, email: Option[String], body: (String, String)*)
      : Future[Result] =
    route(app, signedIn(w, FakeRequest(POST, path).withFormUrlEncodedBody(body: _*), email).withCSRFToken).get

  private def start(app: Application, w: World, email: Option[String], returnTo: String = "/admin/rounds")
      : Future[Result] =
    post(app, w, "/admin/uploads/backfill", email, "returnTo" -> returnTo)

  "the first upload check" should {

    "be started by root and run, back to a local returnTo only" in {
      val pageId = Unique.pageIds(1).head
      testDbAppFaking(Fakes.commons(commons(pageId))) { app =>
        val w = setUp(pageId)
        val started = start(app, w, Some(w.email("root")))
        val startedStatus = status(started)
        val done = jobs()
        val external = start(app, w, Some(w.email("root")), returnTo = "https://evil.example/x")
        val protocolRelative = start(app, w, Some(w.email("root")), returnTo = "//evil.example/x")
        (startedStatus === SEE_OTHER) and (redirectLocation(started) must beSome("/admin/rounds")) and
          (done.map(_._2) === Seq(JobStatus.Done)) and
          (status(external) === SEE_OTHER) and (redirectLocation(external) must beSome(startWith("/admin/rounds"))) and
          (status(protocolRelative) === SEE_OTHER) and
          (redirectLocation(protocolRelative) must beSome(startWith("/admin/rounds"))) and
          (FirstUploadJdbc.find(Seq(pageId)).keySet === Set(pageId))
      }
    }

    "be refused to another contest's admin, an admin, organizer, juror and inactive member, and the signed out" in {
      val pageId = Unique.pageIds(1).head
      testDbAppFaking(Fakes.commons(commons(pageId))) { app =>
        val w = setUp(pageId)
        val signedOut = start(app, w, None)
        (status(start(app, w, Some(w.email("other-admin")))) === FORBIDDEN) and
          (status(start(app, w, Some(w.email("admin")))) === FORBIDDEN) and
          (status(start(app, w, Some(w.email("organizer")))) === FORBIDDEN) and
          (status(start(app, w, Some(w.email("juror")))) === FORBIDDEN) and
          (status(start(app, w, Some(w.email("inactive")))) === FORBIDDEN) and
          (status(signedOut) === SEE_OTHER) and (redirectLocation(signedOut) must beSome(startWith("/auth"))) and
          (jobs() must beEmpty) and (FirstUploadJdbc.find(Seq(pageId)) must beEmpty)
      }
    }

    "show its job's status, Retry and Cancel to root only" in {
      val pageId = Unique.pageIds(1).head
      testDbAppFaking(Fakes.commons(commons(pageId, failFirst = true))) { app =>
        val w = setUp(pageId)
        status(start(app, w, Some(w.email("root"))))
        val Seq((id, failed)) = jobs()
        def poll(email: String) = route(app,
          signedIn(w,
            FakeRequest(GET, s"/admin/jobs/$id")
              .withHeaders("X-Requested-With" -> "XMLHttpRequest"),
            Some(email)))
          .get
        val others = Seq("admin", "other-admin", "organizer", "juror", "inactive").map(w.email)
        val polls = others.map(e => status(poll(e)))
        val retries =
          others.map(e => status(post(app, w, s"/admin/jobs/$id/retry", Some(e), "returnTo" -> "/admin/rounds")))
        val cancels =
          others.map(e => status(post(app, w, s"/admin/jobs/$id/cancel", Some(e), "returnTo" -> "/admin/rounds")))
        val stillFailed = JobJdbc.findById(id).map(_.status)
        val signedOutPoll = status(
          route(app, FakeRequest(GET, s"/admin/jobs/$id").withHeaders("X-Requested-With" -> "XMLHttpRequest")).get)
        val signedOutRetry = post(app, w, s"/admin/jobs/$id/retry", None, "returnTo" -> "/admin/rounds")
        val rootPoll = status(poll(w.email("root")))
        val rootRetry =
          status(post(app, w, s"/admin/jobs/$id/retry", Some(w.email("root")), "returnTo" -> "/admin/rounds"))
        // the admins pass the actions' admin gate and find no such job; the others fail the gate
        val refused = Seq(NOT_FOUND, NOT_FOUND, FORBIDDEN, FORBIDDEN, FORBIDDEN)
        (failed === JobStatus.Failed) and (polls === others.map(_ => NOT_FOUND)) and
          (retries === refused) and (cancels === refused) and
          (stillFailed must beSome(JobStatus.Failed)) and (signedOutPoll === UNAUTHORIZED) and
          (status(signedOutRetry) === SEE_OTHER) and
          (redirectLocation(signedOutRetry) must beSome(startWith("/auth"))) and
          (rootPoll === OK) and (rootRetry === SEE_OTHER) and
          (JobJdbc.findById(id).map(_.status) must beSome(JobStatus.Done))
      }
    }

    "show the button, its help link and the latest run's card on the rounds page to root only" in {
      val pageId = Unique.pageIds(1).head
      testDbAppFaking(Fakes.commons(commons(pageId))) { app =>
        val w = setUp(pageId)
        def page(email: String) = contentAsString(route(app,
          signedIn(w, FakeRequest(GET, s"/admin/rounds?contestId=${w.contestId}"),
            Some(email)).withCSRFToken)
          .get)
        val before = page(w.email("root"))
        status(start(app, w, Some(w.email("root"))))
        val after = page(w.email("root"))
        val asAdmin = page(w.email("admin"))
        (before must contain("/admin/uploads/backfill")) and
          (before must contain("data-help-topic=\"first-uploads\"")) and
          (before must not(contain("data-first-upload-job"))) and
          (after must contain("data-first-upload-job")) and (after must contain("first-upload-coverage")) and
          (asAdmin must contain("id=\"add-round\"")) and
          (asAdmin must not(contain("/admin/uploads/backfill"))) and
          (asAdmin must not(contain("data-first-upload-job"))) and
          (asAdmin must not(contain("data-help-topic=\"first-uploads\"")))
      }
    }

    "need the CSRF token" in {
      withCsrfApp { app =>
        newContest()
        val root = Unique.email("root")
        TestData.createAccount(User(root, root, None, Set(User.ROOT_ROLE), Some("hash")))
        val csrf = token(app)
        def send(body: (String, String)*) = route(app,
          FakeRequest(POST, "/admin/uploads/backfill")
            .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> root, "csrfToken" -> csrf)
            .withFormUrlEncodedBody(body: _*))
          .get
        (status(send()) === FORBIDDEN) and (status(send("csrfToken" -> "forged")) === FORBIDDEN) and
          (jobs() must beEmpty) and
          (status(send("csrfToken" -> csrf)) === SEE_OTHER) and (jobs().size === 1)
      }
    }
  }
}
