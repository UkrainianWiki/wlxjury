package controllers

import db.scalikejdbc._
import flow.{Phase, RoundFacts, Viewer}
import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAll, BeforeEach}
import scalikejdbc._
import services.distribution.{RoundMembershipHandler, RoundRebalanceHandler, RoundReassign}
import services.series.{ContestSeries, SeriesAdmins}

/** Who a session's user is to a round (`flow.Viewer`), decided in the round's own contest whatever contest the
  * session is in, and the facts `flow.RoundActions` asks for beside the round's phase. Neither adds a permission:
  * each is read from the function the pages use today.
  */
class RoundViewersSpec extends Specification with TestDb with RoundPhaseFixtures with BeforeAll with BeforeEach {

  sequential

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()

  private def viewer(c: PhaseContest, user: User, round: Round) = RoundViewers.of(sessionOf(user, c.id), round)
  private def facts(c: PhaseContest, user: User, round: Round)  = RoundActionFacts.read(sessionOf(user, c.id), round)
  private def member(user: User, c: PhaseContest, role: String): Unit =
    UserContestJdbc.createMembership(user.getId, c.id, role)

  "a user's viewer" should {
    "be their role in the round's contest: root, an admin (one who judges it too), an organizer, a juror of the round" in {
      val c = phaseContest()
      val r = roundIn(c, Phase.Open)
      Seq(c.root, c.admin, c.adminJuror, c.organizer, c.jurors.head).map(viewer(c, _, r)) must_==
        Seq(Some(Viewer.Root), Some(Viewer.Admin), Some(Viewer.Admin), Some(Viewer.Organizer), Some(Viewer.Juror))
    }
    "be the same in every phase for those who administer it" in {
      val c = phaseContest()
      Phase.all.map(p => viewer(c, c.admin, roundIn(c, p))).distinct must_== Seq(Some(Viewer.Admin))
    }
    "be none for a juror of the contest who does not judge the round" in {
      val c = phaseContest()
      val r = roundIn(c, Phase.Open)
      val third = User.create(User("third@example.com", "third@example.com", None, Set("jury"), Some("hash"), c.contest.id))
      viewer(c, third, r) must beNone
    }
    "be none for an admin, an organizer and a juror of another contest" in {
      val c     = phaseContest()
      val other = phaseContest("WLE", "Nepal")
      val r     = roundIn(c, Phase.Open)
      Seq(other.admin, other.organizer, other.jurors.head).map(u => RoundViewers.of(sessionOf(u, other.id), r)) must_==
        Seq(None, None, None)
    }
    "be none for a member whose membership of the round's contest is inactive, an admin elsewhere" in {
      val c     = phaseContest()
      val other = phaseContest("WLE", "Nepal")
      val r     = roundIn(c, Phase.Open)
      member(other.admin, c, User.NO_ROLE)
      Seq(c.id, other.id).map(session => RoundViewers.of(sessionOf(other.admin, session), r)) must_== Seq(None, None)
    }
    "be decided in the round's contest, whatever contest the session is in" in {
      val c     = phaseContest()
      val other = phaseContest("WLE", "Nepal")
      val r     = roundIn(c, Phase.Open)
      // an admin here who is a juror there, their session there: still this round's admin
      member(c.admin, other, "jury")
      val there = sessionOf(c.admin, other.id)
      there.contestId must beSome(other.id)
      RoundViewers.of(there, r) must beSome(Viewer.Admin: Viewer)
      // an admin there who is a juror of this contest, not of the round: their role there gives nothing here
      member(other.admin, c, "jury")
      RoundViewers.of(sessionOf(other.admin, other.id), r) must beNone
      // an organizer there who is an organizer here too, their session there: this round's organizer
      member(other.organizer, c, "organizer")
      RoundViewers.of(sessionOf(other.organizer, other.id), r) must beSome(Viewer.Organizer: Viewer)
    }
    "be none for a juror of the round whose membership of its contest is no longer a juror's, and a paused juror's still" in {
      val c = phaseContest()
      val r = roundIn(c, Phase.Open)
      val Seq(first, second) = c.jurors
      DB.autoCommit { implicit s =>
        sql"UPDATE user_contest SET role = ${User.NO_ROLE} WHERE user_id = ${first.getId} AND contest_id = ${c.id}".update()
        sql"UPDATE round_user SET active = FALSE WHERE round_id = ${r.getId} AND user_id = ${second.getId}".update()
      }
      viewer(c, first, r) must beNone
      // paused on the round: still its juror to the model (what a paused juror may open is the galleries' rule)
      viewer(c, second, r) must beSome(Viewer.Juror: Viewer)
    }
    "be a series admin's only as an action that opts in to derived roles sees them, and nothing outside the grant's reach" in {
      val c     = phaseContest()
      val other = phaseContest("WLE", "Nepal")
      val r     = roundIn(c, Phase.Open)
      def series(project: String, country: String, of: PhaseContest) = {
        val id = ContestSeries.createSeriesTx(s"$project in $country", Some(project.toLowerCase), Some(country), None, c.root.getId).toOption.get
        ContestSeries.setSeries(of.id, Some(id), c.root.getId, None) must beRight
        id
      }
      def seriesAdmin(email: String, of: PhaseContest, seriesId: Long) = {
        val u = User.create(User(email, email, None, Set("organizer"), Some("hash"), of.contest.id))
        SeriesAdmins.grant(c.root, seriesId, u.getId, None, None) must beRight
        UserContestJdbc.delete(u.getId, of.id)
        u
      }
      val here  = seriesAdmin("series.here@example.com", c, series("WLM", "Ukraine", c))
      val there = seriesAdmin("series.there@example.com", other, series("WLE", "Nepal", other))
      val raw   = sessionOf(here, c.id)
      // the session's user as it is: no real role; as the round pages' actions see it (derived = true): an admin
      RoundViewers.of(raw, r) must beNone
      RoundViewers.of(Secured.withDerivedRoles(raw), r) must beSome(Viewer.Admin: Viewer)
      RoundActionFacts.read(Secured.withDerivedRoles(raw), r).realAdmin must_== Secured.realAdminOf(raw, Some(c.id))
      // a grant of another series reaches nothing here, opted in or not
      Seq(sessionOf(there, other.id), Secured.withDerivedRoles(sessionOf(there, other.id))).map(RoundViewers.of(_, r)) must_==
        Seq(None, None)
    }
    "be none in a retired contest for its members, and root's still" in {
      val c = phaseContest()
      val r = roundIn(c, Phase.Stopped)
      DB.autoCommit(implicit s => sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = ${c.id}".update())
      Seq(c.admin, c.organizer, c.jurors.head, c.root).map(viewer(c, _, r)) must_== Seq(None, None, None, Some(Viewer.Root))
    }
  }

  "the facts of a viewer and a round" should {
    "be the favourable ones for an admin of a plain open round" in {
      val c    = phaseContest()
      val r    = roundIn(c, Phase.Open)
      val read = facts(c, c.admin, r)
      read.copy(hasVotes = false, reassignable = true) must_== RoundFacts(inReview = false)
      read.reassignable must_== RoundReassign.reassignableJurors(r).nonEmpty
    }
    "be the same for one who judges the open round as for one who does not, an admin or root (the maintainer, 2026-12-10), while the own-votes rule still holds for them: an admin, root or an organizer alike" in {
      val c = phaseContest()
      val r = roundIn(c, Phase.Open)
      r.addUsers(Seq(RoundUser(r.getId, c.root.getId, "jury", active = true), RoundUser(r.getId, c.organizer.getId, "jury", active = true)))
      def ownOnly(u: User) = !services.GalleryService.othersVotesVisible(Secured.inContest(sessionOf(u, c.id), c.id), r)
      (facts(c, c.adminJuror, r).copy(realAdmin = true) must_== facts(c, c.admin, r)) and
        (Seq(c.adminJuror, c.root, c.organizer, c.admin).map(ownOnly) must_== Seq(true, true, true, false))
    }
    "keep the own-votes rule only while the round is open, also while a job holds it open" in {
      val c = phaseContest()
      def ownOnly(r: Round) = !services.GalleryService.othersVotesVisible(Secured.inContest(sessionOf(c.adminJuror, c.id), c.id), r)
      Seq(Phase.Stopped, Phase.HeldStopped, Phase.HeldOpen).map(p => ownOnly(roundIn(c, p))) must_== Seq(false, false, true)
    }
    "say a round held in review, also while a job matches its files or gives them out" in {
      val c = phaseContest()
      Seq(Phase.Ready, Phase.Matching, Phase.Distributing, Phase.CreationFailed, Phase.Open)
        .map(p => facts(c, c.admin, roundIn(c, p)).inReview) must_== Seq(true, true, true, false, false)
    }
    "say an admin by a real row, and one by a role without reach" in {
      val c = phaseContest()
      val r = roundIn(c, Phase.Open)
      facts(c, c.admin, r).realAdmin must beTrue
      facts(c, c.organizer, r).realAdmin must beFalse
    }
    "say a retired contest, a round with no jurors' rows, and a job on the round's key" in {
      val c = phaseContest()
      val r = roundIn(c, Phase.Stopped)
      val session = sessionOf(c.admin, c.id)
      job(c, r, RoundRebalanceHandler.Kind, None, "add" -> c.jurors.head.getId)
      RoundActionFacts.read(session, r).busy must beTrue
      DB.autoCommit { implicit s =>
        sql"DELETE FROM job".update()
        sql"DELETE FROM round_user WHERE round_id = ${r.getId}".update()
        sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = ${c.id}".update()
      }
      val read = RoundActionFacts.read(session, r)
      // a round from before its jurors' rows still has jurors: those with votes in it (User.findRoundJurors)
      (read.busy, read.legacy, read.contestRetired, read.hasJurors) must_== ((false, true, true, true))
    }
    "say a change half applied, with the refusal's key, which root may abandon" in {
      val c = phaseContest()
      val r = roundIn(c, Phase.Stopped)
      job(c, r, RoundMembershipHandler.Kind, Some("failed"), "roundId" -> r.getId)
      DB.autoCommit(implicit s => sql"""UPDATE job SET state = '{"phase": "remove", "committed": true}' WHERE kind = ${RoundMembershipHandler.Kind}""".update())
      val read = facts(c, c.root, r)
      read.halfApplied must beSome(RoundMembershipHandler.HalfAppliedKey)
      read.abandonable must beTrue
      facts(c, c.root, roundIn(c, Phase.Stopped)).copy(hasVotes = false, reassignable = true) must_== RoundFacts(inReview = false)
    }
    "say what a creation that stopped needs: its jurors, whether it was to be held in review, a re-apply cancelled" in {
      val c = phaseContest()
      val cancelled = facts(c, c.admin, roundIn(c, Phase.CreationCancelled))
      (cancelled.hasJurors, cancelled.reviewFirst) must_== ((false, true))
      facts(c, c.admin, roundIn(c, Phase.Unfinished)).reapplyCancelled must beFalse
      val r = roundIn(c, Phase.Ready)
      job(c, r, services.distribution.RoundDistributionHandler.Kind, Some("cancelled"),
        "mode" -> services.distribution.RoundDistributionHandler.Mode.Fill, "fromReview" -> true, "reapply" -> true)
      facts(c, c.admin, r).reapplyCancelled must beTrue
      facts(c, c.admin, r).hasVotes must beFalse
    }
  }
}
