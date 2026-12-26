package controllers
package account.own

import db.scalikejdbc.User
import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test._
import testkit.Fixtures.adminContest
import testkit.SignIn._
import testkit.{AccountTestSupport, RecordingMail, ScopedAppDbSpec, Unique}

import java.net.URLEncoder
import scala.concurrent.Future

/** The own profile goes back to the page it was opened from: the navbar's link carries the
  * page as returnTo, the form keeps it (also when a save is refused), and a save goes back there.
  * Only a local path that is not the profile's or another account action's, nor sign-out or a
  * contest switch ([[UserController.profileReturnTo]]); otherwise the save goes where it did.
  */
class ProfileReturnToSpec extends ScopedAppDbSpec with AccountTestSupport {

  /** In the account's own contest (each example's contest is the first membership of its accounts). */
  private def session[A](user: User)(request: FakeRequest[A]): FakeRequest[A] =
    request.signedInAs(user, user.currentContest)

  private def save(user: User, fields: (String, String)*)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(new RecordingMail).saveUser(),
      session(user)(FakeRequest(POST, "/users/save")).withFormUrlEncodedBody(fields: _*).withCSRFToken)
  }

  private def own(user: User, changes: (String, String)*): Seq[(String, String)] =
    (Map("id" -> user.getId.toString, "fullname" -> "New Name", "email" -> user.email, "wikiAccount" -> "") ++
      changes).toSeq

  private val Gallery = "/gallery/round/3/user/7/page/2?sort=rate"

  "the navbar's profile link" should {

    "carry the page shown as returnTo" in {
      testDbApp { implicit app =>
        val ac = adminContest(verified = false)
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val html = contentAsString(
          route(app, session(admin)(FakeRequest(GET, s"/admin/rounds?contestId=$contestId")).withCSRFToken).get)
        val href = Jsoup.parse(html).select(s"a.dropdown-item[href^=/users/edit/${admin.getId}]").attr("href")
        href === s"/users/edit/${admin.getId}?returnTo=%2Fadmin%2Frounds%3FcontestId%3D$contestId"
      }
    }

    "keep only safe pages" in {
      def link(path: String) = UserController.profileLinkReturnTo(FakeRequest(GET, path), backHere = true)
      (link(Gallery) must beSome(Gallery)) and
        (link("/users/edit/5?returnTo=%2Frounds") must beSome("/rounds")) and
        (link("/users/edit/5") must beNone) and
        (link("/logout") must beNone) and
        (UserController.profileReturnTo(Some("/./users/edit/1")) must beNone) and
        (UserController.profileReturnTo(Some("/./logout")) must beNone) and
        (UserController.profileReturnTo(Some("/rounds/../users/save")) must beNone) and
        (UserController.profileLinkReturnTo(FakeRequest(POST, "/rounds"), backHere = true) must beNone) and
        (UserController.profileLinkReturnTo(FakeRequest(GET, "/rounds"), backHere = false) must beNone)
    }
  }

  "the own profile" should {

    "keep returnTo in its form" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val contest = newContest()
        val juror = account(Unique.email("juror"), contest.id, "jury")
        val html = contentAsString(call(userController(new RecordingMail).editUser(juror.getId, None, Some(Gallery)),
          session(juror)(
            FakeRequest(GET, s"/users/edit/${juror.getId}?returnTo=${URLEncoder.encode(Gallery, "UTF-8")}"))
            .withCSRFToken))
        Jsoup.parse(html).select("form[action=/users/save] input[name=returnTo]").attr("value") === Gallery
      }
    }

    "go back to returnTo on Cancel, and where it did without one" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val contest = newContest()
        val juror = account(Unique.email("juror"), contest.id, "jury")
        def cancel(returnTo: Option[String]) = {
          val query = returnTo.fold("")(r => "?returnTo=" + URLEncoder.encode(r, "UTF-8"))
          val html = contentAsString(call(userController(new RecordingMail).editUser(juror.getId, None, returnTo),
            session(juror)(FakeRequest(GET, s"/users/edit/${juror.getId}$query")).withCSRFToken))
          Jsoup.parse(html).select(".form-actions a.btn").attr("href")
        }
        (cancel(Some(Gallery)) === Gallery) and (cancel(Some("//evil.example")) === "/") and (cancel(None) === "/")
      }
    }

    "go back to a safe returnTo after a save" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val juror = account(Unique.email("juror"), contest.id, "jury")
        val result = save(juror, own(juror, "returnTo" -> Gallery): _*)
        (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(Gallery)) and
          (User.findById(juror.getId).map(_.fullname) must beSome("New Name"))
      }
    }

    "go where it did before for an unsafe or looping returnTo" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val juror = account(Unique.email("juror"), contest.id, "jury")
        val admin = account(Unique.email("admin"), contest.id, "admin")
        val unsafe = Seq("//evil.example", "https://evil.example", "/\\evil.example", s"/users/edit/${juror.getId}",
          "/users/save", "/logout", s"/switch-contest/${contest.getId}", "/./users/edit/1", "/./logout")
        val juror_ = unsafe.map(r => r -> redirectLocation(save(juror, own(juror, "returnTo" -> r): _*)))
        val admin_ = unsafe.map(r => r -> redirectLocation(save(admin, own(admin, "returnTo" -> r): _*)))
        (juror_.filterNot(_._2.contains("/")) must beEmpty) and
          (admin_.filterNot(_._2.contains(s"/admin/users?contestId=${contest.getId}")) must beEmpty)
      }
    }

    "keep returnTo when a save is refused" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val juror = account(Unique.email("juror"), contest.id, "jury")
        val result = save(juror, own(juror, "fullname" -> "", "returnTo" -> Gallery): _*)
        (status(result) === BAD_REQUEST) and
          (Jsoup.parse(contentAsString(result)).select("form[action=/users/save] input[name=returnTo]").attr(
            "value") === Gallery)
      }
    }

    "keep returnTo on the profile that shows a save's notice" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val juror = account(Unique.email("juror"), contest.id, "jury")
        // an own email change: the link is mailed, the profile says so
        val result = save(juror,
          own(juror, "email" -> Unique.email("new"), "currentPassword" -> "secret",
            "returnTo" -> Gallery): _*)
        (status(result) === SEE_OTHER) and
          (redirectLocation(result) must beSome(
            s"/users/edit/${juror.getId}?returnTo=${URLEncoder.encode(Gallery, "UTF-8")}")) and
          (flash(result).get("account-notice") must beSome)
      }
    }
  }
}
