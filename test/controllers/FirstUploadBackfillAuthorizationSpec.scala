package controllers

import db.scalikejdbc._
import controllers.CsrfTestApp.{token, withCsrfApp}
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._

class FirstUploadBackfillAuthorizationSpec extends PlaySpecification with PlayTestDb {
  sequential
  "first upload backfill" should {
    "allow only root to start the job" in {
      testDbApp { app =>
        createContests(10L, 11L)
        User.create(User("admin@example.com", "admin@example.com", None, Set("admin"), Some("hash"), Some(10L)))
        User.create(User("organizer@example.com", "organizer@example.com", None, Set("organizer"), Some("hash"), Some(10L)))
        User.create(User("juror@example.com", "juror@example.com", None, Set("jury"), Some("hash"), Some(10L)))
        val inactiveUser = User.create(User("inactive@example.com", "inactive@example.com", None, Set("jury"), Some("hash"), Some(11L)))
        UserContestJdbc.createMembership(inactiveUser.getId, 10L, User.NO_ROLE)
        User.create(User("root@example.com", "root@example.com", None, Set(User.ROOT_ROLE), Some("hash")))
        def start(email: String) = route(app, FakeRequest(POST, "/admin/uploads/backfill")
          .withSession(Secured.UserName -> email, Secured.CurrentContestId -> "10").withCSRFToken).get
        val denied = status(start("admin@example.com"))
        val organizer = status(start("organizer@example.com"))
        val juror = status(start("juror@example.com"))
        val inactive = status(start("inactive@example.com"))
        val signedOut = status(route(app, FakeRequest(POST, "/admin/uploads/backfill").withCSRFToken).get)
        val accepted = status(start("root@example.com"))
        val count = DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM job WHERE kind = 'first_upload_backfill'".map(_.int(1)).single().get)
        (denied === FORBIDDEN) and (organizer === FORBIDDEN) and (juror === FORBIDDEN) and (inactive === FORBIDDEN) and
          (signedOut must not(beEqualTo(OK))) and
          (accepted === SEE_OTHER) and (count === 1)
      }
    }
    "require a valid CSRF token" in {
      withCsrfApp { app =>
        createContests(10L)
        User.create(User("root@example.com", "root@example.com", None, Set(User.ROOT_ROLE), Some("hash")))
        val csrf = token(app)
        def send(body: (String, String)*) = route(app, FakeRequest(POST, "/admin/uploads/backfill")
          .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
          .withSession(Secured.UserName -> "root@example.com", "csrfToken" -> csrf)
          .withFormUrlEncodedBody(body: _*)).get
        (status(send()) === FORBIDDEN) and (status(send("csrfToken" -> "forged")) === FORBIDDEN) and
          (status(send("csrfToken" -> csrf)) === SEE_OTHER)
      }
    }
  }
}
