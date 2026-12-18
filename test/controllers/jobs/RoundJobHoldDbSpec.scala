package controllers
package jobs

import controllers.jobs.RoundJobHoldFixture.{fixture, round, sourceJob}
import db.scalikejdbc._
import org.intracer.wmua.ContestJury
import play.api.libs.json.{JsObject, Json}
import scalikejdbc._
import services.distribution.{RoundDistributionHandler, RoundMembershipHandler}
import services.jobs.{JobJdbc, NewJob}
import testkit.DbSpec
import testkit.TestData

/** A round held by a job of its own on the database, without the Play app: the start or stop saved during the job, as
  * read from the contest's change log. The examples that render the Rounds page or post a start or stop stay in
  * [[RoundJobHoldSpec]].
  */
class RoundJobHoldDbSpec extends DbSpec {

  "a start or stop of a held round [F11]" should {

    "read a stop saved during the job only from the contest's newest entries since the job was created" in {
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
      def latest =
        ContestChangeJdbc.latestRoundPathsSinceJobs(f.contest.getId, Seq(stopped.getId -> job), paths).get(stopped.getId)
      val none = latest
      entry(RoundChanges.Path.StopDuringJob)
      val found = latest
      // then more of the contest's entries than it reads: its stop beyond them
      DB.localTx { implicit s =>
        (1 to ContestChangeJdbc.RecentEntries).foreach(_ =>
          ContestChangeJdbc.create(f.contest.id, None, f.admin.getId,
            ContestChangeJdbc.RoundChanged,
            detail = Json.obj("round" -> 99, "number" -> 9, "path" -> RoundChanges.Path.Edit)))
      }
      (none must beNone) and (found must beSome(RoundChanges.Path.StopDuringJob)) and (latest must beNone)
    }
  }
}

/** The contest, its accounts, rounds and holding jobs of [[RoundJobHoldSpec]] and [[RoundJobHoldDbSpec]]. */
private[jobs] object RoundJobHoldFixture extends TestDb {

  case class Fixture(contest: ContestJury, admin: User, organizer: User, juror: User, adminB: User,
      inactive: User)

  def fixture(): Fixture = {
    val contest = contestDao.create(None, "Wiki Loves Earth", 2026, "Ukraine")
    val other = contestDao.create(None, "Wiki Loves Earth", 2026, "Nepal")
    def user(name: String, role: String, c: ContestJury) =
      TestData.createAccount(User(name, s"${name.toLowerCase}@example.com", None, Set(role), contestId = c.id))
    val admin = user("Admin", "admin", contest)
    val organizer = user("Org", "organizer", contest)
    val juror = user("Juror", "jury", contest)
    val adminB = user("AdminB", "admin", other)
    // an admin of the other contest whose membership in this one is inactive (no role)
    val inactive = user("Inactive", "admin", other)
    TestData.addMembership(inactive.getId, contest.getId, User.NO_ROLE)
    Fixture(contest, admin, organizer, juror, adminB, inactive)
  }

  /** A distributed round, open or stopped, with the fixture's juror. */
  def round(f: Fixture, number: Int, open: Boolean): Round = {
    val r = roundDao.create(Round(None, number, Some(s"Round $number"), f.contest.getId, active = open,
      status = Some(if (open) Round.Status.Active else Round.Status.Paused)))
    TestData.addRoundUsers(r, Seq(RoundUser(r.getId, f.juror.getId, "jury", active = true)))
    r
  }

  /** A queued job of `kind` holding the round's key (never run here), and the round frozen by it, as its first
    * step leaves it.
    */
  def hold(f: Fixture, r: Round, kind: String, params: JsObject): Long = {
    val id = JobJdbc.insert(
      NewJob(kind, contestId = f.contest.id, subjectType = Some(RoundDistributionHandler.SubjectType),
        subjectId = r.id, dedupeKey = Some(RoundDistributionHandler.dedupeKey(r.getId)), params = params,
        createdBy = f.admin.id),
      owner = None)(AutoSession)
    DB.localTx { implicit s => Round.lock(Seq(r.getId)); Round.freeze(Seq(r.getId)) }
    id
  }

  def sourceJob(f: Fixture, r: Round) = hold(f, r, RoundMembershipHandler.Kind, Json.obj("roundId" -> r.getId))
}
