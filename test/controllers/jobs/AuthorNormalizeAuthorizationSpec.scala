package controllers
package jobs

import db.scalikejdbc._
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.imports.AuthorNormalizeHandler
import testkit.CleanTablesEachExample
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.TestData
import testkit.TestData.member
import testkit.Unique
import testkit.{AppDbSpec, SerialGroup}
import ua.org.wikimedia.wlx.jury.Image

import scala.concurrent.Future

/** Starting the `author_normalize` job ("Normalize stored authors"): root only, with the
  * CSRF token; refused to a contest's admin, organizer and juror and to the signed out, as a
  * page, and its job's status to them as JSON. Nothing is queued when refused. The files
  * hold only links (no credit template): the job asks Commons nothing.
  */
class AuthorNormalizeAuthorizationSpec extends AppDbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "queues the author normalisation, whose one global dedupe key another spec's job would hold"

  override protected def cleanTablesReason: String =
    "normalizing the authors is one root-wide job with no contest, the rounds page shows its latest run, " +
      "and the examples count every job of its kind"

  /** The example's contest, file and accounts: the ids the database assigns, unique emails and page id. */
  private final case class World(contestId: Long, pageId: Long, juror: String, organizer: String, admin: String,
      root: String)

  private def setUp(): World = {
    val contestId = newContest().getId
    val pageId = Unique.pageIds(1).head
    TestData.insertImages(
      Seq(Image(pageId, s"File:Image$pageId.jpg", None, None, 640, 480,
        author = Some("[[User:Петро_Грушко|Петро]]"))))
    val w = World(contestId, pageId, Unique.email("juror"), Unique.email("organizer"), Unique.email("admin"),
      Unique.email("root"))
    member(w.juror, "jury", contestId)
    member(w.organizer, "organizer", contestId)
    member(w.admin, "admin", contestId)
    TestData.createAccount(User(w.root, w.root, None, Set(User.ROOT_ROLE), Some("hash")))
    w
  }

  private def jobs(): Seq[(Option[Long], String)] =
    sql"SELECT contest_id, status FROM job WHERE kind = ${AuthorNormalizeHandler.Kind} ORDER BY id"
      .map(rs => rs.longOpt(1) -> rs.string(2)).list()

  private def author(w: World): Option[String] =
    sql"SELECT author FROM images WHERE page_id = ${w.pageId}".map(_.stringOpt(1)).single().flatten

  private def signedIn[A](w: World, request: FakeRequest[A], email: Option[String]): FakeRequest[A] =
    email.fold(request)(e =>
      request.withSession(Secured.UserName -> e, Secured.CurrentContestId -> w.contestId.toString))

  private def start(app: Application, w: World, email: Option[String]): Future[Result] =
    route(app,
      signedIn(w,
        FakeRequest(POST, "/admin/authors/normalize").withFormUrlEncodedBody("returnTo" -> "/admin/rounds"),
        email).withCSRFToken)
      .get

  "normalizing stored authors" should {

    "be started by root, with no contest, and run" in {
      testDbApp { app =>
        val w = setUp()
        val result = start(app, w, Some(w.root))
        (status(result) === SEE_OTHER) and (redirectLocation(result) === Some("/admin/rounds")) and
          (jobs() === Seq(None -> "done")) and (author(w) === Some("Петро Грушко"))
      }
    }

    "be refused to a contest's admin, organizer and juror, and to the signed out" in {
      testDbApp { app =>
        val w = setUp()
        (status(start(app, w, Some(w.admin))) === FORBIDDEN) and
          (status(start(app, w, Some(w.organizer))) === FORBIDDEN) and
          (status(start(app, w, Some(w.juror))) === FORBIDDEN) and
          (redirectLocation(start(app, w, None)) must not(beSome("/admin/rounds"))) and
          (jobs() must beEmpty) and (author(w) === Some("[[User:Петро_Грушко|Петро]]"))
      }
    }

    "show its job's status as JSON to root only" in {
      testDbApp { app =>
        val w = setUp()
        status(start(app, w, Some(w.root)))
        val id = sql"SELECT MAX(id) FROM job".map(_.long(1)).single().get
        def poll(email: String) = route(app,
          signedIn(w,
            FakeRequest(GET, s"/admin/jobs/$id")
              .withHeaders("X-Requested-With" -> "XMLHttpRequest"),
            Some(email)))
          .get
        val asAdmin = poll(w.admin)
        (status(poll(w.root)) === OK) and
          ((contentAsJson(poll(w.root)) \ "kind").as[String] === AuthorNormalizeHandler.Kind) and
          (status(asAdmin) === NOT_FOUND) and ((contentAsJson(asAdmin) \ "error").as[String] === "not_found") and
          (status(poll(w.organizer)) === NOT_FOUND)
      }
    }

    "need the CSRF token" in {
      withCsrfApp { app =>
        val w = setUp()
        val sessionToken = token(app)
        def send(body: (String, String)*) =
          route(app,
            FakeRequest(POST, "/admin/authors/normalize")
              .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
              .withSession(Secured.UserName -> w.root, Secured.CurrentContestId -> w.contestId.toString,
                "csrfToken" -> sessionToken)
              .withFormUrlEncodedBody(body: _*))
            .get
        (status(send()) === FORBIDDEN) and (status(send("csrfToken" -> "forged")) === FORBIDDEN) and
          (jobs() must beEmpty) and
          (status(send("csrfToken" -> sessionToken)) === SEE_OTHER) and (jobs().size === 1)
      }
    }

    "show the button and the latest run's result on the rounds page to root only" in {
      testDbApp { app =>
        val w = setUp()
        def page(email: String) = contentAsString(route(app,
          signedIn(w, FakeRequest(GET, s"/admin/rounds?contestId=${w.contestId}"),
            Some(email)).withCSRFToken)
          .get)
        val before = page(w.root)
        status(start(app, w, Some(w.root)))
        val after = page(w.root)
        (page(w.admin) must not(contain("/admin/authors/normalize"))) and
          (before must contain("/admin/authors/normalize")) and
          (before must not(contain("author-normalize-status"))) and
          (after must contain("author-normalize-summary")) and (after must contain("1 author changed")) and
          (page(w.admin) must not(contain("author-normalize")))
      }
    }
  }
}
