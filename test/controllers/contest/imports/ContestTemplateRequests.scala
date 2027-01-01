package controllers
package contest.imports

import db.scalikejdbc.User
import play.api.Application
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.AppDbSpecBase
import testkit.{TestData, Unique}
import ua.org.wikimedia.wlx.jury.ContestJury

/** The accounts and pages of [[ContestTemplateSpec]] and [[ContestTemplateListSpec]]. */
trait ContestTemplateRequests { this: AppDbSpecBase =>

  protected def root(): User =
    TestData.createAccount(User("Root", Unique.email("root"), roles = Set(User.ROOT_ROLE), password = Some("hash")))

  protected def admin(contest: ContestJury): User =
    TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = contest.id))

  protected def get(path: String, user: User)(implicit app: Application): String =
    contentAsString(route(app, FakeRequest(GET, path).withSession(Secured.UserName -> user.email).withCSRFToken).get)
}
