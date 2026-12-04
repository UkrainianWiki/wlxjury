package controllers

import db.scalikejdbc.{Round, RoundChanges, RoundCriterion, User}
import flow.{Availability, Phase, RoundActions, Viewer}
import org.intracer.wmua.Criterion
import play.api.data.Form
import play.api.data.Forms.mapping
import play.api.i18n.Messages
import services.RoundService
import services.distribution.RoundJobHold

/** "Jurors and voting" of a round given out (docs/plans/2026-12-04-jurors-and-voting.md, part 1): what the page
  * shows below its heading, read once by [[RoundJurorsPage.load]]. Its buttons follow `flow.RoundActions`
  * (`actions`: the texts' Save, Pause/Resume): one is shown where it is offered, its reason where it is refused.
  *
  * @param phase    the round's phase ([[RoundPhases.read]]): open, stopped, held by a job, or frozen
  * @param viewer   who the user is to the round ([[RoundViewers.of]]): Admin or Root, as the page lets in only them
  * @param actions  every action of the round for this viewer now ([[RoundActions.of]])
  * @param stat     the jurors' table, as the statistics read it (hidden there from a juror of the open round)
  * @param quorumChange "Change…" beside the jurors per file: as the statistics compute it (None: not offered;
  *                 Some(false): an admin who judges the open round, told why)
  * @param edit     the round form's locks ([[RoundEditState]]), for the rating's reasons and its link
  * @param snapshot the round's settings as its change log stores them, its criteria by name in the viewer's language:
  *                 the rating's values as text
  * @param criteria a rated round's criteria
  * @param share    the files for each juror
  * @param texts    the directions, the coordinator note and the deadline: as stored, or as a refused save posted them
  * @param textsDraft the texts' form's draft key ([[RoundJurorsPage.textsDraft]]): where its Save is offered, the form
  *                 keeps what was typed in the tab (round-form-draft.js)
  */
final case class RoundJurorsPage(
    round: Round,
    phase: Phase,
    viewer: Viewer,
    actions: Map[String, Availability],
    stat: RoundStat,
    quorumChange: Option[Boolean],
    edit: RoundEditState,
    snapshot: RoundChanges.Snapshot,
    criteria: Seq[Criterion],
    share: RoundJurorsPage.Share,
    texts: Form[RoundService.Details],
    textsDraft: Option[String]
) {

  /** The action's availability (Hidden for an action `RoundActions` does not know). */
  def action(id: String): Availability = actions.getOrElse(id, Availability.Hidden)

  /** The job of its own that holds the round, if one does: the page says it. */
  def hold: Option[RoundJobHold] = edit.hold.value
}

object RoundJurorsPage {

  /** The id of the texts' form, its Save's action in `flow.RoundActions` and its `form_refused` line. */
  val TextsSave = "round-texts-save"
  val TextsFormId = "round_texts"

  /** The texts' form's draft key (`RoundFormDraft.textsKey`, the account's, the contest's and the round's), where
    * `actions` offer its Save; None where the form is read only: nothing to keep.
    */
  def textsDraft(actor: Long, round: Round, actions: Map[String, Availability]): Option[String] =
    Option.when(actions.get(TextsSave).contains(Availability.Offered))(
      RoundFormDraft.textsKey(actor, round.contestId, round.getId))

  /** The page's address, with the Rounds page's `filter`: where the texts' save comes back to, and what the texts'
    * Reset form loads again (the page itself, not a link to another page).
    */
  def url(round: Round, filter: RoundsFilter): String =
    filter.addTo(routes.RoundReviewController.jurors(round.getId).url)

  /** Pause/Resume's action in `flow.RoundActions`. */
  val Pause = "round-juror-pause"

  /** The section of the texts, where a save comes back to. */
  val TextsAnchor = "round-jurors-texts"

  /** The phases the page shows its sections in: the round given out, also while a job holds it or it is frozen. */
  val Phases: Set[Phase] = Phase.givenOut ++ Phase.held

  /** The directions, the coordinator note and the deadline, as the round form and the jurors form bind them
    * ([[EditRound.detailMapping]], [[EditRound.deadlineMapping]]): their limits and the deadline's range.
    */
  val textsForm: Form[RoundService.Details] = Form(mapping(
    "directions" -> EditRound.detailMapping,
    "coordinatorNote" -> EditRound.detailMapping,
    "deadline" -> EditRound.deadlineMapping
  )((directions, note, deadline) =>
    RoundService.Details(Round.detailText(directions), Round.detailText(note), deadline.flatMap(EditRound.deadline)))(
    d => Some((d.directions, d.coordinatorNote, d.deadline.map(_.toString)))))

  /** The files for each juror: the round's files `files` (in the round), its jurors per file `perFile` (0: every
    * juror gets every file), its `active` jurors (those a distribution gives files to, [[User.distributionJurors]]).
    */
  final case class Share(files: Int, perFile: Int, active: Int) {

    /** About how many files each active juror gets: the files times the jurors per file over the active jurors,
      * never more than the files; None with no active juror.
      */
    def each: Option[Long] =
      if (active <= 0) None
      else if (perFile <= 0) Some(files.toLong)
      else Some(math.min(files.toLong, math.round(files.toDouble * perFile / active)))
  }

  /** Those the page is for: the round's admins and root (the controller lets in only them; checked here again). */
  val Viewers: Set[Viewer] = Set(Viewer.Admin, Viewer.Root)

  /** Who `sessionUser` is to the round, if the page is for them ([[Viewers]]). */
  private def viewerOf(sessionUser: User, round: Round): Option[Viewer] =
    RoundViewers.of(sessionUser, round).filter(Viewers)

  /** Whether `flow.RoundActions` offers the round's `action` to `sessionUser` now (the user as the action's [[Secured]]
    * builder passes them): what the texts' save checks before it does it. False for anyone but the round's admins
    * and root.
    */
  def offered(sessionUser: User, round: Round, action: String): Boolean =
    viewerOf(sessionUser, round).exists(viewer =>
      RoundActions.of(RoundPhases.read(round), viewer, RoundActionFacts.read(sessionUser, round)).get(action)
        .contains(Availability.Offered))

  /** The page of `round` for `sessionUser`, the user as the action's [[Secured]] builder passes them: None for a
    * round not given out (the page shows its setup step or its state) or for anyone but the round's admins and root.
    */
  def load(sessionUser: User, round: Round, roundsService: RoundService, criteriaEnabled: Boolean)(implicit
      messages: Messages): Option[RoundJurorsPage] = {
    val phase = RoundPhases.read(round)
    for {
      viewer <- viewerOf(sessionUser, round) if Phases(phase)
    } yield {
      val rounds   = Round.findByContest(round.contestId)
      val criteria = if (round.isRated) RoundCriterion.ofRound(round.getId) else Nil
      val edit     = RoundEditState.load(sessionUser, round, rounds, Some(criteria.map(_.id)), criteriaEnabled)
      val actions  = RoundActions.of(phase, viewer, RoundActionFacts.read(sessionUser, round))
      RoundJurorsPage(
        round = round,
        phase = phase,
        viewer = viewer,
        actions = actions,
        stat = roundsService.getRoundStat(round.getId, round),
        // as the statistics read it (RoundController.roundStat): RoundQuorum.offered, and whether the viewer sees the
        // other jurors' votes in it
        quorumChange = edit.quorumChange,
        edit = edit,
        snapshot = RoundChanges.values(round, criteria.map(_.name)),
        criteria = criteria,
        share = Share(RoundNextStep.inCount(round), round.distribution, User.distributionJurors(round.getId).size),
        texts = textsForm.fill(RoundService.Details(round.directions, round.coordinatorNote, round.deadline)),
        textsDraft = textsDraft(sessionUser.getId, round, actions)
      )
    }
  }
}
