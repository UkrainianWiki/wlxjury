package controllers
package contest.series

import db.scalikejdbc.User
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.{AppDbSpecBase, TestData, Unique}
import ua.org.wikimedia.wlx.jury.ContestJury

import scala.concurrent.Future

/** The series pages' requests, as a browser sends them, and the contest's members who ask
  * ([[SeriesControllerSpec]], [[SeriesAssignSpec]]).
  */
trait SeriesRequests { this: AppDbSpecBase =>

  protected def send(method: String, path: String, by: Option[User], form: (String, String)*)(implicit
      app: Application): Future[Result] = {
    val base = FakeRequest(method, path).withHeaders(ACCEPT -> "text/html")
    val withSession = by.fold(base)(u =>
      base.withSession(Seq(Secured.UserName -> u.email) ++
        u.contestId.map(Secured.CurrentContestId -> _.toString): _*))
    route(app, withSession.withFormUrlEncodedBody(form: _*).withCSRFToken).get
  }

  protected def member(role: String, contest: ContestJury): User =
    TestData.createAccount(
      User(role, Unique.email(role.toLowerCase, "example.org"), None, Set(role), Some("hash"), contest.id))
}
