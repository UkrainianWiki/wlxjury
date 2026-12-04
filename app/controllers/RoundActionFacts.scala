package controllers

import db.scalikejdbc.{ContestJuryJdbc, Round, RoundImageJdbc, User}
import flow.RoundFacts
import scalikejdbc.{AutoSession, DBSession}
import services.RoundService
import services.distribution._
import services.jobs.JobJdbc

/** What `flow.RoundActions` asks for beside a round's phase and the viewer (`flow.RoundFacts`), each read from the
  * function the pages and the POSTs use today; plain reads. Read by specs only so far
  * (docs/plans/2026-12-04-round-actions-core.md): no page asks for it yet.
  */
object RoundActionFacts {

  def read(sessionUser: User, round: Round)(implicit session: DBSession = AutoSession): RoundFacts = {
    val id           = round.getId
    val user         = Secured.inContest(sessionUser, round.contestId)
    val distribution = JobJdbc.latestBySubjects(RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType, Seq(id)).get(id)
    RoundFacts(
      contestRetired = ContestJuryJdbc.findById(round.contestId).exists(_.retired),
      legacy = !RoundRebalanceHandler.hasRoundUsers(id),
      busy = JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(id)).isDefined,
      halfApplied = RoundJobGate.halfApplied(id).map(RoundJobGate.keyOf),
      realAdmin = Secured.realAdminOf(sessionUser, Some(round.contestId)),
      hasJurors = User.findRoundJurors(id).nonEmpty,
      reviewFirst = RoundStartBlock.reviewFirst(distribution),
      reapplyCancelled = RoundStartBlock.of(round).contains(RoundStartBlock.ReapplyCancelled),
      hasVotes = RoundImageJdbc.hasVotes(id),
      reassignable = RoundReassign.reassignableJurors(round).nonEmpty,
      abandonable = RoundStartBlock.latestJobs(Seq(id)).get(id).exists(RoundJobGate.abandonOffered),
      // may see its organizer info, and does not see the other jurors' votes: judges it while it is open (the
      // conflict-of-interest rule, read where the jurors per file read it)
      ownVotesOnly = user.canViewOrgInfo(round) && !RoundQuorumController.mayPreview(sessionUser, round),
      failedListCreation = RoundService.failedListCreation(round)
    )
  }
}
