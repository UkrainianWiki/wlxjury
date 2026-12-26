package views
package site

import controllers.RoundList
import db.scalikejdbc.Round
import db.scalikejdbc.User
import testkit.ScopedDbSpec
import testkit.TestData._

/** What [[views.NavbarFacts.load]] reads for a page, on the database: each fact only where the navbar shows what reads
  * it (its gating), the round menu's facts also for a juror's bar that has a round menu (root who judges the round), the
  * organisers' facts only for the organisers' bar. How the navbar renders them is `NavbarMenusViewSpec`'s; that the pages
  * pass them, the page specs' (`NavbarMenusReadSpec`, `RoundTrackSpec`, `JurorConflictVotesSpec`).
  */
class NavbarFactsLoadSpec extends ScopedDbSpec {

  private case class Fixture(contestId: Long, closed: Round, open: Round, juror: User,
      rootJuror: User, organizer: User)

  /** A closed round and an open one; a juror of the closed one, and root with a jury membership judging both. */
  private def fixture(): Fixture = {
    val c = createContest()
    val closed = createRound(c, 1, "Closed", active = false)
    val open = createRound(c, 2, "Open")
    val juror = createUser("Juror", User.JURY_ROLE, c.id)
    val rootJuror = createUser("Root Juror", User.JURY_ROLE, c.id).copy(roles = Set(User.ROOT_ROLE, User.JURY_ROLE))
    val organizer = createUser("Org", "organizer", c.id)
    addJurors(closed, juror, rootJuror)
    addJurors(open, rootJuror)
    Fixture(c.getId, closed, open, juror, rootJuror, organizer)
  }

  "NavbarFacts.load" should {

    "read the round menu's facts for root's juror's bar, not the organisers' facts" in {
      val f = fixture()
      val rounds = Seq(f.closed, f.open)
      def load(asUserId: Long) = NavbarFacts.load(f.rootJuror, asUserId, Some(f.closed), rounds,
        Some(RoundList(f.closed, asUserId)), Some(f.contestId), None)
      val own = load(f.rootJuror.getId)
      val all = load(0)
      // the round menu's tracks on both; on all the votes, the open round they judge opens on their own votes
      (own.lineage must beSome) and (all.lineage must beSome) and
        (all.ownVotesOnlyRounds === Set(f.open.getId)) and (own.ownVotesOnlyRounds must beEmpty) and
        // the juror's bar: no organisers' bar, so neither others' votes nor the round's jurors are read
        (Seq(own, all).map(x => (x.othersVotesVisible, x.roundJurors)) === Seq((false, Nil), (false, Nil)))
    }

    "read the organisers' facts for an organizer on a juror's votes" in {
      val f = fixture()
      val facts = NavbarFacts.load(f.organizer, f.juror.getId, Some(f.closed), Seq(f.closed, f.open),
        Some(RoundList(f.closed, f.juror.getId)), Some(f.contestId), None)
      (facts.othersVotesVisible must beTrue) and
        (facts.roundJurors.map(_.getId) === Seq(f.juror.getId, f.rootJuror.getId)) and
        (facts.jurorRounds === Set(f.closed.getId)) and (facts.lineage must beSome)
    }

    "read the criterion of a round of one criterion, none of a round of two (the name beside the round's)" in {
      val f = fixture()
      def round(n: Long, criteria: Seq[Long]) = insertRound(Round(None, n, Some(s"Criteria $n"), f.contestId,
        rates = Round.ratesById(10), active = true, criterionIds = criteria))
      val one = round(3, Seq(1L))
      val two = round(4, Seq(1L, 2L))
      addJurors(one, f.juror)
      addJurors(two, f.juror)
      // a juror on their own list of the round, as its only round: the read this fact alone needs
      def load(r: Round) = NavbarFacts.load(f.juror, f.juror.getId, Some(r), Seq(r), Some(RoundList(r, f.juror.getId)),
        Some(f.contestId), None)
      (load(one).criterion.map(x => (x.id, x.messageKey)) must beSome((1L, "criterion.science"))) and
        (load(two).criterion must beNone)
    }

    "read the criterion only where the bar names it: the organisers' bar on all the votes, not their own page" in {
      val f = fixture()
      val one = insertRound(Round(None, 5, Some("Criteria 5"), f.contestId, rates = Round.ratesById(10),
        active = false, criterionIds = Seq(1L)))
      addJurors(one, f.juror)
      // all the jurors' votes: the organisers' bar, its round menu and the name beside it
      val all = NavbarFacts.load(f.organizer, 0, Some(one), Seq(one), Some(RoundList(one, 0)), Some(f.contestId), None)
      // their own page of the round without a list (its statistics): no round menu, no round's name, so no criterion
      val stat = NavbarFacts.load(f.organizer, f.organizer.getId, Some(one), Seq(one), None, Some(f.contestId), None)
      // all the votes of an open round they judge: the bar is read, but shows them no organisers' bar (their own
      // votes only), so neither the round menu nor the criterion
      val open = insertRound(Round(None, 6, Some("Criteria 6"), f.contestId, rates = Round.ratesById(10),
        active = true, criterionIds = Seq(1L)))
      addJurors(open, f.organizer)
      val judged =
        NavbarFacts.load(f.organizer, 0, Some(open), Seq(open), Some(RoundList(open, 0)), Some(f.contestId), None)
      (all.criterion.map(_.id) must beSome(1L)) and (stat.criterion must beNone) and
        (judged.othersVotesVisible must beFalse) and (judged.criterion must beNone)
    }

    "read nothing for a juror on their own list of their one round, nor signed out" in {
      val f = fixture()
      (NavbarFacts.load(f.juror, f.juror.getId, Some(f.closed), Seq(f.closed),
        Some(RoundList(f.closed, f.juror.getId)), Some(f.contestId), None) === NavbarFacts.Empty) and
        (NavbarFacts.load(null, 0, None, Nil, None, Some(f.contestId), None) === NavbarFacts.Empty)
    }
  }
}
