package controllers

import db.scalikejdbc.{ContestJuryJdbc, Round, RoundChanges, RoundCriterion, RoundImageJdbc, RoundUser, User}
import modules.BlockingExecutionContext
import org.intracer.wmua.Criterion
import play.api.i18n.Messages
import play.api.mvc.{ControllerComponents, EssentialAction, RequestHeader}
import services.RoundService
import services.distribution.{RoundImageCheckHandler, RoundSourceSnapshot}

import javax.inject.Inject

/** A round's info page (round info plan, docs/plans/2026-12-01-round-settings-page.md §5, I2): the round's settings
  * read only, grouped as the round form is, each group with one link to the place that changes it now, or why it
  * can't (decision Q8), from the round form's own locks ([[RoundEditState]]), so the two never disagree.
  *
  * Who: root and the round's contest's admins and organizers ([[User.canViewOrgInfo]], decision Q3), as the round's
  * statistics: a juror, an inactive membership and another contest's member get the 403 page (logged on
  * `security.authz`), a missing round the 404 page. The check runs as the user in the round's contest
  * ([[Secured.inContest]]); the page, a GET, switches the session to it. The links that change something are for the
  * contest's admins and root only ([[Secured.administersRound]]); the page itself changes nothing, but for root's
  * "Repair the round's file list" ([[RoundImageCheckController.checkRound]], root only: [[RoundInfo.repair]]). Under the
  * round's header (design D, step 3, part 2), whose Start, Stop and root's buttons post this page as their origin.
  */
class RoundInfoController @Inject() (
    cc: ControllerComponents,
    blocking: BlockingExecutionContext,
    criteriaSwitch: services.CriteriaSwitch
) extends Secured(cc)
    with play.api.i18n.I18nSupport {

  def page(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(RoundReviewController.ViewRoles, derived = true)) { sessionUser => implicit request =>
      Round.findById(id) match {
        case None => NotFound(views.html.errorPage(Some(sessionUser), "error.title", "error.round.not.found"))
        case Some(round) =>
          // a round of another of the user's contests opens in that contest
          val user = Secured.inContest(sessionUser, round.contestId)
          if (!user.canViewOrgInfo(round))
            onUnAuthorized(user, request, Secured.Denial.round(round, User.ADMIN_ROLES ++ User.ORG_COM_ROLES))
          else
            Secured.switchingContest(sessionUser, user)(Ok(views.html.roundInfo(user, RoundInfo.load(sessionUser, user, round,
              criteriaSwitch.enabled))))
      }
    }
}

/** What the Round info page shows of a round ([[RoundInfoController]]), read in plain reads (never in a transaction:
  * [[RoundEditState.load]]).
  *
  * @param rounds      the round's contest's rounds (the tabs, the previous rounds' names, the track)
  * @param edit        which settings can change now, and why not: the round form's own state
  * @param administers the viewer administers the round's contest (its admins, a series admin with derived Admin,
  *                    root): the links that change something
  * @param filter      the Rounds page's filter (Status, Type, Order, Track), kept by the tabs and the links
  * @param source      the round's file source in one line ([[RoundSourceSnapshot.Summary]])
  * @param criteria    a rated round's criteria, by name
  * @param jurors      the number of the round's jurors (their names are on the statistics): its `round_user` rows,
  *                    else, for a round from before them, those with votes in it (as [[User.distributionJurors]])
  * @param setupStep   a round being set up: its state and next step ([[RoundNextStep]])
  * @param visible     the contest's rounds the viewer may see (the tabs, the Status, Type and Order menus)
  * @param snapshot    the round's settings as the change log stores them, its criteria by name in the viewer's
  *                    language ([[views.RoundInfoRows.snapshot]])
  * @param repair      root only (none for anyone else): "Repair the round's file list", with the round's latest repair
  *                    job if any ([[RoundImageCheckController.checkRound]], the maintainer's decision of 2026-12-02)
  * @param header      the round's header and menu (round/menu, design D step 3, part 2), File rules marked, its buttons
  *                    landing back here ([[RoundOrigin.Info]]); for the user the action's builder passes
  */
final case class RoundInfo(
    round: Round,
    rounds: Seq[Round],
    edit: RoundEditState,
    administers: Boolean,
    lineage: Option[services.RoundLineage.Lineage],
    filter: RoundsFilter,
    source: Option[RoundSourceSnapshot.Summary],
    criteria: Seq[Criterion],
    jurors: Int,
    setupStep: Option[RoundNextStep],
    visible: Seq[Round],
    snapshot: RoundChanges.Snapshot,
    repair: Option[Option[services.jobs.Job]] = None,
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

  /** The round's jurors form at `fragment`, keeping the Rounds page's filter, while the round is being set up and its
    * Distribute is allowed ([[RoundNextStep.distributeAllowed]], as the step bar links it): the step that sets its
    * rating and its texts for the jurors then (the setup steps plan D1, D2). None otherwise.
    */
  def jurorsFormUrl(fragment: String): Option[String] =
    Option.when(edit.settingUp && setupStep.exists(_.distributeAllowed))(
      filter.addTo(routes.RoundReviewController.jurors(round.getId).url) + "#" + fragment)

  /** "Jurors and voting" at `fragment` (a section's id), keeping the Rounds page's filter, for a round given out (not
    * being set up or created: [[RoundEditState.givenOut]]): its jury and the texts for its jurors are changed there
    * (docs/plans/2026-12-04-jurors-and-voting.md, part 1). No origin: the page has no Back. None otherwise.
    */
  def jurorsPageUrl(fragment: String): Option[String] =
    Option.when(RoundEditState.givenOut(round))(
      filter.addTo(routes.RoundReviewController.jurors(round.getId).url) + "#" + fragment)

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
    // who the viewer is to the round, read once for the user the action's builder passes: the header's tabs and buttons,
    // and the links that change something (those who administer the round: Secured.administersRound, as RoundViewers
    // reads it)
    val viewer = RoundViewers.of(sessionUser, round)
    val administers = viewer.exists(v => v == flow.Viewer.Admin || v == flow.Viewer.Root)
    val roundUsers = RoundUser.byRoundId(round.getId).map(_.userId).distinct.size
    val files = RoundImageJdbc.statusCounts(round.getId)
    val filesIn = files.getOrElse(RoundImageJdbc.Status.In, 0)
    // the round's phase, read once with its latest jobs and the files counted above: its setup step, whether its files
    // are being searched (matching), and the header, as the review page builds it
    val reading = RoundPhases.reading(round, RoundService.latestJob(round), filesIn)(scalikejdbc.AutoSession)
    RoundInfo(
      round = round,
      rounds = rounds,
      edit = RoundEditState.load(sessionUser, round, rounds, Some(criteria.map(_.id)), criteriaEnabled),
      administers = administers,
      lineage = lineage,
      filter = filter,
      source = RoundSourceSnapshot.summariesFor(Seq(round)).get(round.getId),
      criteria = criteria,
      jurors = if (roundUsers > 0) roundUsers else User.findByRoundSelection(round.getId).size,
      setupStep = if (!round.distributing) None else RoundNextStep.of(round, reading.latestDistribution, filesIn),
      visible = rounds.filter(user.canViewOrgInfo),
      snapshot = RoundChanges.values(round, criteria.map(_.name)),
      files = files,
      searching = reading.phase == flow.Phase.Matching,
      // root's only, as the repair itself (RoundImageCheckController.checkRound) and its job's controls (mayManage)
      repair = Option.when(sessionUser.isRoot)(services.jobs.JobJdbc.latestBySubjects(RoundImageCheckHandler.Kind,
        RoundImageCheckHandler.SubjectType, Seq(round.getId)).get(round.getId)),
      // the round's header (design D, step 3, part 2): a page of File rules, its buttons landing back here; the facts
      // only where it shows a button, from the contest read above
      header = viewer.flatMap(v => RoundHeader.of(round, v, reading,
        Option.when(RoundHeader.factsNeeded(v, reading.phase))(contest.fold(
          RoundActionFacts.forHeader(round, reading.latestJob)(scalikejdbc.AutoSession))(RoundActionFacts.forHeader(_, reading.latestJob))),
        flow.MenuTab.Rules, Some(RoundOrigin.Info), filter)),
      frozen = reading.phase == flow.Phase.FrozenForOther || reading.phase == flow.Phase.LeftFrozen
    )
  }
}
