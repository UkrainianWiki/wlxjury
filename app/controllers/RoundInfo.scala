package controllers

import db.scalikejdbc.{ContestJuryJdbc, Round, RoundChanges, RoundCriterion, RoundImageJdbc, RoundUser, User}
import org.intracer.wmua.Criterion
import play.api.i18n.Messages
import play.api.mvc.RequestHeader
import services.RoundService
import services.distribution.RoundSourceSnapshot

/** What Round info shows of a round, read in plain reads (never in a transaction: [[RoundEditState.load]]): since design
  * D's step 5 (task B2 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md) File rules' content at
  * `…/rounds/{id}/rules` ([[RoundController.rules]]) for those who see the round's organizer info but do not
  * administer it (an organizer), the settings read only, no Edit link and no reason (those who administer the round get
  * the round form there). Task B3 makes File rules' sections of it for everyone and removes this page.
  *
  * @param rounds      the round's contest's rounds (the tabs, the previous rounds' names, the track)
  * @param edit        which settings can change now, and why not: the round form's own state (the rows a rating shows)
  * @param filter      the Rounds page's filter (Status, Type, Order, Track), kept by the tabs and the links
  * @param source      the round's file source in one line ([[RoundSourceSnapshot.Summary]])
  * @param criteria    a rated round's criteria, by name
  * @param jurors      the number of the round's jurors (their names are on the statistics): its `round_user` rows,
  *                    else, for a round from before them, those with votes in it (as [[User.distributionJurors]])
  * @param visible     the contest's rounds the viewer may see (the tabs, the Status, Type and Order menus)
  * @param snapshot    the round's settings as the change log stores them, its criteria by name in the viewer's
  *                    language ([[views.RoundInfoRows.snapshot]])
  * @param header      the round's header and menu (round/menu, design D step 3, part 2), File rules marked as the
  *                    page's own tab ([[RoundOrigin.Rules]]); for the user the action's builder passes
  */
final case class RoundInfo(
    round: Round,
    rounds: Seq[Round],
    edit: RoundEditState,
    lineage: Option[services.RoundLineage.Lineage],
    filter: RoundsFilter,
    source: Option[RoundSourceSnapshot.Summary],
    criteria: Seq[Criterion],
    jurors: Int,
    visible: Seq[Round],
    snapshot: RoundChanges.Snapshot,
    /** Its files by their state in the round (`round_image`: in, dq, deleted), the Files group's count (the maintainer,
      * 2026-12-02: the page said nothing about how many files the round has).
      */
    files: Map[String, Int] = Map.empty,
    /** Its files being searched now: the count of before is not shown. */
    searching: Boolean = false,
    header: Option[RoundHeader] = None,
    /** Frozen for another round's job, or left frozen: the header's state says who holds it, not whether it is open, so
      * the page says Active or Inactive beside its type (fix round 1 of design D, step 3, part 2).
      */
    frozen: Boolean = false
) {

  /** The round tabs' rounds: those the filter keeps, and this round, in the filter's order (as the statistics). */
  lazy val listed: Seq[Round] = filter.sort(visible.filter(r => filter.matches(r) || r.id == round.id))

  /** The round's previous rounds (the source's and the vote filters'), in the order stored, those still there. */
  def previous: Seq[Round] = round.previousIds.flatMap(p => rounds.find(_.id.contains(p)))

  /** The rounds whose files it leaves out ("Leave out files in rounds", V95), those still there. */
  def excluded: Seq[Round] = round.excludeRounds.flatMap(p => rounds.find(_.id.contains(p)))
}

object RoundInfo {

  /** The round form's sections a link may open (`?section=`): the filters (`files`), the criteria (`rating`). */
  val Sections: Set[String] = Set("files", "rating")

  /** `sessionUser`: the session's user, whose checks [[RoundEditState.load]] makes in the round's contest itself;
    * `user`: the same user in the round's contest.
    */
  def load(sessionUser: User, user: User, round: Round, criteriaEnabled: Boolean)(implicit request: RequestHeader, messages: Messages): RoundInfo = {
    val rounds = Round.findByContest(round.contestId)
    // the contest, read once: the tracks, and the facts of the header's buttons
    val contest = ContestJuryJdbc.findById(round.contestId)
    val lineage = contest.map(services.RoundLineage.of(rounds, _))
    val filter = lineage.fold(RoundsFilter.fromRequest(request))(RoundsFilter.fromRequest(request).withLineage(_))
    val criteria = if (round.isRated) RoundCriterion.ofRound(round.getId) else Nil
    // who the viewer is to the round, read once for the user the action's builder passes: the header's tabs and buttons
    val viewer = RoundViewers.of(sessionUser, round)
    val roundUsers = RoundUser.byRoundId(round.getId).map(_.userId).distinct.size
    val files = RoundImageJdbc.statusCounts(round.getId)
    val filesIn = files.getOrElse(RoundImageJdbc.Status.In, 0)
    // the round's phase, read once with its latest jobs and the files counted above: whether its files are being
    // searched (matching), and the header, as the review page builds it
    val reading = RoundPhases.reading(round, RoundService.latestJob(round), filesIn)(scalikejdbc.AutoSession)
    RoundInfo(
      round = round,
      rounds = rounds,
      edit = RoundEditState.load(sessionUser, round, rounds, Some(criteria.map(_.id)), criteriaEnabled),
      lineage = lineage,
      filter = filter,
      source = RoundSourceSnapshot.summariesFor(Seq(round)).get(round.getId),
      criteria = criteria,
      jurors = if (roundUsers > 0) roundUsers else User.findByRoundSelection(round.getId).size,
      visible = rounds.filter(user.canViewOrgInfo),
      snapshot = RoundChanges.values(round, criteria.map(_.name)),
      files = files,
      searching = reading.phase == flow.Phase.Matching,
      // the round's header (design D, step 3, part 2): File rules, the page's own tab, its buttons landing back here
      // (none for an organizer, offered none); the facts only where it shows a button, from the contest read above
      header = viewer.flatMap(v => RoundHeader.of(round, v, reading,
        Option.when(RoundHeader.factsNeeded(v, reading.phase))(contest.fold(
          RoundActionFacts.forHeader(round, reading.latestJob)(scalikejdbc.AutoSession))(RoundActionFacts.forHeader(_, reading.latestJob))),
        flow.MenuTab.Rules, Some(RoundOrigin.Rules), filter)),
      frozen = reading.phase == flow.Phase.FrozenForOther || reading.phase == flow.Phase.LeftFrozen
    )
  }
}
