package controllers
package round.jurors

import controllers.round.jurors.RoundJurorChangesFixture.{entries, fixture, line}
import db.scalikejdbc._
import scalikejdbc.{AutoSession, DBSession}
import services.TestRoundServices
import testkit.TestData
import testkit.TestData.addContestFiles
import testkit.{LogCapture, ScopedDbSpec, Unique}
import ua.org.wikimedia.wlx.jury._

/** A round closed by creating the next round, or stopped through `setCurrentRound`, by an account that judges it,
  * without the Play app: a `contest_change` entry of the round's kind and a WARN line on `security.authz` (ids only);
  * none when an admin who doesn't judge the round does the same. The examples that post a start or stop or render the
  * round's statistics stay in [[RoundJurorChangesSpec]].
  */
class RoundJurorChangesDbSpec extends ScopedDbSpec {
  "a round's open state changed by a juror of it" should {

    "be logged when they close it by creating the next round, and not when an admin who doesn't judge it does" in {
      val f = fixture()
      val service = TestRoundServices.roundService()
      def next(name: String, by: User) = {
        val r = Round(None, 0, Some(name), f.contest.getId, distribution = 0, active = true,
          previous = Some(f.round.getId.toString))
        service.submit(r, Seq(f.juror.getId), createdBy = Some(by.getId), review = false).round
      }
      val (created, logs) =
        LogCapture.ids(contests = f.contest.id, rounds = f.round.id)("security.authz")(next("R2", f.adminJ))
      val closed = roundDao.findById(f.round.getId).map(_.active)
      TestData.setRoundActive(f.round.getId, active = true)
      val (_, otherLogs) =
        LogCapture.ids(contests = f.contest.id, rounds = f.round.id)("security.authz")(next("R3", f.admin))
      (closed === Some(false)) and
        (entries(f).map(e =>
          (e.kind, e.actorId, (e.detail \ "byRound").asOpt[Long], (e.detail \ "byRoundNumber").asOpt[Long])) ===
          Seq((ContestChangeJdbc.RoundJurorClosed, f.adminJ.getId, created.id,
            roundDao.findById(created.getId).map(_.number)))) and
        (logs("security.authz") === Seq(line(ContestChangeJdbc.RoundJurorClosed, f.adminJ, f, created.id))) and
        (roundDao.findById(f.round.getId).map(_.active) === Some(false)) and
        (otherLogs("security.authz") must beEmpty)
    }

    "be logged when a juror stops a previous round through setCurrentRound, and not for an admin who doesn't judge it" in {
      val f = fixture()
      val service = TestRoundServices.roundService()
      val other = TestData.insertRound(
        Round(None, 2, Some("R2"), contestId = f.contest.getId, rates = Round.binaryRound, active = false))
      val (_, logs) =
        LogCapture.ids(contests = f.contest.id, rounds = f.round.id)("security.authz")(
          service.setCurrentRound(Seq(f.round.getId), other, f.adminJ.id))
      val stopped = roundDao.findById(f.round.getId).map(_.active)
      TestData.setRoundActive(f.round.getId, active = true)
      val (_, otherLogs) =
        LogCapture.ids(contests = f.contest.id, rounds = f.round.id)("security.authz")(
          service.setCurrentRound(Seq(f.round.getId), other, f.admin.id)
        )
      (stopped === Some(false)) and
        (entries(f).map(e => (e.kind, e.actorId)) === Seq((ContestChangeJdbc.RoundJurorStopped, f.adminJ.getId))) and
        (logs("security.authz") === Seq(line(ContestChangeJdbc.RoundJurorStopped, f.adminJ, f))) and
        (roundDao.findById(f.round.getId).map(_.active) === Some(false)) and
        (otherLogs("security.authz") must beEmpty)
    }
  }
}

/** The contest, round and accounts of [[RoundJurorChangesSpec]] and [[RoundJurorChangesDbSpec]], and what they read. */
private[jurors] object RoundJurorChangesFixture extends TestDb {

  /** The auto session of the fixture's reads and writes outside a transaction (the test bases' `s`). */
  private implicit val s: DBSession = AutoSession

  case class Fixture(contest: ContestJury, round: Round, adminJ: User, admin: User, juror: User)

  /** An open binary round R with 20 files, judged by a juror and an admin of the contest
    * (`adminJ`); another admin who doesn't judge it.
    */
  def fixture(): Fixture = {
    val c = newContest()
    val images = Unique.pageIds(20).map(i => Image(i, s"File:Image$i.jpg", None, None, 640, 480, None))
    addContestFiles(c.getId, images)
    def user(name: String, role: String) =
      TestData.createAccount(
        User(name, Unique.email(name.toLowerCase.replace(" ", "")), None, Set(role), contestId = c.id))
    val juror = user("Juror One", "jury")
    val adminJ = user("Admin Juror", "admin")
    val admin = user("Admin Only", "admin")
    val round =
      TestData.insertRound(Round(None, 1, Some("R"), contestId = c.getId, rates = Round.binaryRound, active = true))
    TestData.addRoundUsers(round, Seq(juror, adminJ).map(j => RoundUser(round.getId, j.getId, "jury", active = true)))
    TestData.insertVotes(for (j <- Seq(juror, adminJ); image <- images) yield Vote(image, j, round, rate = 1))
    Fixture(contestDao.findById(c.getId).get, round, adminJ, admin, juror)
  }

  // the juror entries only: a start or stop by an admin who doesn't judge the round is a settings
  // entry (RoundChanges, RoundChangesServiceSpec)
  def entries(f: Fixture) = ContestChangeJdbc.findByRound(f.contest.getId, f.round.getId, 10).reverse
    .filter(c => ContestChangeJdbc.RoundJurorKinds.contains(c.kind))

  def line(kind: String, by: User, f: Fixture, byRound: Option[Long] = None) =
    s"juror_round_change kind=$kind accountId=${by.getId} contestId=${f.contest.getId} roundId=${f.round.getId}" +
      byRound.fold("")(id => s" byRoundId=$id")
}
