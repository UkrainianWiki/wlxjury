package controllers

import controllers.CsrfTestApp.{token, withCsrfApp}
import db.scalikejdbc._
import org.intracer.wmua.Image
import play.api.Application
import play.api.inject.bind
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.imports.{CommonsSource, FakeCommonsSource, FakeFile, FirstUploadBackfillHandler}
import services.jobs.{JobJdbc, JobStatus}

import scala.concurrent.Future

/** Root's "Check first uploads" (`first_upload_backfill`): started by root only, with the CSRF token;
  * refused to another contest's admin, a contest's admin, organizer and juror, an inactive membership
  * and the signed out. Its job (no contest) is root's: its status, Retry and Cancel are refused to the
  * others as a missing job, and its card and button are on root's rounds page only.
  */
class FirstUploadBackfillAuthorizationSpec extends PlaySpecification with PlayTestDb {
  sequential

  private val contestId = 10L

  private def member(email: String, role: String, contest: Long = contestId): User =
    User.create(User(email, email, None, Set(role), Some("hash"), Some(contest)))

  private def setUp(): Unit = {
    createContests(contestId, 11L)
    imageDao.batchInsert(Seq(Image(1L, "File:One.jpg", None, None, 640, 480)))
    member("admin@example.com", "admin")
    member("organizer@example.com", "organizer")
    member("juror@example.com", "jury")
    member("other-admin@example.com", "admin", contest = 11L)
    val inactive = member("inactive@example.com", "jury", contest = 11L)
    UserContestJdbc.createMembership(inactive.getId, contestId, User.NO_ROLE)
    User.create(User("root@example.com", "root@example.com", None, Set(User.ROOT_ROLE), Some("hash")))
  }

  /** Commons answers file 1; with `failFirst`, not in its first batch (the job's first run fails). */
  private def commons(failFirst: Boolean = false) = {
    val fake = new FakeCommonsSource(Seq(FakeFile(Image(1L, "File:One.jpg", None, None, 640, 480),
      firstUpload = Some(CommonsSource.FirstUpload(Some(java.time.Instant.parse("2020-05-01T12:00:00Z")), Some("Uploader"))))))
    if (failFirst) fake.failFirstUploadBatches = Set(1)
    fake
  }

  private def jobs(): Seq[(Long, String)] = DB.readOnly { implicit s =>
    sql"SELECT id, status FROM job WHERE kind = ${FirstUploadBackfillHandler.Kind} ORDER BY id".map(rs => rs.long(1) -> rs.string(2)).list()
  }

  private def signedIn[A](request: FakeRequest[A], email: Option[String]): FakeRequest[A] =
    email.fold(request)(e => request.withSession(Secured.UserName -> e, Secured.CurrentContestId -> contestId.toString))

  private def post(app: Application, path: String, email: Option[String], body: (String, String)*): Future[Result] =
    route(app, signedIn(FakeRequest(POST, path).withFormUrlEncodedBody(body: _*), email).withCSRFToken).get

  private def start(app: Application, email: Option[String], returnTo: String = "/admin/rounds"): Future[Result] =
    post(app, "/admin/uploads/backfill", email, "returnTo" -> returnTo)

  "the first upload check" should {

    "be started by root and run, back to a local returnTo only" in {
      testDbAppWith(bind[CommonsSource].toInstance(commons())) { app =>
        setUp()
        val started = start(app, Some("root@example.com"))
        val startedStatus = status(started)
        val done = jobs()
        val external = start(app, Some("root@example.com"), returnTo = "https://evil.example/x")
        val protocolRelative = start(app, Some("root@example.com"), returnTo = "//evil.example/x")
        (startedStatus === SEE_OTHER) and (redirectLocation(started) must beSome("/admin/rounds")) and
          (done.map(_._2) === Seq(JobStatus.Done)) and
          (status(external) === SEE_OTHER) and (redirectLocation(external) must beSome(startWith("/admin/rounds"))) and
          (status(protocolRelative) === SEE_OTHER) and (redirectLocation(protocolRelative) must beSome(startWith("/admin/rounds"))) and
          (FirstUploadJdbc.find(Seq(1L)).keySet === Set(1L))
      }
    }

    "be refused to another contest's admin, an admin, organizer, juror and inactive member, and the signed out" in {
      testDbAppWith(bind[CommonsSource].toInstance(commons())) { app =>
        setUp()
        val signedOut = start(app, None)
        (status(start(app, Some("other-admin@example.com"))) === FORBIDDEN) and
          (status(start(app, Some("admin@example.com"))) === FORBIDDEN) and
          (status(start(app, Some("organizer@example.com"))) === FORBIDDEN) and
          (status(start(app, Some("juror@example.com"))) === FORBIDDEN) and
          (status(start(app, Some("inactive@example.com"))) === FORBIDDEN) and
          (status(signedOut) === SEE_OTHER) and (redirectLocation(signedOut) must beSome(startWith("/auth"))) and
          (jobs() must beEmpty) and (FirstUploadJdbc.find(Seq(1L)) must beEmpty)
      }
    }

    "show its job's status, Retry and Cancel to root only" in {
      testDbAppWith(bind[CommonsSource].toInstance(commons(failFirst = true))) { app =>
        setUp()
        status(start(app, Some("root@example.com")))
        val Seq((id, failed)) = jobs()
        def poll(email: String) = route(app, signedIn(FakeRequest(GET, s"/admin/jobs/$id")
          .withHeaders("X-Requested-With" -> "XMLHttpRequest"), Some(email))).get
        val others = Seq("admin@example.com", "other-admin@example.com", "organizer@example.com", "juror@example.com",
          "inactive@example.com")
        val polls = others.map(e => status(poll(e)))
        val retries = others.map(e => status(post(app, s"/admin/jobs/$id/retry", Some(e), "returnTo" -> "/admin/rounds")))
        val cancels = others.map(e => status(post(app, s"/admin/jobs/$id/cancel", Some(e), "returnTo" -> "/admin/rounds")))
        val stillFailed = JobJdbc.findById(id).map(_.status)
        val signedOutPoll = status(route(app, FakeRequest(GET, s"/admin/jobs/$id").withHeaders("X-Requested-With" -> "XMLHttpRequest")).get)
        val signedOutRetry = post(app, s"/admin/jobs/$id/retry", None, "returnTo" -> "/admin/rounds")
        val rootPoll = status(poll("root@example.com"))
        val rootRetry = status(post(app, s"/admin/jobs/$id/retry", Some("root@example.com"), "returnTo" -> "/admin/rounds"))
        // the admins pass the actions' admin gate and find no such job; the others fail the gate
        val refused = Seq(NOT_FOUND, NOT_FOUND, FORBIDDEN, FORBIDDEN, FORBIDDEN)
        (failed === JobStatus.Failed) and (polls === others.map(_ => NOT_FOUND)) and
          (retries === refused) and (cancels === refused) and
          (stillFailed must beSome(JobStatus.Failed)) and (signedOutPoll === UNAUTHORIZED) and
          (status(signedOutRetry) === SEE_OTHER) and (redirectLocation(signedOutRetry) must beSome(startWith("/auth"))) and
          (rootPoll === OK) and (rootRetry === SEE_OTHER) and (JobJdbc.findById(id).map(_.status) must beSome(JobStatus.Done))
      }
    }

    "show the button, its help link and the latest run's card on the rounds page to root only" in {
      testDbAppWith(bind[CommonsSource].toInstance(commons())) { app =>
        setUp()
        def page(email: String) = contentAsString(route(app, signedIn(FakeRequest(GET, s"/admin/rounds?contestId=$contestId"),
          Some(email)).withCSRFToken).get)
        val before = page("root@example.com")
        status(start(app, Some("root@example.com")))
        val after = page("root@example.com")
        val asAdmin = page("admin@example.com")
        (before must contain("/admin/uploads/backfill")) and (before must contain("data-help-topic=\"first-uploads\"")) and
          (before must not(contain("data-first-upload-job"))) and
          (after must contain("data-first-upload-job")) and (after must contain("first-upload-coverage")) and
          (asAdmin must contain("id=\"add-round\"")) and
          (asAdmin must not(contain("/admin/uploads/backfill"))) and (asAdmin must not(contain("data-first-upload-job"))) and
          (asAdmin must not(contain("data-help-topic=\"first-uploads\"")))
      }
    }

    "need the CSRF token" in {
      withCsrfApp { app =>
        createContests(contestId)
        User.create(User("root@example.com", "root@example.com", None, Set(User.ROOT_ROLE), Some("hash")))
        val csrf = token(app)
        def send(body: (String, String)*) = route(app, FakeRequest(POST, "/admin/uploads/backfill")
          .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
          .withSession(Secured.UserName -> "root@example.com", "csrfToken" -> csrf)
          .withFormUrlEncodedBody(body: _*)).get
        (status(send()) === FORBIDDEN) and (status(send("csrfToken" -> "forged")) === FORBIDDEN) and
          (jobs() must beEmpty) and
          (status(send("csrfToken" -> csrf)) === SEE_OTHER) and (jobs().size === 1)
      }
    }
  }
}
