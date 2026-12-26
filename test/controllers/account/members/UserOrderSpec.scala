package controllers
package account.members

import db.scalikejdbc.Round
import db.scalikejdbc.User
import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import play.api.Application
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc._
import services.TestRoundServices
import testkit.Fixtures.adminContest
import testkit.SignIn._
import testkit.{AccountTestSupport, RecordingMail, ScopedAppDbSpec, Unique}

import scala.jdk.CollectionConverters._

/** The maintainer's decision of 2026-11-12: the edit page has no Sort field any more and
  * users.sort (V34) is neither read nor written; lists of users are in account id order, also
  * for accounts that still have a sort value.
  */
class UserOrderSpec extends ScopedAppDbSpec with AccountTestSupport {

  private def setSort(userId: Long, sort: Int): Unit =
    sql"UPDATE users SET sort = $sort WHERE id = $userId".update()

  private def storedSort(userId: Long): Option[Int] =
    sql"SELECT sort FROM users WHERE id = $userId".map(_.intOpt(1)).single().flatten

  /** Three jurors whose stored sort values are the reverse of their ids, an admin, and their contest's id. */
  private def fixture(): (User, Seq[User], Long) = {
    val ac = adminContest(verified = false)
    val contestId = ac.contest.getId
    val jurors = (1 to 3).map(i => account(Unique.email(s"juror$i"), Some(contestId), "jury"))
    jurors.zipWithIndex.foreach { case (j, i) => setSort(j.getId, 3 - i) }
    (ac.admin, jurors, contestId)
  }

  "users" should {

    "compare by account id only" in {
      val users = Seq(5L, 2L, 9L).map(id => User("u", s"u$id@example.com", Some(id)))
      users.sorted.map(_.getId) === Seq(2L, 5L, 9L)
    }

    "be listed in account id order on the users page, a stored sort value ignored" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val (admin, jurors, contestId) = fixture()
        val html = contentAsString(call(userController(new RecordingMail).users(Some(contestId)),
          FakeRequest(GET, s"/admin/users?contestId=$contestId").signedInAs(admin, Some(contestId)).withCSRFToken))
        val positions = jurors.map(j => html.indexOf(j.email))
        (positions must not(contain(-1))) and (positions === positions.sorted)
      }
    }

    "be offered in account id order as a round's jurors (its jurors form)" in {
      testDbApp { implicit app =>
        val (admin, jurors, contestId) = fixture()
        // a round held in review: the new-round form has no jurors (2026-11-16), its jurors form has
        val round = TestRoundServices.roundService()
          .submit(Round(None, 0, Some("R"), contestId, active = true), Nil, None, review = true).round
        val html = contentAsString(route(app,
          FakeRequest(GET, s"/admin/rounds/${round.getId}/jurors").signedInAs(admin, Some(contestId)).withCSRFToken).get)
        val options = Jsoup.parse(html).select("select[name^=jurors] option").asScala.map(_.attr("value"))
          .filter(_.nonEmpty).toSeq
        options === jurors.map(_.getId.toString)
      }
    }
  }

  "the edit page" should {

    "have no Sort field, also for root" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val (_, jurors, contestId) = fixture()
        val root = account(Unique.email("root"), None, "jury", root = true)
        val html = contentAsString(call(userController(new RecordingMail).editUser(jurors.head.getId, Some(contestId)),
          FakeRequest(GET, s"/users/edit/${jurors.head.getId}").signedInAs(root, Some(contestId)).withCSRFToken))
        val doc = Jsoup.parse(html)
        (doc.select("input[name=fullname]").size === 1) and (doc.select("[name=sort]").size === 0)
      }
    }

    "save without it, leaving the stored value alone" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val (admin, jurors, contestId) = fixture()
        val juror = jurors.head
        val result = call(userController(new RecordingMail).saveUser(),
          FakeRequest(POST, "/users/save").signedInAs(admin, Some(contestId))
            .withFormUrlEncodedBody("id" -> juror.getId.toString, "fullname" -> "Renamed Juror", "email" -> juror.email,
              "wikiAccount" -> "", "roles" -> "jury", "contest" -> contestId.toString, "sort" -> "99").withCSRFToken)
        (status(result) === SEE_OTHER) and
          (User.findById(juror.getId).map(_.fullname) must beSome("Renamed Juror")) and
          (storedSort(juror.getId) must beSome(3))
      }
    }
  }
}
