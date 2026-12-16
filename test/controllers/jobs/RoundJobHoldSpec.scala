package controllers
package jobs

import db.scalikejdbc._
import org.intracer.wmua.ContestJury
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import play.api.Application
import play.api.libs.json.{JsObject, Json}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.distribution.{RoundDistributionHandler, RoundMembershipHandler, RoundRebalanceHandler}
import services.jobs.{JobJdbc, NewJob}
import testkit.AppDbSpec

import scala.concurrent.Future

/** A round held by a job of its own that moves its files (a juror's add or reassign, a change of its jurors per
  * file, an apply of a change of its files; finding F11 of the round-editing workflow review, the maintainer's
  * decision of 2026-12-01): the Rounds page shows "Paused while ..." for one that opens again when the job ends and
  * "Stopped - ..." for one that doesn't, naming the job, with the button for that state (Stop, or Start) and a line
  * saying what happens when the job ends. A start or stop is saved for the job's end (`active_before_freeze`), said
  * in a message, and logged as requested during the job; the job's release applies it. A round frozen only as a
  * distribution's previous round isn't held: its stop is taken as before. The POST stays its contest's admins':
  * refused, unchanged, to another contest's admin, an organizer, a juror, an inactive membership and the signed out.
  */
class RoundJobHoldSpec extends AppDbSpec {

  private case class Fixture(contest: ContestJury, admin: User, organizer: User, juror: User, adminB: User,
      inactive: User)

  /** How the page names a round (views.RoundLabel): its name in quotes, or its number. */
  private def label(r: Round): String = r.name.map(_.trim).filter(_.nonEmpty).fold(r.number.toString)(n => s"“$n”")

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
  private def conflictsJob(action: String)(f: Fixture, r: Round) =
    hold(f, r, services.distribution.RoundConflictsHandler.Kind, Json.obj("roundId" -> r.getId, "action" -> action))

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

  private def after(html: String, r: Round): String = row(html, r).select(".wlx-round-held-after").text()

  /** The row's start/stop form, with the value it posts (`setActive`: true for Start). */
  private def action(html: String, r: Round): Option[Boolean] =
    Option(row(html, r).selectFirst(s"#set-active-form-${r.getId} input[name=setActive]")).map(_.attr("value").toBoolean)

  /** The round's change log entries' paths and their "open when the job ends" change, from and to. */
  private def logged(r: Round): Seq[(String, Option[(Boolean, Boolean)])] =
    DB.readOnly { implicit s =>
      sql"""SELECT detail FROM contest_change WHERE JSON_EXTRACT(detail, '$$.round') = ${r.getId} ORDER BY id"""
        .map(rs => Json.parse(rs.string(1))).list().map { d =>
          val change = d \ "changed" \ Round.ActiveWhenJobEndsField
          ((d \ "path").asOpt[String].getOrElse(""), (change \ "from").asOpt[Boolean].zip((change \ "to").asOpt[Boolean]))
        }
    }

  private val kinds: Seq[(String, (Fixture, Round) => Long, String)] = Seq(
    ("add", addJob, "a juror is being added"),
    ("reassign", reassignJob, "a juror's files are being reassigned"),
    ("quorum", quorumJob, "the jurors per file are being changed"),
    ("source", sourceJob, "a change of its files is being applied"),
    ("disqualify", conflictsJob(services.distribution.RoundConflictsHandler.Action.Disqualify),
      "conflicts of interest are being disqualified"),
    ("requalify", conflictsJob(services.distribution.RoundConflictsHandler.Action.Requalify),
      "files are being requalified"))

  "the Rounds page [F11]" should {

    "show a round held by each kind of job, open and stopped, naming the job, with the button for its state" in {
      testDbApp { implicit app =>
        val f = fixture()
        val rounds = kinds.zipWithIndex.flatMap { case ((kind, start, what), i) =>
          Seq(true, false).zipWithIndex.map { case (open, j) =>
            val r = round(f, 2 * i + j + 1, open)
            start(f, r)
            (kind, open, what, r)
          }
        }
        val plain = round(f, 20, open = true)
        val html = roundsPage(app, f)
        val plainChecks = ((held(html, plain) must beNone) and (action(html, plain) must beSome(false)) and
          (row(html, plain).select(".wlx-start-stop-text").text === "Yes")).toResult
        plainChecks and foreach(rounds) { case (kind, open, what, r) =>
          (held(html, r) aka s"$kind open=$open" must beSome(
            if (open) "paused" -> s"Paused while $what" else "stopped" -> s"Stopped – $what")) and
            // the button for its state: Stop if it opens again when the job ends, else Start
            (action(html, r) aka s"$kind open=$open" must beSome(!open)) and
            (after(html, r) === (if (open) "Will be open to its jurors when the job ends." else "Will stay stopped when the job ends.")) and
            // its name says it applies when the job ends, naming the round (2026-12-02)
            (row(html, r).select(s"#set-active-form-${r.getId} button").attr("title") ===
              (if (open) s"Stop round ${label(r)} when its job ends" else s"Start round ${label(r)} when its job ends")) and
            // under the state and what happens when the job ends, on a line of its own
            (row(html, r).select(s".wlx-round-held ~ .wlx-round-held-after ~ .wlx-round-next-step #set-active-form-${r.getId}").size === 1) and
            (row(html, r).select(".wlx-start-stop-text").isEmpty must beTrue)
        }
      }
    }

    "show Yes or No again when the job ends; a round frozen only by a distribution reading it isn't held" in {
      testDbApp { implicit app =>
        val f = fixture()
        val adding = round(f, 1, open = true)
        val previous = round(f, 2, open = true)
        val job = addJob(f, adding)
        // the previous round of a later round's creation: frozen, no job of its own
        DB.localTx { implicit s => Round.lock(Seq(previous.getId)); Round.freeze(Seq(previous.getId)) }
        val during = roundsPage(app, f)
        finish(adding, job)
        val ended = roundsPage(app, f)
        (held(during, adding) must beSome) and (held(during, previous) must beNone) and
          (row(during, previous).select(".wlx-start-stop-text").text === "No") and
          (held(ended, adding) must beNone) and (row(ended, adding).select(".wlx-start-stop-text").text === "Yes")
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

    "be saved for the job's end, said so, logged as requested during the job, and applied at its release" in {
      testDbApp { implicit app =>
        val f = fixture()
        val open = round(f, 1, open = true)
        val stopped = round(f, 2, open = false)
        val adding = addJob(f, open)
        val applying = sourceJob(f, stopped)
        // each POST done before the next read (a route's result is a Future)
        val stop = setRound(app, Some(f.admin), f, open, active = false)
        status(stop)
        val start = setRound(app, Some(f.admin), f, stopped, active = true)
        status(start)
        val back = Some(s"/admin/rounds?contestId=${f.contest.getId}")
        val (openSaved, stoppedSaved) = (stored(open), stored(stopped))
        val html = roundsPage(app, f)
        finish(open, adding)
        finish(stopped, applying)
        (status(stop) === SEE_OTHER) and (redirectLocation(stop) === back) and
          (flash(stop).get("success") must beSome("Round “Round 1” will be stopped when its job ends (a juror is being " +
            "added). Its jurors see it stopped at once. The job finishes its change first.")) and
          (flash(start).get("success") must beSome("Round “Round 2” will be started when its job ends (a change of its " +
            "files is being applied). Its jurors can't vote until then.")) and
          (flash(stop).get("error") must beNone) and
          // saved for the job's end: still held, inactive
          (openSaved === ((false, 1, Some(false), Some(Round.Status.Paused)))) and
          (stoppedSaved === ((false, 1, Some(true), Some(Round.Status.Active)))) and
          (logged(open) === Seq(RoundChanges.Path.StopDuringJob -> Some(true -> false))) and
          (logged(stopped) === Seq(RoundChanges.Path.StartDuringJob -> Some(false -> true))) and
          // the page shows the saved state, with the button to change it back
          (held(html, open) must beSome("stopped" -> "Stopped – a juror is being added")) and (action(html, open) must beSome(true)) and
          (after(html, open) === "Will be stopped when the job ends.") and
          (held(html, stopped) must beSome("paused" -> "Paused while a change of its files is being applied")) and
          (action(html, stopped) must beSome(false)) and
          // applied at the release
          (stored(open)._1 must beFalse) and (stored(stopped)._1 must beTrue)
      }
    }

    "follow two presses during one job: the last wins, each logged" in {
      testDbApp { implicit app =>
        val f = fixture()
        val open = round(f, 1, open = true)
        val job = addJob(f, open)
        status(setRound(app, Some(f.admin), f, open, active = false))
        val between = roundsPage(app, f)
        status(setRound(app, Some(f.admin), f, open, active = true))
        val html = roundsPage(app, f)
        finish(open, job)
        (after(between, open) === "Will be stopped when the job ends.") and
          (held(html, open) must beSome("paused" -> "Paused while a juror is being added")) and
          (after(html, open) === "Will be open to its jurors when the job ends.") and
          (logged(open) === Seq(RoundChanges.Path.StopDuringJob -> Some(true -> false),
            RoundChanges.Path.StartDuringJob -> Some(false -> true))) and
          (stored(open)._1 must beTrue)
      }
    }

    "log a stop saved for the job's end also when the admin judges the round, beside the juror's entry" in {
      testDbApp { implicit app =>
        val f = fixture()
        val open = round(f, 1, open = true)
        open.addUsers(Seq(RoundUser(open.getId, f.admin.getId, "jury", active = true)))
        addJob(f, open)
        status(setRound(app, Some(f.admin), f, open, active = false))
        logged(open) === Seq("" -> None, RoundChanges.Path.StopDuringJob -> Some(true -> false))
      }
    }

    "warn of a saved start with no active juror, as of a start done now" in {
      testDbApp { implicit app =>
        val f = fixture()
        val stopped = round(f, 1, open = false)
        RoundUser.setActive(stopped.getId, f.juror.getId, active = false)
        sourceJob(f, stopped)
        val start = setRound(app, Some(f.admin), f, stopped, active = true)
        (flash(start).get("success") must beSome(startWith("Round “Round 1” will be started when its job ends"))) and
          (flash(start).get(RoundController.WarningFlash) must beSome(startWith("No juror can vote in round “Round 1”")))
      }
    }

    "stop a round at once while a reassign of it is queued, not yet holding it, and warn that the job may be refused" in {
      testDbApp { implicit app =>
        val f = fixture()
        val open = round(f, 1, open = true)
        // queued, never run here: no freeze yet
        JobJdbc.insert(NewJob(RoundRebalanceHandler.Kind, contestId = f.contest.id,
          subjectType = Some(RoundDistributionHandler.SubjectType), subjectId = open.id,
          dedupeKey = Some(RoundDistributionHandler.dedupeKey(open.getId)),
          params = Json.obj("from" -> f.juror.getId, "receivers" -> Seq(f.juror.getId))), owner = None)(AutoSession)
        val stop = setRound(app, Some(f.admin), f, open, active = false)
        status(stop)
        val start = setRound(app, Some(f.admin), f, open, active = true)
        status(start)
        (flash(stop).get(RoundController.WarningFlash) must beSome("A job of round “Round 1” is waiting to run (a juror's files are " +
          "being reassigned). If it needs a running round, it will be refused when it runs; retry it once the round is running.")) and
          (flash(stop).get("success") must beNone) and
          (logged(open) === Seq(RoundChanges.Path.Stop -> None, RoundChanges.Path.Start -> None)) and
          // a start says nothing of it
          (flash(start).get(RoundController.WarningFlash) must beNone) and (stored(open)._1 must beTrue)
      }
    }

    "say nothing of a queued add, a quorum change or a source apply, which take a stopped round" in {
      testDbApp { implicit app =>
        val f = fixture()
        val queued = Seq(
          Json.obj("add" -> f.juror.getId) -> RoundRebalanceHandler.Kind,
          Json.obj("action" -> RoundRebalanceHandler.Action.Quorum, "from" -> 0, "to" -> 1) -> RoundRebalanceHandler.Kind,
          Json.obj() -> RoundMembershipHandler.Kind)
        foreach(queued.zipWithIndex) { case ((params, kind), i) =>
          val r = round(f, i + 1, open = true)
          JobJdbc.insert(NewJob(kind, contestId = f.contest.id, subjectType = Some(RoundDistributionHandler.SubjectType),
            subjectId = r.id, dedupeKey = Some(RoundDistributionHandler.dedupeKey(r.getId)),
            params = params ++ Json.obj("roundId" -> r.getId)), owner = None)(AutoSession)
          val stop = setRound(app, Some(f.admin), f, r, active = false)
          (status(stop) === SEE_OTHER) and (flash(stop).get(RoundController.WarningFlash) aka kind must beNone) and
            (stored(r)._1 must beFalse)
        }
      }
    }

    "log nothing for a stop of a held round that stays stopped, and keep saying it stays stopped" in {
      testDbApp { implicit app =>
        val f = fixture()
        val stopped = round(f, 1, open = false)
        sourceJob(f, stopped)
        val before = stored(stopped)
        status(setRound(app, Some(f.admin), f, stopped, active = false))
        val html = roundsPage(app, f)
        (logged(stopped) must beEmpty) and (stored(stopped) === before) and
          (after(html, stopped) === "Will stay stopped when the job ends.")
      }
    }

    "read a stop saved during the job only from the contest's newest entries since the job was created" in {
      testDbApp { implicit app =>
        val f = fixture()
        val stopped = round(f, 1, open = false)
        val paths = Seq(RoundChanges.Path.StartDuringJob, RoundChanges.Path.StopDuringJob)
        def entry(path: String) = DB.localTx { implicit s =>
          ContestChangeJdbc.create(f.contest.id, None, f.admin.getId, ContestChangeJdbc.RoundChanged,
            detail = Json.obj("round" -> stopped.getId, "number" -> 1, "path" -> path))
        }
        // before the job: not read
        val early = entry(RoundChanges.Path.StopDuringJob)
        // the job created after it: its time a second back, rather than waiting for another millisecond
        DB.autoCommit { implicit s =>
          sql"UPDATE contest_change SET created_at = created_at - INTERVAL 1 SECOND WHERE id = $early".update()
        } === 1
        val job = sourceJob(f, stopped)
        def latest = ContestChangeJdbc.latestRoundPathsSinceJobs(f.contest.getId, Seq(stopped.getId -> job), paths).get(stopped.getId)
        val none = latest
        entry(RoundChanges.Path.StopDuringJob)
        val found = latest
        // then more of the contest's entries than it reads: its stop beyond them
        DB.localTx { implicit s =>
          (1 to ContestChangeJdbc.RecentEntries).foreach(_ => ContestChangeJdbc.create(f.contest.id, None, f.admin.getId,
            ContestChangeJdbc.RoundChanged, detail = Json.obj("round" -> 99, "number" -> 9, "path" -> RoundChanges.Path.Edit)))
        }
        (none must beNone) and (found must beSome(RoundChanges.Path.StopDuringJob)) and (latest must beNone)
      }
    }

    "take a stop of a round frozen only as a distribution's previous round, as before: saved for its release" in {
      testDbApp { implicit app =>
        val f = fixture()
        val previous = round(f, 1, open = true)
        DB.localTx { implicit s => Round.lock(Seq(previous.getId)); Round.freeze(Seq(previous.getId)) }
        val stop = setRound(app, Some(f.admin), f, previous, active = false)
        status(stop)
        val saved = stored(previous)
        DB.localTx { implicit s => Round.lock(Seq(previous.getId)); Round.release(Seq(previous.getId), close = false) }
        (status(stop) === SEE_OTHER) and (flash(stop).get("error") must beNone) and (flash(stop).get("success") must beNone) and
          (saved === ((false, 1, Some(false), Some(Round.Status.Paused)))) and
          (logged(previous) === Seq(RoundChanges.Path.Stop -> None)) and (stored(previous)._1 must beFalse)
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
