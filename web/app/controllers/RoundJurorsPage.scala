package controllers

import db.scalikejdbc.CriterionJdbc
import db.scalikejdbc.{PoolTxRunner, Round, RoundChanges, RoundCriterion, User}
import flow.RoundFacts
import flow.{Availability, Phase, RoundActions, Viewer}
import play.api.data.Form
import play.api.data.Forms.{boolean, mapping, of, optional, seq, text}
import play.api.i18n.Messages
import play.api.mvc.Flash
import play.api.mvc.RequestHeader
import scalikejdbc.DBSession
import services.RoundService
import services.distribution.{RoundJobHold, RoundQuorum, RoundRebalanceHandler, RoundRebalanceService}
import ua.org.wikimedia.wlx.jury.AverageRule
import ua.org.wikimedia.wlx.jury.Criterion
import views.RoundLabel

import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** "Jurors and voting" of a round given out (docs/plans/2026-12-04-jurors-and-voting.md, part 1): what the page
  * shows below its heading, read once by [[RoundJurorsPage.load]]. Its buttons follow `flow.RoundActions`
  * (`actions`: the texts' Save, Pause/Resume, the jury's three changes, and the rating's Save, part 3): one is shown
  * where it is offered, its reason where it is refused.
  *
  * The jury's changes (part 2, task 5) are previewed in place: the page asked with a choice ([[RoundJurorsPage.Choice]]:
  * a juror to add, a juror's files to reassign, a number of jurors per file) shows that section's preview and its
  * confirm, computed by the services' previews (`RoundRebalanceService.preview`, `reassignPreview`,
  * `RoundQuorum.preview`), only where `RoundActions` offers the change. An admin or root who judges the open round gets
  * them as one who does not, the jurors per file's effect on the scores included (the maintainer's decisions of
  * 2026-12-10).
  *
  * @param phase    the round's phase ([[RoundPhases.read]]): open, stopped, held by a job, or frozen
  * @param viewer   who the user is to the round ([[RoundViewers.of]]): Admin or Root, as the page lets in only them
  * @param actions  every action of the round for this viewer now ([[RoundActions.of]])
  * @param stat     the jurors' table, as the statistics read it (hidden there from a juror of the open round)
  * @param others   the viewer sees the other jurors' votes in the round (GalleryService.othersVotesVisible): the
  *                 jurors' table's, the rule's answer as the page's reading asked it
  *                 ([[RoundReviewController.JurorsReading.others]]), never derived from facts
  * @param edit     the round form's locks ([[RoundEditState]]), for the rating's reasons and its link
  * @param snapshot the round's settings as its change log stores them, its criteria by name in the viewer's language:
  *                 the rating's values as text
  * @param criteria a rated round's criteria
  * @param share    the files for each juror
  * @param texts    the directions, the coordinator note and the deadline: as stored, or as a refused save posted them
  * @param textsDraft the texts' form's draft key ([[RoundJurorsPage.textsDraft]]): where its Save is offered, the form
  *                 keeps what was typed in the tab (round-form-draft.js)
  * @param jury     where the add is offered: the round's jurors and the contest's jurors who may be added (its select)
  * @param add      the add's preview, for the juror chosen (`?add=`), where the add is offered
  * @param addNext  with the add's preview: the rounds created from this one, which the add doesn't change
  * @param reassignOf the juror whose files the page was asked to reassign (`?reassign=`, a juror of the round)
  * @param reassign the reassign's preview of that juror, unless the reassign is refused (where it is hidden, no juror's
  *                 files can be reassigned: the preview says why for this one, with no confirm)
  * @param quorum   where the change of the jurors per file is offered: its form's figures (`to` None), or the preview of
  *                 the number chosen (`?perFile=`)
  * @param notice   a confirm that was refused: why, at its section (the POSTs show the page again with it)
  * @param success  a change done or queued, or the texts saved: its message, at the section its redirect lands on
  *                 ([[RoundJurorsPage.successOf]], from the flash), shown there and not at the top of the page
  * @param rating   the Rating section's form (part 3): as stored, or as a save refused for its values posted it
  * @param scoreRuleWarning a rated round with votes: what saving another file score does (as the round form says it)
  * @param criteriaCatalogue a rated round's: the criteria's catalogue (their selects' options, their names)
  */
final case class RoundJurorsPage(
    round: Round,
    phase: Phase,
    viewer: Viewer,
    actions: Map[String, Availability],
    stat: RoundStat,
    others: Boolean,
    edit: RoundEditState,
    snapshot: RoundChanges.Snapshot,
    criteria: Seq[Criterion],
    share: RoundJurorsPage.Share,
    texts: Form[RoundService.Details],
    textsDraft: Option[String],
    jury: Option[RoundRebalanceService.Jury] = None,
    add: Option[RoundRebalanceService.Preview] = None,
    addNext: Seq[Round] = Nil,
    reassignOf: Option[User] = None,
    reassign: Option[RoundRebalanceService.ReassignPreview] = None,
    quorum: Option[RoundQuorum.Preview] = None,
    notice: Option[RoundJurorsPage.Notice] = None,
    success: Option[RoundJurorsPage.Success] = None,
    rating: Form[RoundJurorsPage.RatingPosted] = RoundJurorsPage.ratingForm,
    scoreRuleWarning: Option[RoundController.ScoreRuleWarning] = None,
    criteriaCatalogue: Seq[Criterion] = Nil
) {

  /** The action's availability (Hidden for an action `RoundActions` does not know). */
  def action(id: String): Availability = actions.getOrElse(id, Availability.Hidden)

  /** The job of its own that holds the round, if one does: the page says it. */
  def hold: Option[RoundJobHold] = edit.hold

  /** The refused confirm's reason, if it was `section`'s. */
  def noticeOf(section: RoundJurorsPage.Section): Option[String] = notice.filter(_.section == section).map(_.text)

  /** The success message, if its redirect landed at `anchor` (a section's, or the texts'). */
  def successAt(anchor: String): Option[String] = success.filter(_.anchor == anchor).map(_.text)

  /** `id`'s availability as `section` shows it: where the action is refused for the reason a refused confirm's notice
    * already gives there (a job on the round's key, say), Hidden, so that the section says it once (the notice).
    */
  def actionAt(section: RoundJurorsPage.Section, id: String)(implicit messages: Messages): Availability =
    action(id) match {
      case Availability.Refused(key) if noticeOf(section).contains(messages(key, RoundLabel.of(round))) =>
        Availability.Hidden
      case availability => availability
    }

  /** A preview with its confirm form is on the page (preview-confirm.js). */
  def previewing: Boolean = add.isDefined || reassign.isDefined || quorum.exists(_.to.isDefined)

  /** The Rating section's Save: where `flow.RoundActions` offers what its form saves ([[RoundJurorsPage.ratingSaveShown]]). */
  def ratingSave: Boolean = RoundJurorsPage.ratingSaveShown(round, actions)

  /** The vote type and the highest rate: open where `RoundActions` offers `round-rating-save`; else its reason (with the
    * rule's arguments, `RoundService.ratingChangeRefusal`, which gives the same key: RoundActionsParitySpec).
    */
  def ratingLock: SettingLock = action(RoundJurorsPage.RatingSave) match {
    case Availability.Offered      => SettingLock.Editable
    case Availability.Refused(key) =>
      SettingLock.Locked(key, edit.ratingRefusal.filter(_.key == key).fold(Seq.empty[String])(_.args),
        edit.labelRounds)
    case Availability.Hidden => edit.rates
  }

  /** The vote type alone: [[ratingLock]]; else held at Rating for a rated round that has criteria which can't be dropped
    * now: with criteria turned off, as on the round form ([[RoundEditState.voteTypeHeld]]); or once they are started
    * (running, or a vote: [[RoundEditState.startedCriteria]]), as a change to yes/no or comments only clears them and
    * the save refuses that ([[RoundEditState.VoteTypeStartedKey]]). The highest rate still follows [[ratingLock]].
    */
  def voteTypeLock: SettingLock =
    if (!ratingLock.editable) ratingLock
    else if (RoundEditState.voteTypeHeld(round, criteriaEnabled = !edit.criteriaOff))
      SettingLock.Locked(RoundEditState.VoteTypeCriteriaKey)
    else if (round.isRated && criteria.nonEmpty && edit.startedCriteria.isDefined)
      SettingLock.Locked(RoundEditState.VoteTypeStartedKey)
    else ratingLock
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

  /** The Rating section's form (part 3 of the plan): its id in a `form_refused` line, and its anchor (one of
    * [[SuccessAnchors]]).
    */
  val RatingFormId = "round_rating"
  val RatingAnchor = "round-jurors-rating"

  /** The vote type and the highest rate's action in `flow.RoundActions`; and the round form's save, whose answer is the
    * file score rule's, the worst mark's and the criteria's (the round form saved them, with their own locks, wherever
    * it offered its Save; given out, they are saved by the Rating section's Save instead).
    */
  val RatingSave = "round-rating-save"
  val FormSave = "round-form-save"

  /** The Rating section shows its Save where `actions` offer what its form saves: the vote type and the highest rate,
    * or, of a rated round (the only one with a file score rule, a worst mark and criteria), the round form's save of
    * those.
    */
  def ratingSaveShown(round: Round, actions: Map[String, Availability]): Boolean =
    actions.get(RatingSave).contains(Availability.Offered) ||
      (round.isRated && actions.get(FormSave).contains(Availability.Offered))

  /** What the Rating section's form posts, as the round form's and the jurors form's fields are named: the vote type and
    * a rating's highest rate (None: neither posted), the file score rule, the worst mark and the criteria, each with
    * the field saying the form had them; and the rating its page showed ([[RoundService.ratingSectionSignature]], the
    * jurors form's `ratingSignature`), compared again under the round's lock (None: a client without it, not checked).
    */
  final case class RatingPosted(rates: Option[Int], averageRule: Option[String], worstMark: Boolean,
      worstMarkShown: Boolean, criteria: Seq[String], criteriaShown: Boolean, ratingSignature: Option[String] = None)

  val ratingForm: Form[RatingPosted] = Form(mapping(
    "" -> of(RatingChoice.optional),
    "averageRule" -> optional(text).verifying("error.invalid", _.forall(AverageRule.parse(_).isDefined)),
    "worstMark" -> boolean,
    "worstMarkShown" -> boolean,
    "criteria" -> seq(text),
    "criteriaShown" -> boolean,
    "ratingSignature" -> optional(text(maxLength = 10000))
  )(RatingPosted.apply)(v => Some(Tuple.fromProductTyped(v))))

  /** The form filled with `round`'s rating as stored (`criteria`: its criteria as the section shows them), and its
    * signature.
    */
  def ratingOf(round: Round, criteria: Seq[Long]): Form[RatingPosted] =
    ratingForm.fill(RatingPosted(Some(round.rates.id), Some(round.averageRule.param), round.worstMark,
      worstMarkShown = true,
      criteria.map(_.toString), criteriaShown = true, Some(RoundService.ratingSectionSignature(round, criteria))))

  /** Pause/Resume's action in `flow.RoundActions`. */
  val Pause = "round-juror-pause"

  /** The jury's changes' actions in `flow.RoundActions`: their confirms' ids. */
  val AddJuror = "round-juror-add-form"
  val Reassign = "round-juror-reassign-form"
  val Quorum = "round-quorum-form"

  /** A section of the jury's changes: where its preview opens, its confirm lands and its Cancel goes (`anchor`). */
  sealed abstract class Section(val anchor: String)

  object Section {

    /** Add juror…: its form and preview under the jurors' table. */
    case object Add extends Section("round-jurors-add")

    /** A juror's reassign: its preview under the table (`PreviewAnchor`); done or cancelled, the table. */
    case object Reassign extends Section("round-jurors-jurors")

    /** The jurors per file. */
    case object PerFile extends Section("round-jurors-per-file")

    /** The rating (part 3): a refused save's reason. */
    case object Rating extends Section("round-jurors-rating")

    /** The reassign's preview, which a juror's link opens. */
    val ReassignPreviewAnchor = "round-jurors-reassign"
  }

  /** What the page was asked to preview: at most one section, the add first, then the reassign, then the jurors per
    * file; the others ignored.
    */
  sealed trait Choice

  object Choice {

    /** A juror to add (`?add=`); `donors`: those ticked, once the preview's form was sent (`picked`), else the default. */
    final case class Add(juror: Long, donors: Option[Seq[Long]] = None) extends Choice

    /** A juror's files to reassign (`?reassign=`); `receivers`: those ticked, once the preview's form was sent. */
    final case class Reassign(juror: Long, receivers: Option[Seq[Long]] = None) extends Choice

    /** A number of jurors per file (`?perFile=`; 0: every file to all jurors). */
    final case class PerFile(n: Int) extends Choice

    /** The choice of the page's query: its three parameters, and the ticks of the old pages' forms (`picked`, then
      * each `donor` or `receiver`), as numbers.
      */
    def of(add: Option[Long], reassign: Option[Long], perFile: Option[Int], query: Map[String, Seq[String]])
        : Option[Choice] = {
      def ticks(name: String) = Option.when(query.contains("picked"))(query.getOrElse(name, Nil).flatMap(_.toLongOption))
      add.map(Add(_, ticks("donor")))
        .orElse(reassign.map(Reassign(_, ticks("receiver"))))
        .orElse(perFile.map(PerFile(_)))
    }
  }

  /** A refused confirm's reason (its text), shown at its section. */
  final case class Notice(section: Section, text: String)

  /** The flash key beside `success` that names the section a redirect lands on (its anchor): the page shows the message
    * there. A success with no such key (an add to a round held in review, Pause/Resume) stays at the top.
    */
  val SuccessAt = "success-at"

  /** The anchors a success message may be shown at: the jury's three changes' sections and the texts'. */
  lazy val SuccessAnchors: Set[String] =
    Set(Section.Add.anchor, Section.Reassign.anchor, Section.PerFile.anchor, TextsAnchor, RatingAnchor)

  /** A success message (its text) shown at the section of `anchor`. */
  final case class Success(anchor: String, text: String)

  /** The flash of a success that lands at `anchor`: the message and where to show it. */
  def succeeded(anchor: String, text: String): Seq[(String, String)] = Seq("success" -> text, SuccessAt -> anchor)

  /** The success message of `flash` with the section it landed at, if that is one of [[SuccessAnchors]]. */
  def successOf(flash: Flash): Option[Success] =
    for {
      text <- flash.get("success")
      anchor <- flash.get(SuccessAt) if SuccessAnchors(anchor)
    } yield Success(anchor, text)

  /** The page at `section`'s anchor, with the Rounds page's filter: where a confirm lands. */
  def at(round: Round, filter: RoundsFilter, section: Section): String =
    filter.addTo(routes.RoundReviewController.jurors(round.getId).url) + "#" + section.anchor

  /** The section of the texts, where a save comes back to (one of [[SuccessAnchors]]). */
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
  private def viewerOf(sessionUser: User, round: Round)(implicit session: DBSession): Option[Viewer] =
    RoundViewers.of(sessionUser, round).filter(Viewers)

  /** What `flow.RoundActions` says of the round's `action` for `sessionUser` now (the user as the action's [[SecuredController]]
    * builder passes them): Hidden for anyone but the round's admins and root, whose facts are then not read. Also
    * the statistics' Pause/Resume ([[RoundController.roundStat]]).
    */
  def availability(sessionUser: User, round: Round, action: String)(implicit session: DBSession): Availability =
    actionsOf(sessionUser, round).getOrElse(action, Availability.Hidden)

  /** Every action of the round for `sessionUser` now ([[availability]]'s): none for anyone but the round's admins and
    * root, whose facts are then not read.
    */
  def actionsOf(sessionUser: User, round: Round)(implicit session: DBSession): Map[String, Availability] =
    viewerOf(sessionUser, round).fold(Map.empty[String, Availability])(viewer =>
      RoundActions.of(RoundPhases.read(round), viewer, RoundActionFacts.read(sessionUser, round)))

  /** Whether `flow.RoundActions` offers the round's `action` to `sessionUser` now ([[availability]]): what the texts'
    * save checks before it does it. False for anyone but the round's admins and root.
    */
  def offered(sessionUser: User, round: Round, action: String)(implicit session: DBSession): Boolean =
    availability(sessionUser, round, action) == Availability.Offered

  /** The page of `round` for `sessionUser`, the user as the action's [[SecuredController]] builder passes them: None for a
    * round not given out (the page shows its setup step or its state) or for anyone but the round's admins and root.
    * `choice`: the section to preview, where `flow.RoundActions` offers its change (a reassign only of a juror of the
    * round: of anyone else the page has no reassign); `notice`: a refused confirm's reason, at its section.
    */
  def load(sessionUser: User, round: Round, roundsService: RoundService, rebalance: RoundRebalanceService,
      criteriaEnabled: Boolean, choice: Option[Choice] = None, notice: Option[Notice] = None)(implicit
      messages: Messages): Option[RoundJurorsPage] = {
    PoolTxRunner.read { implicit s =>
      val read = RoundReviewController.JurorsReading(sessionUser, round)
      for {
        viewer <- read.viewer.filter(Viewers) if Phases(read.reading.phase)
        page <- loadAs(sessionUser, round, roundsService, rebalance, criteriaEnabled, choice, notice, viewer,
          read.reading.phase, read.facts, read.others)
      } yield page
    }
  }

  /** [[load]], with the viewer, the phase and the facts as the page read them already (for its header too,
    * [[RoundHeader.of]]): read no second time. None outside [[Phases]] or for a viewer the page is not for. `others`:
    * whether the user sees the other jurors' votes, the rule's answer ([[RoundReviewController.JurorsReading.others]]),
    * never derived from `facts`, which have no fact of it.
    */
  def loadAs(sessionUser: User, round: Round, roundsService: RoundService, rebalance: RoundRebalanceService,
      criteriaEnabled: Boolean, choice: Option[Choice], notice: Option[Notice], viewer: Viewer, phase: Phase,
      facts: => RoundFacts, others: => Boolean)(implicit messages: Messages,
      session: DBSession): Option[RoundJurorsPage] =
    Option.when(Viewers(viewer) && Phases(phase)) {
      val rounds = Round.findByContest(round.contestId)
      val criteria = if (round.isRated) RoundCriterion.ofRound(round.getId) else Nil
      // the page says nothing beside the round's source (RoundEditState.sourceEdit: the round form's and File rules')
      val edit = RoundEditState.load(round, rounds, Some(criteria.map(_.id)), criteriaEnabled, sourceNote = false,
        jurorsFacts = true)
      // the jurors' table's counts before the facts: their first use asks the own-votes rule (`others` too, one value),
      // which so answers for the counts read, as the table's template asked it after them
      val stat = roundsService.getRoundStat(round.getId, round)
      val actions = RoundActions.of(phase, viewer, facts)
      def offered(action: String) = actions.get(action).contains(Availability.Offered)
      def refused(action: String) = actions.get(action).exists(_.isInstanceOf[Availability.Refused])
      val add = choice.collect {
        case Choice.Add(juror, donors) if offered(AddJuror) => rebalance.preview(round, juror, donors)
      }
      val reassignOf = choice.collect { case Choice.Reassign(juror, _) => juror }
        .filter(RoundRebalanceHandler.isRoundJuror(round.getId, _)).flatMap(User.findById)
      val addOffered = offered(AddJuror)
      // the share, the jury and the score rule's warning
      val share = Share(RoundNextStep.inCount(round), round.distribution, User.distributionJurors(round.getId).size)
      val jury = add.map(_.jury).orElse(Option.when(addOffered)(rebalance.jury(round)))
      val scoreRuleWarning =
        Option.when(round.isRated)(RoundController.ScoreRuleWarning.of(round.getId, rounds)).flatten
      RoundJurorsPage(
        round = round,
        phase = phase,
        viewer = viewer,
        actions = actions,
        stat = stat,
        others = others,
        edit = edit,
        snapshot = RoundChanges.values(round, criteria.map(_.name)),
        criteria = criteria,
        share = share,
        texts = textsForm.fill(RoundService.Details(round.directions, round.coordinatorNote, round.deadline)),
        textsDraft = textsDraft(sessionUser.getId, round, actions),
        jury = jury,
        add = add,
        addNext = if (add.isDefined) RoundRebalanceService.createdFrom(round) else Nil,
        reassignOf = reassignOf,
        // hidden where no juror's files can be reassigned (nothing unrated, too few to take them): the juror's preview
        // says which, with no confirm
        reassign = choice.collect {
          case Choice.Reassign(juror, receivers) if !refused(Reassign) && reassignOf.isDefined =>
            rebalance.reassignPreview(round, juror, receivers)
        }.filter(_.from.isDefined),
        quorum = Option.when(offered(Quorum))(RoundQuorum.preview(round, choice.collect { case Choice.PerFile(n) => n })),
        notice = notice,
        rating = ratingOf(round, criteria.map(_.id)),
        scoreRuleWarning = scoreRuleWarning,
        criteriaCatalogue = if (round.isRated) CriterionJdbc.all() else Nil
      )
    }
}
