package controllers
package account.members.roles

import db.scalikejdbc.{ContestJuryJdbc, SeriesAdminJdbc, User, UserContestJdbc}
import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test._
import services.series.{ContestSeries, SeriesAdmins}
import testkit.Fixtures.verifiedRoot
import testkit.SignIn._
import testkit.TestData
import testkit.{AccountTestSupport, RecordingMail, ScopedAppDbSpec, Unique}

import scala.concurrent.Future

/** Edit user and the users page's add row act in the contest their page was opened in (its `contest` field), not in
  * the one the session is in by then: an admin of two contests who opened a page of the other one in another tab.
  * A form of a contest the actor doesn't administer, or the person has left, changes no contest.
  */
class EditUserContestSpec extends ScopedAppDbSpec with AccountTestSupport {

  /** A form posted to `/users/save` while the session is in `session`. */
  private def save(by: User, session: Long, fields: (String, String)*)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(new RecordingMail).saveUser(),
      FakeRequest(POST, "/users/save").signedInAs(by, Some(session)).withFormUrlEncodedBody(fields: _*).withCSRFToken)
  }

  /** The edit page of the account with the link's contest, opened while the session is in `session`. */
  private def page(by: User, session: Long, id: Long, contestId: Long)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(new RecordingMail).editUser(id, Some(contestId)),
      FakeRequest(GET, s"/users/edit/$id?contestId=$contestId").signedInAs(by, Some(session)).withCSRFToken)
  }

  /** The edit form of `u` as the page of `contest` sends it, with the role. */
  private def form(u: User, contest: Long, role: String): Seq[(String, String)] =
    Seq("id" -> u.getId.toString, "contest" -> contest.toString, "fullname" -> u.fullname, "email" -> u.email,
      "emailWas" -> u.email, "roles" -> role)

  /** An account with a verified email and a role in each of the contests; its sessions start in the first. */
  private def member(email: String, roles: (Long, String)*): User = {
    val user = account(email, Some(roles.head._1), roles.head._2, verified = true)
    roles.tail.foreach { case (contest, role) => TestData.addMembership(user.getId, contest, role) }
    user
  }

  private def roles(u: User): Map[Long, String] =
    UserContestJdbc.findByUser(u.getId).map(m => m.contestId -> m.role).toMap

  "a role saved on a page of one contest while the session is in another [A-08]" should {
    "change the page's contest only, and leave the session where it is" in {
      testDbApp { implicit app =>
        val Seq(first, second) = newContests(2).map(_.getId)
        val admin = member(Unique.email("admin"), first -> "admin", second -> "admin")
        val person = member(Unique.email("person"), first -> "jury", second -> "jury")

        val saved = save(admin, second, form(person, first, "organizer"): _*)
        status(saved) === SEE_OTHER
        redirectLocation(saved) must beSome(contain(s"contestId=$first"))
        session(saved).get(Secured.CurrentContestId).filterNot(_ == second.toString) must beNone
        roles(person) === Map(first -> "organizer", second -> "jury")
      }
    }

    "work for an admin of the page's contest who is only a juror in the session's" in {
      testDbApp { implicit app =>
        val Seq(first, second) = newContests(2).map(_.getId)
        val admin = member(Unique.email("admin"), first -> "admin", second -> "jury")
        val person = member(Unique.email("person"), first -> "jury", second -> "jury")
        status(save(admin, second, form(person, first, "organizer"): _*)) === SEE_OTHER
        roles(person) === Map(first -> "organizer", second -> "jury")
      }
    }

    "change nothing, in either contest, for who doesn't administer the page's contest" in {
      testDbApp { implicit app =>
        val Seq(first, second) = newContests(2).map(_.getId)
        val person = member(Unique.email("person"), first -> "jury", second -> "jury")
        val actors = member(Unique.email("only20"), second -> "admin") +:
          Seq("organizer", "jury", "no").map(role => member(Unique.email(role), second -> "admin", first -> role))
        foreach(actors) { actor =>
          status(save(actor, second, form(person, first, "admin"): _*)) === FORBIDDEN
          roles(person) === Map(first -> "jury", second -> "jury")
        }
      }
    }

    "work for a series admin whose grant reaches the page's contest, the page too; not once it is revoked" in {
      testDbApp { implicit app =>
        val Seq(first, second) = newContests(2).map(_.getId)
        val root = verifiedRoot()
        val year = ContestJuryJdbc.findById(first).get.year
        val seriesId = ContestSeries.createSeriesTx(Unique.name("Series"), None, None, None, root.getId).toOption.get
        ContestSeries.setSeries(first, Some(seriesId), root.getId, None) must beRight
        val holder = member(Unique.email("holder"), second -> "jury", first -> "organizer")
        SeriesAdmins.grant(root, seriesId, holder.getId, Some(year), None, thisYear = year) must beRight
        // by the grant alone: no membership of the first contest itself
        TestData.removeMembership(holder.getId, first)
        val person = member(Unique.email("person"), first -> "jury", second -> "jury")
        status(page(holder, second, person.getId, first)) === OK
        status(save(holder, second, form(person, first, "organizer"): _*)) === SEE_OTHER
        roles(person) === Map(first -> "organizer", second -> "jury")

        SeriesAdminJdbc.liveByUser(holder.getId).map(g => SeriesAdmins.revoke(root, g.id, chain = false)) must haveSize(
          1)
        status(page(holder, second, person.getId, first)) === FORBIDDEN
        status(save(holder, second, form(person, first, "jury"): _*)) === FORBIDDEN
        roles(person) === Map(first -> "organizer", second -> "jury")
      }
    }

    "show nothing of an account outside the page's contest when the form has an error" in {
      testDbApp { implicit app =>
        val Seq(first, second) = newContests(2).map(_.getId)
        val person = member(Unique.email("person"), first -> "jury")
        val admin = member(Unique.email("admin"), second -> "admin")
        val juror = member(Unique.email("juror"), second -> "jury")
        // a wrong address: the form would be shown again, with the account's stored address
        def wrong(contest: Long) = Seq("id" -> person.getId.toString, "contest" -> contest.toString, "fullname" -> "X",
          "email" -> "not an address", "roles" -> "jury")
        foreach(Seq(admin -> first, admin -> second, juror -> first, juror -> second)) { case (actor, contest) =>
          val answer = save(actor, second, wrong(contest): _*)
          contentAsString(answer) must not(contain(person.email))
          status(answer) === (if (actor == admin && contest == second) NOT_FOUND else FORBIDDEN)
        }
      }
    }

    "change nothing if the person has left the page's contest meanwhile, saved by an admin or by root" in {
      testDbApp { implicit app =>
        val Seq(first, second) = newContests(2).map(_.getId)
        val admin = member(Unique.email("admin"), first -> "admin", second -> "admin")
        val person = member(Unique.email("person"), first -> "jury", second -> "jury")
        TestData.removeMembership(person.getId, first)
        foreach(Seq(admin -> first, admin -> second, verifiedRoot() -> second)) { case (actor, session) =>
          status(save(actor, session, form(person, first, "admin"): _*)) === NOT_FOUND
          roles(person) === Map(second -> "jury")
        }
      }
    }

    "change the admin's own role in the page's contest only, and in none once they have left it" in {
      testDbApp { implicit app =>
        val Seq(first, second) = newContests(2).map(_.getId)
        member(Unique.email("other"), first -> "admin", second -> "admin")
        val admin = member(Unique.email("admin"), first -> "admin", second -> "admin")
        status(save(admin, second, form(admin, first, "organizer"): _*)) === SEE_OTHER
        roles(admin) === Map(first -> "organizer", second -> "admin")

        TestData.removeMembership(admin.getId, first)
        status(save(admin, second, form(admin, first, "jury"): _*)) === SEE_OTHER
        roles(admin) === Map(second -> "admin")
      }
    }
  }

  "a person added on the users page of one contest while the session is in another [A-07]" should {
    "join the page's contest, if the actor administers it" in {
      testDbApp { implicit app =>
        val Seq(first, second) = newContests(2).map(_.getId)
        val admin = member(Unique.email("admin"), first -> "admin", second -> "admin")
        val only20 = member(Unique.email("only20"), second -> "admin", first -> "organizer")
        def add(by: User, email: String) =
          save(by, second, "id" -> "0", "contest" -> first.toString, "fullname" -> "New",
            "email" -> email, "roles" -> "jury")

        val (added, refused) = (Unique.email("new"), Unique.email("refused"))
        status(add(admin, added)) === SEE_OTHER
        User.findByEmail(added).map(roles) === Seq(Map(first -> "jury"))
        status(add(only20, refused)) === FORBIDDEN
        User.findByEmail(refused) must beEmpty
      }
    }
  }

  "the edit page of one contest opened while the session is in another [A-08]" should {
    "show the person's role in the link's contest, and switch the session to it" in {
      testDbApp { implicit app =>
        val Seq(first, second) = newContests(2).map(_.getId)
        val admin = member(Unique.email("admin"), first -> "admin", second -> "admin")
        val person = member(Unique.email("person"), first -> "organizer", second -> "jury")
        val opened = page(admin, second, person.getId, first)
        status(opened) === OK
        val shown = Jsoup.parse(contentAsString(opened))
        shown.select("input[name=contest]").`val` === first.toString
        shown.select("select[name=roles] option[selected]").`val` === "organizer"
        session(opened).get(Secured.CurrentContestId) must beSome(first.toString)
      }
    }

    "show one's own role in the link's contest too; in the session's, if one isn't in the link's" in {
      testDbApp { implicit app =>
        val Seq(first, second, third) = newContests(3).map(_.getId)
        val admin = member(Unique.email("admin"), first -> "organizer", second -> "admin")
        def shown(opened: Future[Result]) = Jsoup.parse(contentAsString(opened)).select("input[name=contest]").`val`
        val own = page(admin, second, admin.getId, first)
        status(own) === OK
        shown(own) === first.toString
        session(own).get(Secured.CurrentContestId) must beSome(first.toString)

        val elsewhere = page(admin, second, admin.getId, third)
        status(elsewhere) === OK
        shown(elsewhere) === second.toString
        session(elsewhere).get(Secured.CurrentContestId).filterNot(_ == second.toString) must beNone
      }
    }

    "be refused to an admin of the session's contest only" in {
      testDbApp { implicit app =>
        val Seq(first, second) = newContests(2).map(_.getId)
        val admin = member(Unique.email("admin"), second -> "admin", first -> "jury")
        val person = member(Unique.email("person"), first -> "organizer", second -> "jury")
        status(page(admin, second, person.getId, first)) === FORBIDDEN
        status(page(admin, second, person.getId, second)) === OK
      }
    }
  }
}
