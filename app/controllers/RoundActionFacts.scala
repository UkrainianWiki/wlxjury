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
    ownVotesOnly(sessionUser, round, RoundQuorumController.mayPreview(sessionUser, round))

  /** [[ownVotesOnly]], with the rule's answer for `sessionUser` in the round's contest (`othersVisible`,
    * GalleryService.othersVotesVisible) as the caller asked it already: no statement.
    */
  private def ownVotesOnly(sessionUser: User, round: Round, othersVisible: Boolean): Boolean =
    Secured.inContest(sessionUser, round.contestId).canViewOrgInfo(round) && !othersVisible

  /** Only what the round's header's three buttons look at in `flow.RoundActions` where the header shows them (a round
    * given out or held, [[RoundHeader.StartStopPhases]]): Start or Stop, its contest retired (`contestRetired`); root's
    * abandon, the round's latest job one that may be abandoned (`abandonable`, read with the phase); root's release, no
    * fact. Every other fact keeps its default: the header's answers are [[read]]'s for those three
    * (`RoundHeaderSpec` holds them so), for one statement instead of about twenty.
    */
  def forHeader(round: Round, latestJob: Option[services.jobs.Job])(implicit session: DBSession): RoundFacts =
    ContestJuryJdbc.findById(round.contestId).fold(RoundFacts(abandonable = latestJob.exists(RoundJobGate.abandonOffered)))(
      forHeader(_, latestJob))

  /** [[forHeader]], with the round's contest as the page read it already: no statement. */
  def forHeader(contest: org.intracer.wmua.ContestJury, latestJob: Option[services.jobs.Job]): RoundFacts =
    RoundFacts(contestRetired = contest.retired, abandonable = latestJob.exists(RoundJobGate.abandonOffered))

  /** `facts` (the header's, [[forHeader]]) with what Disqualify and Requalify look at in
    * `flow.RoundActions` beside the phase (`coi-disqualify`, `coi-requalify`: RoundConflictsHandler.refusal's order): a job on the
    * round's key (`busy`) and a change half applied (`halfApplied`), read as [[read]] reads them, two statements; in an
    * open round (`phase`) also whether `sessionUser` judges it (`ownVotesOnly`, [[ownVotesOnly]]: two more), whom the
    * two actions refuse there (part 3 of docs/plans/2026-12-06-disqualify-open-round.md). For Matching files'
    * Disqualified tab, which reads them where the header reads its facts.
    */
  def withConflicts(sessionUser: User, round: Round, phase: flow.Phase, facts: RoundFacts)(implicit session: DBSession): RoundFacts =
    facts.copy(
      busy = JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(round.getId)).isDefined,
      halfApplied = RoundJobGate.halfApplied(round.getId).map(RoundJobGate.keyOf),
      ownVotesOnly = phase == flow.Phase.Open && ownVotesOnly(sessionUser, round))

  def read(sessionUser: User, round: Round)(implicit session: DBSession = AutoSession): RoundFacts = {
    val byKind = RoundStartBlock.latestByKind(round.id.toSeq)
    read(sessionUser, round, RoundStartBlock.latestOf(byKind).get(round.getId),
      byKind.get(RoundDistributionHandler.Kind).flatMap(_.get(round.getId)))
  }

  /** [[read]], with the round's latest job ([[RoundStartBlock.latestJobs]]) and its latest distribution job as the
    * caller read them already ([[RoundPhases.reading]]): not read again.
    */
  def read(sessionUser: User, round: Round, latestJob: Option[services.jobs.Job], distribution: Option[services.jobs.Job])(
      implicit session: DBSession): RoundFacts =
    readFacts(sessionUser, round, latestJob, distribution, None)

  /** [[read]], with the rule's answer (`othersVisible`, GalleryService.othersVotesVisible for `sessionUser` in the
    * round's contest) as the caller's own value (Jurors and voting's reading, which shows the jurors' table by the same
    * value): `ownVotesOnly` from it, not asked a second time. By name: it is asked where [[readFacts]] asks the rule,
    * after the facts that tell of a vote.
    */
  private[controllers] def read(sessionUser: User, round: Round, latestJob: Option[services.jobs.Job],
      distribution: Option[services.jobs.Job], othersVisible: => Boolean)(implicit session: DBSession): RoundFacts =
    readFacts(sessionUser, round, latestJob, distribution, Some(() => othersVisible))

  /** The facts, the rule asked last: `ownVotesOnly` after every fact that tells of a vote (`hasVotes`, `votesCast`), so
    * that a round opened and voted on while the facts were being read is its juror's own-votes round, never one whose
    * facts say "a vote is cast" to an admin who judges it (plain reads: nothing else orders them).
    */
  private def readFacts(sessionUser: User, round: Round, latestJob: Option[services.jobs.Job],
      distribution: Option[services.jobs.Job], othersVisible: Option[() => Boolean])(implicit session: DBSession): RoundFacts = {
    val id           = round.getId
    val facts = RoundFacts(
      contestRetired = ContestJuryJdbc.findById(round.contestId).exists(_.retired),
      legacy = !RoundRebalanceHandler.hasRoundUsers(id),
      busy = JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(id)).isDefined,
      halfApplied = RoundJobGate.halfApplied(id).map(RoundJobGate.keyOf),
      realAdmin = Secured.realAdminOf(sessionUser, Some(round.contestId)),
      hasJurors = User.findRoundJurors(id).nonEmpty,
      reviewFirst = RoundStartBlock.reviewFirst(distribution),
      reapplyCancelled = RoundStartBlock.of(round, latestJob).contains(RoundStartBlock.ReapplyCancelled),
      hasVotes = RoundImageJdbc.hasVotes(id),
      reassignable = RoundReassign.reassignableJurors(round).nonEmpty,
      abandonable = latestJob.exists(RoundJobGate.abandonOffered),
      failedListCreation = RoundService.failedListCreation(round),
      inReview = round.inReview,
      // the rating's rule reads these two with the facts above (RoundService.ratingChangeRefusal, by the same functions)
      votesCast = RoundService.votesCast(round),
      takenByLaterRound = RoundService.takenByLaterRound(round),
      // the conflicts' own Save refuses only the box's tick (RoundActions.coiSave)
      coiLeftOut = round.excludeCoi
    )
    facts.copy(ownVotesOnly =
      othersVisible.fold(ownVotesOnly(sessionUser, round))(visible => ownVotesOnly(sessionUser, round, visible())))
  }
}
