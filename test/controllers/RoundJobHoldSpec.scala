package controllers

import db.scalikejdbc._
import org.intracer.wmua.ContestJury
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import play.api.Application
import play.api.libs.json.{JsObject, Json}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.distribution.{RoundDistributionHandler, RoundMembershipHandler, RoundRebalanceHandler}
import services.jobs.{JobJdbc, NewJob}

import scala.concurrent.Future

/** A round held by a job of its own that moves its files (a juror's add or reassign, a change of its jurors per
  * file, an apply of a change of its files; finding F11 of the round-editing workflow review): the Rounds page
  * shows "Paused while …" for one that was open and "Stopped – …" for one that was stopped, naming the job, with
  * no Start or Stop. A start or stop posted anyway is refused with a message and changes nothing (no flag, no
  * status, no change log entry), also at the DAO under the round's lock; when the job ends, Start and Stop are
  * back. A round frozen only as a previous round of a distribution keeps its Start. The POST stays its contest's
  * admins': refused, unchanged, to another contest's admin, an organizer, a juror, an inactive membership and the
  * signed out.
  */
class RoundJobHoldSpec extends PlaySpecification with PlayTestDb {

  sequential

  private case class Fixture(contest: ContestJury, admin: User, organizer: User, juror: User, adminB: User,
      inactive: User)

  private def fixture(): Fixture = {
    val contest = contestDao.create(None, "Wiki Loves Earth", 2026, "Ukraine")
    val other = contestDao.create(None, "Wiki Loves Earth", 2026, "Nepal")
    def user(name: String, role: String, c: ContestJury) =
      userDao.create(User(name, s"${name.toLowerCase}@example.com", None, Set(role), contestId = c.id))
    val admin = user("Admin", "admin", contest)
    val organizer = user("Org", "organizer", contest)
    val juror = user("Juror", "jury", contest)
    val adminB = user("AdminB", "admin", other)
    // an admin of the other contest whose membership in this one is inactive (no role)
    val inactive = user("Inactive", "admin", other)
    UserContestJdbc.createMembership(inactive.getId, contest.getId, User.NO_ROLE)
    Fixture(contest, admin, organizer, juror, adminB, inactive)
  }

  /** A distributed round, open or stopped, with the fixture's juror. */
  private def round(f: Fixture, number: Int, open: Boolean): Round = {
    val r = roundDao.create(Round(None, number, Some(s"Round $number"), f.contest.getId, active = open,
      status = Some(if (open) Round.Status.Active else Round.Status.Paused)))
    r.addUsers(Seq(RoundUser(r.getId, f.juror.getId, "jury", active = true)))
    r
  }

  /** A queued job of `kind` holding the round's key (never run here), and the round frozen by it, as its first
    * step leaves it.
    */
  private def hold(f: Fixture, r: Round, kind: String, params: JsObject): Long = {
    val id = JobJdbc.insert(NewJob(kind, contestId = f.contest.id, subjectType = Some(RoundDistributionHandler.SubjectType),
      subjectId = r.id, dedupeKey = Some(RoundDistributionHandler.dedupeKey(r.getId)), params = params,
      createdBy = f.admin.id), owner = None)(AutoSession)
    DB.localTx { implicit s => Round.lock(Seq(r.getId)); Round.freeze(Seq(r.getId)) }
    id
  }

  private def addJob(f: Fixture, r: Round) = hold(f, r, RoundRebalanceHandler.Kind, Json.obj("add" -> f.juror.getId))
  private def reassignJob(f: Fixture, r: Round) =
    hold(f, r, RoundRebalanceHandler.Kind, Json.obj("from" -> f.juror.getId, "receivers" -> Seq(f.juror.getId)))
  private def quorumJob(f: Fixture, r: Round) =
    hold(f, r, RoundRebalanceHandler.Kind, Json.obj("action" -> RoundRebalanceHandler.Action.Quorum, "from" -> 0, "to" -> 1))
  private def sourceJob(f: Fixture, r: Round) = hold(f, r, RoundMembershipHandler.Kind, Json.obj("roundId" -> r.getId))

  /** The job done and the round released, as its end leaves them. */
  private def finish(r: Round, job: Long): Unit = {
    DB.localTx { implicit s => Round.lock(Seq(r.getId)); Round.release(Seq(r.getId), close = false) }
    DB.autoCommit { implicit s => sql"UPDATE job SET status = 'done' WHERE id = $job".update() }
  }

  /** The round's flags and status as stored. */
  private def stored(r: Round): (Boolean, Int, Option[Boolean], Option[String]) =
    DB.readOnly { implicit s =>
      sql"SELECT active, freeze_count, active_before_freeze, status FROM round WHERE id = ${r.getId}"
        .map(rs => (rs.boolean(1), rs.int(2), rs.booleanOpt(3), rs.stringOpt(4))).single().get
    }

  private def changes(f: Fixture): Long =
    DB.readOnly { implicit s =>
      sql"SELECT COUNT(*) FROM contest_change WHERE contest_id = ${f.contest.getId}".map(_.long(1)).single().get
    }

  private def roundsPage(app: Application, f: Fixture): String = {
    val result = route(app, FakeRequest(GET, s"/admin/rounds?contestId=${f.contest.getId}")
      .withSession(Secured.UserName -> f.admin.email, Secured.CurrentContestId -> f.contest.getId.toString)
      .withCSRFToken).get
    status(result) must_== OK
    contentAsString(result)
  }

  private def setRound(app: Application, user: Option[User], f: Fixture, r: Round, active: Boolean): Future[Result] = {
    val request = FakeRequest(POST, "/admin/setround")
      .withFormUrlEncodedBody("currentId" -> r.getId.toString, "setActive" -> active.toString)
    route(app, user.fold(request)(u => request.withSession(Secured.UserName -> u.email,
      Secured.CurrentContestId -> f.contest.getId.toString)).withCSRFToken).get
  }

  private def row(html: String, r: Round): Element =
    Jsoup.parse(html).select(s"tr.round-row[data-round=${r.getId}]").first()

  private def held(html: String, r: Round): Option[(String, String)] =
    Option(row(html, r).selectFirst(".wlx-round-held")).map(e => e.attr("data-held") -> e.text())

  private def hasStartStop(html: String, r: Round): Boolean =
    !row(html, r).select(s"#set-active-form-${r.getId}").isEmpty

  "the Rounds page [F11]" should {

    "show a round held by its job as paused (open) or stopped, naming the job, with no Start or Stop" in {
      testDbApp { implicit app =>
        val f = fixture()
        val adding = round(f, 1, open = true)
        val reassigning = round(f, 2, open = true)
        val quorum = round(f, 3, open = false)
        val source = round(f, 4, open = true)
        val plain = round(f, 5, open = true)
        addJob(f, adding)
        reassignJob(f, reassigning)
        quorumJob(f, quorum)
        sourceJob(f, source)
        val html = roundsPage(app, f)
        (held(html, adding) must beSome("paused" -> "Paused while a juror is being added")) and
          (held(html, reassigning) must beSome("paused" -> "Paused while a juror's files are being reassigned")) and
          (held(html, quorum) must beSome("stopped" -> "Stopped – the jurors per file are being changed")) and
          (held(html, source) must beSome("paused" -> "Paused while a change of its files is being applied")) and
          forall(Seq(adding, reassigning, quorum, source))(r => hasStartStop(html, r) must beFalse) and
          // the state is text, not a "No" beside a Start
          (row(html, adding).select(".wlx-start-stop-text").isEmpty must beTrue) and
          (held(html, plain) must beNone) and (hasStartStop(html, plain) must beTrue)
      }
    }

    "give Start and Stop back when the job ends; a round frozen only by a distribution reading it keeps its Start" in {
      testDbApp { implicit app =>
        val f = fixture()
        val adding = round(f, 1, open = true)
        val previous = round(f, 2, open = true)
        val job = addJob(f, adding)
        // the previous round of a later round's creation: frozen, no job of its own
        DB.localTx { implicit s => Round.lock(Seq(previous.getId)); Round.freeze(Seq(previous.getId)) }
        val during = roundsPage(app, f)
        finish(adding, job)
        val after = roundsPage(app, f)
        (hasStartStop(during, adding) must beFalse) and
          (held(during, previous) must beNone) and (hasStartStop(during, previous) must beTrue) and
          (held(after, adding) must beNone) and (hasStartStop(after, adding) must beTrue) and
          (row(after, adding).select(".wlx-start-stop-text").text === "Yes")
      }
    }

    "show the held state in the user's language" in {
      testDbApp { implicit app =>
        val f = fixture()
        val adding = round(f, 1, open = true)
        addJob(f, adding)
        val html = contentAsString(route(app, FakeRequest(GET, s"/admin/rounds?contestId=${f.contest.getId}")
          .withSession(Secured.UserName -> f.admin.email, Secured.CurrentContestId -> f.contest.getId.toString)
          .withHeaders("Accept-Language" -> "uk").withCSRFToken).get)
        held(html, adding) must beSome("paused" -> "Призупинено, поки додається член журі")
      }
    }
  }

  "a start or stop of a held round [F11]" should {

    "be refused with a message, nothing changed: no flag, no status, no change log entry" in {
      testDbApp { implicit app =>
        val f = fixture()
        val open = round(f, 1, open = true)
        val stopped = round(f, 2, open = false)
        addJob(f, open)
        sourceJob(f, stopped)
        val before = (stored(open), stored(stopped), changes(f))
        val results = Seq(open -> false, open -> true, stopped -> true, stopped -> false).map { case (r, active) =>
          val result = setRound(app, Some(f.admin), f, r, active)
          (status(result), redirectLocation(result), flash(result).get("error"))
        }
        val back = Some(s"/admin/rounds?contestId=${f.contest.getId}")
        (results.map(_._1) === Seq.fill(4)(SEE_OTHER)) and (results.map(_._2) === Seq.fill(4)(back)) and
          (results.take(2).map(_._3) === Seq.fill(2)(Some("Round 1 (Round 1) can't be started or stopped while a juror is " +
            "being added: nothing was changed. Try again when that job has finished; its progress is in the round's row."))) and
          forall(results.drop(2))(_._3 must beSome(contain("while a change of its files is being applied"))) and
          ((stored(open), stored(stopped), changes(f)) === before) and
          (stored(open) === ((false, 1, Some(true), Some(Round.Status.Active)))) and
          (stored(stopped) === ((false, 1, Some(false), Some(Round.Status.Paused))))
      }
    }

    "be refused under the round's lock too (the DAO), while a plain call still saves it for the job's end" in {
      testDbApp { implicit app =>
        val f = fixture()
        val open = round(f, 1, open = true)
        addJob(f, open)
        val refused = Round.setActiveGuarded(open.getId, active = false, f.admin.id, refuseWhileHeld = true)
        val unchanged = stored(open)
        val saved = Round.setActiveGuarded(open.getId, active = false, None)
        (refused must beFalse) and (unchanged === ((false, 1, Some(true), Some(Round.Status.Active)))) and
          (saved must beTrue) and (stored(open)._3 must beSome(false))
      }
    }

    "be refused, unchanged, to another contest's admin, an organizer, a juror, an inactive membership and the signed out" in {
      testDbApp { implicit app =>
        val f = fixture()
        val open = round(f, 1, open = true)
        addJob(f, open)
        val before = (stored(open), changes(f))
        val refused = Seq(f.adminB, f.organizer, f.juror, f.inactive).map(u =>
          status(setRound(app, Some(u), f, open, active = false)))
        val signedOut = setRound(app, None, f, open, active = false)
        (refused === Seq.fill(4)(FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome(startWith("/auth"))) and
          ((stored(open), changes(f)) === before)
      }
    }
  }
}
