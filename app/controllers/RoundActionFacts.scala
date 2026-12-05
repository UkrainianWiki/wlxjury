package controllers

import db.scalikejdbc.{ContestJuryJdbc, Round, RoundImageJdbc, User}
import flow.RoundFacts
import scalikejdbc.{AutoSession, DBSession}
import services.RoundService
import services.distribution._
import services.jobs.JobJdbc

/** What `flow.RoundActions` asks for beside a round's phase and the viewer (`flow.RoundFacts`), each read from the
  * function the pages and the POSTs use today; plain reads, each on its own connection (the `session` reaches only
  * some of them: not for a decision under the round's lock as it is). Read by "Jurors and voting" ([[RoundJurorsPage]])
  * and by specs (docs/plans/2026-12-04-round-actions-core.md).
  *
  * `sessionUser`: as for [[RoundViewers.of]], the user as the calling action sees them. It answers for anybody and
  * checks nothing: call it for a user [[RoundViewers.of]] gives a viewer. About twenty queries for a round: for one
  * round's page, not for each row of a list.
  */
object RoundActionFacts {

  /** `sessionUser` judges `round` while it is open (`RoundFacts.ownVotesOnly`): may see its organizer info, and does not
    * see the other jurors' votes (the conflict-of-interest rule, read where the jurors per file read it). Plain reads,
    * each on its own connection; the Rating section's save reads it again under the round's lock.
    */
  def ownVotesOnly(sessionUser: User, round: Round): Boolean =
    Secured.inContest(sessionUser, round.contestId).canViewOrgInfo(round) && !RoundQuorumController.mayPreview(sessionUser, round)

  def read(sessionUser: User, round: Round)(implicit session: DBSession = AutoSession): RoundFacts = {
    val id           = round.getId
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
      ownVotesOnly = ownVotesOnly(sessionUser, round),
      failedListCreation = RoundService.failedListCreation(round),
      inReview = round.inReview,
      // the rating's rule reads these two with the facts above (RoundService.ratingChangeRefusal, by the same functions)
      votesCast = RoundService.votesCast(round),
      takenByLaterRound = RoundService.takenByLaterRound(round)
    )
  }
}
