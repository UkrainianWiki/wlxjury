package controllers

import db.scalikejdbc.{ContestJuryJdbc, PlayTestDb, SeriesAdminJdbc, User, UserContestJdbc}
import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc._
import services.series.{ContestSeries, SeriesAdmins}

import scala.concurrent.Future

/** Edit user and the users page's add row act in the contest their page was opened in (its `contest` field), not in
  * the one the session is in by then: an admin of two contests who opened a page of the other one in another tab.
  * A form of a contest the actor doesn't administer, or the person has left, changes no contest.
  */
class EditUserContestSpec extends PlaySpecification with PlayTestDb with AccountTestSupport {

  sequential

  private def as[A](user: User, contestId: Long)(request: FakeRequest[A]): FakeRequest[A] =
    request.withSession(Secured.UserName -> user.email, Secured.AuthVersion -> user.authVersion.toString,
      Secured.CurrentContestId -> contestId.toString)

  private def verifiedRoot(): User = account("root@example.com", None, "no", root = true, verified = true)

  /** A form posted to `/users/save` while the session is in `session`. */
  private def save(by: User, session: Long, fields: (String, String)*)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(new RecordingMail).saveUser(),
      as(by, session)(FakeRequest(POST, "/users/save")).withFormUrlEncodedBody(fields: _*).withCSRFToken)
  }

  /** The edit page of the account with the link's contest, opened while the session is in `session`. */
  private def page(by: User, session: Long, id: Long, contestId: Long)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(new RecordingMail).editUser(id, Some(contestId)),
      as(by, session)(FakeRequest(GET, s"/users/edit/$id?contestId=$contestId")).withCSRFToken)
  }

  /** The edit form of `u` as the page of `contest` sends it, with the role. */
  private def form(u: User, contest: Long, role: String): Seq[(String, String)] =
    Seq("id" -> u.getId.toString, "contest" -> contest.toString, "fullname" -> u.fullname, "email" -> u.email,
      "emailWas" -> u.email, "roles" -> role)

  /** An account with a verified email and a role in each of the contests; its sessions start in the first. */
  private def member(email: String, roles: (Long, String)*): User = {
    val user = account(email, Some(roles.head._1), roles.head._2, verified = true)
    roles.tail.foreach { case (contest, role) => UserContestJdbc.createMembership(user.getId, contest, role) }
    user
  }

  private def roles(u: User): Map[Long, String] =
    UserContestJdbc.findByUser(u.getId).map(m => m.contestId -> m.role).toMap

  "a role saved on a page of one contest while the session is in another [A-08]" should {
    "change the page's contest only, and leave the session where it is" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        val admin = member("admin@example.com", 10L -> "admin", 20L -> "admin")
        val person = member("person@example.com", 10L -> "jury", 20L -> "jury")

        val saved = save(admin, 20, form(person, 10, "organizer"): _*)
        status(saved) === SEE_OTHER
        redirectLocation(saved) must beSome(contain("contestId=10"))
        session(saved).get(Secured.CurrentContestId).filterNot(_ == "20") must beNone
        roles(person) === Map(10L -> "organizer", 20L -> "jury")
      }
    }

    "work for an admin of the page's contest who is only a juror in the session's" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        val admin = member("admin@example.com", 10L -> "admin", 20L -> "jury")
        val person = member("person@example.com", 10L -> "jury", 20L -> "jury")
        status(save(admin, 20, form(person, 10, "organizer"): _*)) === SEE_OTHER
        roles(person) === Map(10L -> "organizer", 20L -> "jury")
      }
    }

    "change nothing, in either contest, for who doesn't administer the page's contest" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        val person = member("person@example.com", 10L -> "jury", 20L -> "jury")
        val actors = member("only20@example.com", 20L -> "admin") +:
          Seq("organizer", "jury", "no").map(role => member(s"$role@example.com", 20L -> "admin", 10L -> role))
        foreach(actors) { actor =>
          status(save(actor, 20, form(person, 10, "admin"): _*)) === FORBIDDEN
          roles(person) === Map(10L -> "jury", 20L -> "jury")
        }
      }
    }

    "work for a series admin whose grant reaches the page's contest, the page too; not once it is revoked" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        val root = verifiedRoot()
        val year = ContestJuryJdbc.findById(10).get.year
        val seriesId = ContestSeries.createSeriesTx("Series", None, None, None, root.getId).toOption.get
        ContestSeries.setSeries(10, Some(seriesId), root.getId, None) must beRight
        val holder = member("holder@example.com", 20L -> "jury", 10L -> "organizer")
        SeriesAdmins.grant(root, seriesId, holder.getId, Some(year), None, thisYear = year) must beRight
        // by the grant alone: no membership of contest 10 itself
        UserContestJdbc.delete(holder.getId, 10)
        val person = member("person@example.com", 10L -> "jury", 20L -> "jury")
        status(page(holder, 20, person.getId, 10)) === OK
        status(save(holder, 20, form(person, 10, "organizer"): _*)) === SEE_OTHER
        roles(person) === Map(10L -> "organizer", 20L -> "jury")

        SeriesAdminJdbc.liveByUser(holder.getId).map(g => SeriesAdmins.revoke(root, g.id, chain = false)) must haveSize(
          1)
        status(page(holder, 20, person.getId, 10)) === FORBIDDEN
        status(save(holder, 20, form(person, 10, "jury"): _*)) === FORBIDDEN
        roles(person) === Map(10L -> "organizer", 20L -> "jury")
      }
    }

    "show nothing of an account outside the page's contest when the form has an error" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        val person = member("person@example.com", 10L -> "jury")
        val admin = member("admin@example.com", 20L -> "admin")
        val juror = member("juror@example.com", 20L -> "jury")
        // a wrong address: the form would be shown again, with the account's stored address
        def wrong(contest: Long) = Seq("id" -> person.getId.toString, "contest" -> contest.toString, "fullname" -> "X",
          "email" -> "not an address", "roles" -> "jury")
        foreach(Seq(admin -> 10L, admin -> 20L, juror -> 10L, juror -> 20L)) { case (actor, contest) =>
          val answer = save(actor, 20, wrong(contest): _*)
          contentAsString(answer) must not(contain("person@example.com"))
          status(answer) === (if (actor == admin && contest == 20L) NOT_FOUND else FORBIDDEN)
        }
      }
    }

    "change nothing if the person has left the page's contest meanwhile, saved by an admin or by root" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        val admin = member("admin@example.com", 10L -> "admin", 20L -> "admin")
        val person = member("person@example.com", 10L -> "jury", 20L -> "jury")
        UserContestJdbc.delete(person.getId, 10)
        foreach(Seq(admin -> 10L, admin -> 20L, verifiedRoot() -> 20L)) { case (actor, session) =>
          status(save(actor, session, form(person, 10, "admin"): _*)) === NOT_FOUND
          roles(person) === Map(20L -> "jury")
        }
      }
    }

    "change the admin's own role in the page's contest only, and in none once they have left it" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        member("other@example.com", 10L -> "admin", 20L -> "admin")
        val admin = member("admin@example.com", 10L -> "admin", 20L -> "admin")
        status(save(admin, 20, form(admin, 10, "organizer"): _*)) === SEE_OTHER
        roles(admin) === Map(10L -> "organizer", 20L -> "admin")

        UserContestJdbc.delete(admin.getId, 10)
        status(save(admin, 20, form(admin, 10, "jury"): _*)) === SEE_OTHER
        roles(admin) === Map(20L -> "admin")
      }
    }
  }

  "a person added on the users page of one contest while the session is in another [A-07]" should {
    "join the page's contest, if the actor administers it" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        val admin = member("admin@example.com", 10L -> "admin", 20L -> "admin")
        val only20 = member("only20@example.com", 20L -> "admin", 10L -> "organizer")
        def add(by: User, email: String) = save(by, 20, "id" -> "0", "contest" -> "10", "fullname" -> "New",
          "email" -> email, "roles" -> "jury")

        status(add(admin, "new@example.com")) === SEE_OTHER
        User.findByEmail("new@example.com").map(roles) === Seq(Map(10L -> "jury"))
        status(add(only20, "refused@example.com")) === FORBIDDEN
        User.findByEmail("refused@example.com") must beEmpty
      }
    }
  }

  "the edit page of one contest opened while the session is in another [A-08]" should {
    "show the person's role in the link's contest, and switch the session to it" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        val admin = member("admin@example.com", 10L -> "admin", 20L -> "admin")
        val person = member("person@example.com", 10L -> "organizer", 20L -> "jury")
        val opened = page(admin, 20, person.getId, 10)
        status(opened) === OK
        val shown = Jsoup.parse(contentAsString(opened))
        shown.select("input[name=contest]").`val` === "10"
        shown.select("select[name=roles] option[selected]").`val` === "organizer"
        session(opened).get(Secured.CurrentContestId) must beSome("10")
      }
    }

    "show one's own role in the link's contest too; in the session's, if one isn't in the link's" in {
      testDbApp { implicit app =>
        createContests(10, 20, 30)
        val admin = member("admin@example.com", 10L -> "organizer", 20L -> "admin")
        def shown(opened: Future[Result]) = Jsoup.parse(contentAsString(opened)).select("input[name=contest]").`val`
        val own = page(admin, 20, admin.getId, 10)
        status(own) === OK
        shown(own) === "10"
        session(own).get(Secured.CurrentContestId) must beSome("10")

        val elsewhere = page(admin, 20, admin.getId, 30)
        status(elsewhere) === OK
        shown(elsewhere) === "20"
        session(elsewhere).get(Secured.CurrentContestId).filterNot(_ == "20") must beNone
      }
    }

    "be refused to an admin of the session's contest only" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        val admin = member("admin@example.com", 20L -> "admin", 10L -> "jury")
        val person = member("person@example.com", 10L -> "organizer", 20L -> "jury")
        status(page(admin, 20, person.getId, 10)) === FORBIDDEN
        status(page(admin, 20, person.getId, 20)) === OK
      }
    }
  }
}
