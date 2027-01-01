package controllers

import db.scalikejdbc.{ContestJuryJdbc, CriterionJdbc, MediaType, PoolTxRunner, Round, RoundCriterion, RoundLimits, User}
import org.scalawiki.wlx.dto.SpecialNomination
import play.api.data.Forms._
import play.api.data.validation._
import play.api.data.{Field, Form, FormError, Mapping}
import services.distribution.RoundDistributionHandler
import services.distribution.RoundSourceSnapshot
import services.imports.WikiTitle
import services.{CutPicker, RoundService}
import ua.org.wikimedia.wlx.jury.{
  AverageRule,
  BinaryOrder,
  CategoryBoxes,
  CategoryCombine,
  CategoryOperation,
  CategoryRule,
  Criterion,
  RejectedMode
}
import ua.org.wikimedia.wlx.jury.{ContestJury, UploadWindow}

import java.time.LocalDate
import scala.util.Try

/** The round form.
  *
  * @param fileList  "Add files": a pasted list of files to add to the round
  * @param newImages "Distribute new files"
  * @param criteriaShown the form had the criteria selects (`round.criterionIds`): a client
  *                      without them (a script, an older page) leaves an existing round's
  *                      criteria as they are
  * @param averageRuleShown the form had the score select (`round.averageRule`): a client without
  *                      it leaves an existing round's rule as it is
  * @param worstMarkShown the form had the worst mark checkbox (`round.worstMark`): a client
  *                      without it leaves an existing round's option as it is
  * @param trackShown the form had the track label field (`round.track`, V115): a client without it
  *                      leaves an existing round's label as it is
  * @param detailsShown the form had the directions, coordinator note and deadline fields (V119): a
  *                      client without them leaves an existing round's as they are
  * @param upload    the upload-date rule as posted (V121): its choice and days, resolved against the
  *                      contest's dates and timezone by the controller ([[EditRound.uploadWindowOf]]);
  *                      None: the round's own (a form filled from a stored round)
  * @param uploadShown the form had the upload-date choice: a new round's form, a re-apply's, and Which files of a
  *                      round given out (posted to its source preview, which alone binds it there); a client without
  *                      it, or any other edit (a section's save of File rules), leaves the round's rule as it is
  * @param uploadSaveAnyway "Save anyway" ticked after the refusal of a top N whose ranked files include some
  *                      with no recorded upload time yet: the fill looks them up and ranks again
  */
case class EditRound(
    round: Round,
    jurors: Seq[Long],
    fileList: Option[String] = None,
    newImages: Boolean = false,
    criteriaShown: Boolean = true,
    averageRuleShown: Boolean = true,
    worstMarkShown: Boolean = true,
    // the rejected-by choices as posted (V93), for the form's checks: the mode select's value
    // (None: a client without it) and X (None: empty)
    rejectedModeChoice: Option[String] = None,
    rejectedByChoice: Option[Int] = None,
    // "Also give out the N files waiting for a juror" with "Distribute new files" (round-editing
    // plan §7), off by default
    topUpWaiting: Boolean = false,
    trackShown: Boolean = true,
    sourceMode: Option[String] = None,
    sourceFileList: Option[String] = None,
    sourceControlsShown: Boolean = false,
    detailsShown: Boolean = true,
    upload: Option[EditRound.UploadChoice] = None,
    uploadShown: Boolean = false,
    uploadSaveAnyway: Boolean = false,
    // "Also add these files to the contest's files": `list`, the round's stored setting (V123; File list or Commons
    // category), filled from the round; `extras`, for "Add files" (R6a), unticked
    toContest: RoundService.ToContest = RoundService.ToContest(),
    // "Yes, add them" under the setting's box (the source's panel's) and under the extra files' box: the confirmation
    // a save asks before files join the contest's files (the workflow review's Q9)
    toContestConfirmed: Boolean = false,
    extrasToContestConfirmed: Boolean = false
) {

  /** A Commons category is the chosen source (R6b). */
  def commonsCategory: Boolean = sourceMode.contains(RoundSourceSnapshot.CommonsCategory)

  /** The upload-date choice shown: the posted one, else the round's saved rule. */
  def uploadChoice: EditRound.UploadChoice = upload.getOrElse(EditRound.UploadChoice.of(round.uploadWindow))
}

object EditRound {

  /** The round form's upload-date choice (V121): [[ua.org.wikimedia.wlx.jury.UploadWindow.NoRule]], `contest` or
    * `custom`, and a custom range's days as posted (yyyy-MM-dd).
    */
  final case class UploadChoice(mode: String = UploadWindow.NoRule, firstDay: Option[String] = None,
      lastDay: Option[String] = None)

  object UploadChoice {

    /** The choice a saved rule shows: its mode and its days. */
    def of(window: Option[UploadWindow]): UploadChoice =
      window.fold(UploadChoice())(w => UploadChoice(w.mode, Some(w.firstDay.toString), Some(w.lastDay.toString)))
  }

  val UploadModeKey = "round.upload.mode.invalid"
  val UploadDayInvalidKey = "round.upload.day.invalid"
  val UploadDaysRequiredKey = "round.upload.days.required"
  val UploadDaysOrderKey = "round.upload.days.order"
  val UploadNoContestPeriodKey = "round.upload.contest.none"

  /** The window `choice` applies to a round of `contest` (V121): None for no rule; the contest's period
    * in its timezone for `contest` (refused if it has none); the posted days in the contest's timezone for
    * `custom` (both required, the first not after the last, each a valid day). A refusal: the field it
    * belongs to, its message key and arguments.
    */
  def uploadWindowOf(choice: UploadChoice, contest: Option[ContestJury])
      : Either[(String, String, Seq[Any]), Option[UploadWindow]] = {
    import ua.org.wikimedia.wlx.jury.UploadWindow
    choice.mode match {
      case UploadWindow.NoRule  => Right(None)
      case UploadWindow.Contest =>
        contest.flatMap(_.uploadWindow).map(w => Right(Some(w))).getOrElse(
          Left(("uploadRule", UploadNoContestPeriodKey, Nil)))
      case UploadWindow.Custom =>
        val (first, last) = (choice.firstDay.filter(_.trim.nonEmpty), choice.lastDay.filter(_.trim.nonEmpty))
        (first.map(UploadWindow.day), last.map(UploadWindow.day)) match {
          case (None, _)       => Left(("uploadFirstDay", UploadDaysRequiredKey, Nil))
          case (_, None)       => Left(("uploadLastDay", UploadDaysRequiredKey, Nil))
          case (Some(None), _) =>
            Left(("uploadFirstDay", UploadDayInvalidKey, Seq(UploadWindow.MinDay, UploadWindow.MaxDay)))
          case (_, Some(None)) =>
            Left(("uploadLastDay", UploadDayInvalidKey, Seq(UploadWindow.MinDay, UploadWindow.MaxDay)))
          case (Some(Some(f)), Some(Some(l))) if f.isAfter(l) => Left(("uploadLastDay", UploadDaysOrderKey, Nil))
          case (Some(Some(f)), Some(Some(l)))                 =>
            val zone = contest.map(_.zone).getOrElse(UploadWindow.FallbackZone)
            Right(Some(UploadWindow.of(UploadWindow.Custom, f, l, zone)))
        }
      case _ => Left(("uploadRule", UploadModeKey, Nil))
    }
  }

  /** A file list over its limits ([[services.distribution.RoundSourceSnapshot.tooLong]]). */
  val SourceListTooLongKey = "round.source.list.too.long"

  /** "Commons category (all its files)" chosen with no category in "Only files in category" (R6b, review F53); a
    * re-apply's check against a recorded source refuses with the same key ([[services.RoundService.sourceRefusal]]).
    */
  val CommonsCategoryRequiredKey: String = RoundService.CommonsCategoryRequiredKey

  def nonEmptySeq[T]: Constraint[Seq[T]] =
    Constraint[Seq[T]]("constraint.required") { o =>
      if (o.nonEmpty) Valid else Invalid(ValidationError("error.required"))
    }

  /** The round's jurors: an existing round's, as they are (the new-round form has none: a new round
    * gets them on its jurors form, the maintainer's decision of 2026-11-16, superseding D4).
    */
  private val jurorsMappingKV = "jurors" -> seq(text)
  val jurorsMapping: Mapping[Seq[String]] = single(jurorsMappingKV)

  /** Extra fields live outside the 22-field mapping: category operation, conflicts of interest,
    * "exclude files rejected by at least N jurors" ("" and "0" are no filter, None) and the
    * order of a top-N from a yes/no previous round, kept only with a top-N (an unknown
    * order is the default; the legacy rule's value, shown for a round from before V72, is none,
    * which a new round's submission from a yes/no round makes the default:
    * [[Round.withExplicitTopOrder]]).
    */
  private val categoryOperation = optional(text).verifying(
    "error.category.operation", _.forall(value => CategoryOperation.fromForm(value).isDefined))

  /** What the second category box does (the choice under "More category options"). */
  private val categoryCombine = optional(text).verifying(
    "error.category.operation", _.forall(value => CategoryCombine.parse(value).isDefined))

  private val validCategories: Constraint[EditRound] = Constraint("constraint.category.rule") { edit =>
    val errors = edit.round.categoryRule.validationErrors
    if (errors.isEmpty) Valid else Invalid(errors.map(key => ValidationError(key)))
  }

  /** A criteria round's criteria (the form's criteria[0..9] selects, by position; the empty
    * ones left out): none, or 1 to 10 of the catalogue, each once, in a rated round. A value
    * that is no id is an unknown criterion. An existing round's criteria posted as stored are
    * not checked: they are not changed, and a legacy criteria round's (V83: more than 10, or a
    * rating that isn't rated) stay as they are while the rest of its form is saved.
    */
  /** "Rejected by at least N" (V93): a mode needs its N, and N a mode (not "no filter"). A client
    * without the mode select (an older page) excludes with its N. That a new round's filter has a
    * chosen previous round whose votes may reject is `RoundController`'s check ([[RejectedByNoSource]]:
    * it reads the previous rounds).
    */
  private val validRejectedBy: Constraint[EditRound] = Constraint("constraint.rejected.by") { edit =>
    val mode = edit.rejectedModeChoice
    val by = edit.rejectedByChoice
    if (mode.exists(m => m != NoRejectedFilter) && by.isEmpty) Invalid(ValidationError(RejectedByCountMissing))
    else if (mode.contains(NoRejectedFilter) && by.isDefined) Invalid(ValidationError(RejectedByWithoutMode))
    else Valid
  }

  /** Whether a new round's "rejected by at least N" has a chosen previous round whose votes may
    * reject ([[Round.rejects]]: a yes/no round, a rated round without criteria). Without one it would
    * leave nothing out ("exclude") or keep nothing ("only"): refused. An edit's previous rounds and
    * filters aren't changed (nor its previous rounds posted): not checked.
    */
  def rejectedByHasSource(round: Round, previous: Seq[Round]): Boolean =
    round.id.isDefined || round.rejectedByFilter.isEmpty || previous.exists(_.rejects)

  val RejectedByCountMissing = "error.rejected.by.count.missing"
  val RejectedByWithoutMode = "error.rejected.by.without.mode"
  val RejectedByNoSource = "error.rejected.by.no.source"

  private val validCriteria: Constraint[EditRound] = Constraint("constraint.criteria") { edit =>
    val round = edit.round
    // a read of its own: a constraint, read while the form is bound, before (outside) its action's read. A new round's
    // only when its checks get to the catalogue; an existing round's stored criteria and the catalogue in one
    val error = round.id match {
      case None =>
        Criterion.validationError(round.criterionIds, round.isRated,
          ids => PoolTxRunner.read(implicit s => CriterionJdbc.existing(ids)))
      case Some(id) =>
        PoolTxRunner.read { implicit s =>
          if (RoundCriterion.idsOf(id) == round.criterionIds) None
          else Criterion.validationError(round.criterionIds, round.isRated, CriterionJdbc.existing(_))
        }
    }
    error.fold[ValidationResult](Valid)(key => Invalid(ValidationError(key, Criterion.MinPerRound, Criterion.MaxPerRound)))
  }

  /** The worst mark (rate -1) only in a rated round without criteria: a yes/no round's -1 is its "no",
    * and a criteria round's votes are per criterion.
    */
  private val validWorstMark: Constraint[EditRound] = Constraint("constraint.worst.mark") { edit =>
    val round = edit.round
    if (!round.worstMark || (round.isRated && round.criterionIds.isEmpty)) Valid
    else Invalid(ValidationError(WorstMarkRatedOnly))
  }

  val WorstMarkRatedOnly: String = RoundService.WorstMarkRatedOnly

  /** A directions or coordinator note text (V119) of at most [[Round.DetailsMaxLength]] UTF-16 code units
    * as stored ([[Round.detailText]]: its line breaks as one character each, as a textarea's `maxlength`
    * counts them). Named as Play's maxLength, so the field gets that `maxlength` (bs.FieldView).
    */
  private val detailLength: Constraint[String] = Constraint[String]("constraint.maxLength", Round.DetailsMaxLength) {
    s =>
      if (Round.detailText(Some(s)).fold(0)(_.length) <= Round.DetailsMaxLength) Valid
      else Invalid(ValidationError("error.maxLength", Round.DetailsMaxLength))
  }

  /** The informational deadline's earliest and latest dates (V119): a typo such as year 20026 is refused. */
  val DeadlineMin: LocalDate = LocalDate.of(2000, 1, 1)
  val DeadlineMax: LocalDate = LocalDate.of(2099, 12, 31)
  val DeadlineInvalidKey = "round.deadline.invalid"

  /** A posted deadline (an `<input type="date">`'s value, ISO 8601 yyyy-MM-dd) from [[DeadlineMin]] to
    * [[DeadlineMax]]; else none (refused by [[deadlineValid]] with the app's own message, in the page's
    * language, not Play's generic date error).
    */
  def deadline(text: String): Option[LocalDate] =
    Try(LocalDate.parse(text.trim)).toOption.filter(d => !d.isBefore(DeadlineMin) && !d.isAfter(DeadlineMax))

  private val deadlineValid: Constraint[String] = Constraint[String]("constraint.round.deadline") { s =>
    if (s.trim.isEmpty || deadline(s).isDefined) Valid
    else Invalid(ValidationError(DeadlineInvalidKey, DeadlineMin.toString, DeadlineMax.toString))
  }

  /** A directions or coordinator note field ([[detailLength]]), as the round form and the jurors form bind it (the
    * setup steps plan D2: the jurors form sets them while the round is being set up).
    */
  val detailMapping: Mapping[Option[String]] = optional(text.verifying(detailLength))

  /** The deadline field ([[deadlineValid]]), as both forms bind it. */
  val deadlineMapping: Mapping[Option[String]] = optional(text.verifying(deadlineValid))

  /** The texts' fields, whose errors a form lists at its top as the round form does. */
  val DetailFields: Set[String] = Set("directions", "coordinatorNote", "deadline")

  /** "Leave out files that are in round(s)" (V95): other rounds of the round's contest, found there,
    * none of its previous rounds and none being distributed now
    * ([[RoundDistributionHandler.excludedRoundsError]], which the service and the job check again).
    * Its contest's rounds are read only when some are chosen. An edit doesn't change them (the
    * select is disabled, posting nothing).
    */
  private val validExcludedRounds: Constraint[EditRound] = Constraint("constraint.exclude.rounds") { edit =>
    val round = edit.round
    // a read of its own (a constraint, read while the form is bound, before its action's read), where some are chosen:
    // the rounds looked up, then those being distributed, each only when the check gets that far
    if (round.excludeRounds.isEmpty) Valid
    else PoolTxRunner.read { implicit s =>
      lazy val found = Round.findByIdsInAnyContest(round.excludeRounds)
      lazy val busy = found.filter(RoundDistributionHandler.distributingNow(_)).flatMap(_.id).toSet
      RoundDistributionHandler.excludedRoundsError(round, _ => found, _.id.exists(busy))
    }.fold[ValidationResult](Valid)(refusal => Invalid(ValidationError(refusal.key, refusal.args: _*)))
  }

  /** An explicit "no filter", distinct from a client omitting the choice and posting the legacy fields.
    */
  val NoRejectedFilter = "none"

  def rejectionFilterValue(mode: RejectedMode, count: Int): String = s"${mode.param}:$count"

  def parseRejectionFilter(value: String): Option[(RejectedMode, Int)] =
    value.split(":", 2) match {
      case Array(mode, count) =>
        for {
          parsedMode <- RejectedMode.parse(mode)
          parsedCount <- count.toIntOption.filter(_ > 0)
        } yield (parsedMode, parsedCount)
      case _ => None
    }

  /** Redisplay the choice on a refused submission from an older page or client. */
  def rejectionFilterField(form: Form[EditRound]): Field = {
    val field = form("rejectionFilter")
    if (field.value.isDefined) field
    else {
      val mode = form("rejectedMode").value
      val count = form("rejectedBy").value.flatMap(_.toIntOption).filter(_ > 0)
      val value = count.filterNot(_ => mode.contains(NoRejectedFilter))
        .fold(NoRejectedFilter)(rejectionFilterValue(RejectedMode.fromStored(mode), _))
      field.copy(value = Some(value))
    }
  }

  /** A posted score threshold ("average file rating at least X", `prev_min_avg_rate`): a number from 0
    * to DECIMAL(10,4)'s largest (V116), rounded to its 4 places; else none. The round form no longer
    * shows the field (one cut control, decided 2026-11-26): it carries a stored round's threshold
    * until the control is loaded, and an older form or a script may post one.
    */
  def threshold(text: String): Option[BigDecimal] =
    Try(BigDecimal(text.trim)).toOption
      // before the rounding, which a huge exponent ("1e100000000") or scale ("1e-100000000") would make
      // take minutes: a value that can't round into range, or of more places than any form posts, is none
      // (cheap: compares by exponent); one just outside the range that rounds into it still counts
      .filter(x => x.scale <= ThresholdMaxScale && x.abs < CutPicker.ThresholdMax + 1)
      .map(_.setScale(CutPicker.ThresholdScale, BigDecimal.RoundingMode.HALF_UP))
      .filter(x => x >= 0 && x <= CutPicker.ThresholdMax)

  /** The decimal places a posted threshold may have before it is rounded to 4 ([[threshold]]). */
  private val ThresholdMaxScale = 32

  /** The criteria selects' values: the chosen ones, by position (-1 for a value that is no id). */
  def criterionIdsOf(values: Seq[String]): Seq[Long] =
    values.map(_.trim).filter(_.nonEmpty).map(_.toLongOption.filter(_ > 0).getOrElse(-1L))

  /** The rounds-to-leave-out select's values, each once, in their order (-1 for a value that is no
    * id, which the form refuses).
    */
  def excludeRoundIdsOf(values: Seq[String]): Seq[Long] = criterionIdsOf(values).distinct

  val editRoundForm: Form[EditRound] = Form(
    mapping(
      "" -> roundMapping,
      "excludeCoi" -> boolean,
      // the round form's category boxes send `categoryCombine`; an older client, `categoryClause`
      "categoryClause" -> categoryOperation,
      "categoryCombine" -> categoryCombine,
      "topBinaryOrder" -> optional(text),
      "rejectedBy" -> optional(text),
      "criteria" -> seq(text),
      "criteriaShown" -> boolean,
      "halfStar" -> boolean,
      // how a rated round scores its files (V90): one of AverageRule's values; a client without it
      // (an older page, a script) gets the default for a new round, an edit keeps the stored one
      // (RoundController.saveRound)
      "averageRule" -> optional(text).verifying("error.invalid", _.forall(AverageRule.parse(_).isDefined)),
      // a rated round's worst mark (V92), with the hidden field saying the form had the checkbox
      // (an unchecked box sends nothing): a client without both keeps an existing round's option
      "worstMark" -> boolean,
      "worstMarkShown" -> boolean,
      // Older pages and scripts can post a mode and count separately. An omitted mode excludes.
      "rejectedMode" -> optional(text).verifying("error.invalid",
        _.forall(m => m == EditRound.NoRejectedFilter || RejectedMode.parse(m).isDefined)),
      "rejectionFilter" -> optional(text).verifying("error.invalid",
        _.forall(value => value == NoRejectedFilter || parseRejectionFilter(value).isDefined)),
      // "Leave out files that are in round(s)" (V95): round ids, checked by validExcludedRounds
      "excludeRounds" -> seq(text),
      "topUpWaiting" -> boolean,
      // the round's track label (V115, round lineage decision 4): empty is the automatic track; with
      // the hidden field saying the form had it, so a client without both keeps an existing round's.
      // Not `track`: that is the Rounds page's Track filter, which the form's action carries
      // (RoundsFilter.fromForm reads a posted field first). At most round.track's length (V115) as typed, the
      // input's maxlength (ColumnLength), which Round.trackLabel's trim only shortens
      "trackLabel" -> optional(text.verifying(ColumnLength(Round.TrackMaxLength))),
      "trackShown" -> boolean,
      "sourceMode" -> optional(text),
      "sourceFileList" -> optional(text),
      "sourceControlsShown" -> boolean,
      // the directions for jurors, the coordinator note and the informational deadline (V119, round editing
      // parity plan R2), with the hidden field saying the form had them: a client without it keeps an
      // existing round's. The deadline a date (yyyy-MM-dd, an <input type="date">'s value); none if empty
      // and the upload-date rule (V121, R3a): no rule, the contest's dates or a custom range of days, with
      // the hidden field saying the form had the choice (a new round, a re-apply): a client without it, or
      // any other edit, keeps the round's rule. The days and the contest's period checked by the controller
      // (EditRound.uploadWindowOf), only for a custom range: a hidden panel's day never refuses another choice
      "" -> tuple(
        "directions" -> detailMapping,
        "coordinatorNote" -> detailMapping,
        "deadline" -> deadlineMapping,
        "detailsShown" -> boolean,
        "uploadRule" -> optional(text(maxLength = 16)),
        "uploadFirstDay" -> optional(text(maxLength = 32)),
        "uploadLastDay" -> optional(text(maxLength = 32)),
        "uploadRuleShown" -> boolean,
        "uploadSaveAnyway" -> boolean,
        // "Also add these files to the contest's files" (R6a): beside File list and beside Add extra files
        "listToContest" -> boolean,
        "extrasToContest" -> boolean,
        // and beside Commons category (R6b): the same choice for that source's files
        "categoryToContest" -> boolean,
        // "Yes, add them" under each (V123, the workflow review's Q9): the box of the chosen source's panel counts
        "listToContestConfirmed" -> boolean,
        "categoryToContestConfirmed" -> boolean,
        "extrasToContestConfirmed" -> boolean)
    )(
      (edit, excludeCoi, selected, combine, topOrder, rejectedBy, criteria, criteriaShown, halfStar, averageRule,
          worstMark,
          worstMarkShown, rejectedMode, rejectionFilter, excludeRounds, topUpWaiting, track, trackShown, sourceMode,
          sourceFileList, sourceControlsShown, details) => {
        val configured = (selected, combine.flatMap(CategoryCombine.parse)) match {
          // the round form's two boxes and its choice: the rule they mean, stored as the operation
          // select stored it (an exclusion's category as the first operand)
          case (None, Some(choice)) =>
            val rule = CategoryBoxes(edit.round.category, edit.round.excludeCategory, choice).rule
            edit.round.copy(category = rule.first, excludeCategory = rule.second,
              categoryClause = rule.operation.storedValue)
          case (None, None)     => edit.round // Older clients omitted the clause; retain their inference.
          case (Some(value), _) =>
            val operation = CategoryOperation.fromForm(value).get
            if (operation == CategoryOperation.Unrestricted)
              edit.round.copy(category = None, excludeCategory = None, categoryClause = None)
            else edit.round.copy(categoryClause = operation.storedValue,
              excludeCategory = edit.round.excludeCategory.filter(_ => operation.requiresSecond))
        }
        val combined = rejectionFilter.flatMap(parseRejectionFilter)
        val rejectedModeChoice =
          rejectionFilter.map(_ => combined.fold(NoRejectedFilter)(_._1.param)).orElse(rejectedMode)
        val rejectedByChoice =
          if (rejectionFilter.isDefined) combined.map(_._2) else rejectedBy.flatMap(_.toIntOption).filter(_ > 0)
        edit.copy(criteriaShown = criteriaShown, rejectedModeChoice = rejectedModeChoice,
          rejectedByChoice = rejectedByChoice,
          round = configured.copy(excludeCoi = excludeCoi,
            topBinaryOrder = edit.round.topImages.flatMap(_ => BinaryOrder.ofForm(topOrder)),
            prevRejectedBy = rejectedByChoice.filterNot(_ => rejectedModeChoice.contains(NoRejectedFilter)),
            prevRejectedMode = RejectedMode.fromStored(rejectedModeChoice),
            criterionIds = criterionIdsOf(criteria), halfStar = halfStar,
            averageRule = averageRule.flatMap(AverageRule.parse).getOrElse(AverageRule.Default),
            worstMark = worstMark && worstMarkShown, excludeRounds = excludeRoundIdsOf(excludeRounds),
            track = Round.trackLabel(track),
            directions = Round.detailText(details._1), coordinatorNote = Round.detailText(details._2),
            deadline = details._3.flatMap(EditRound.deadline)),
          averageRuleShown = averageRule.isDefined, worstMarkShown = worstMarkShown, topUpWaiting = topUpWaiting,
          trackShown = trackShown, sourceMode = sourceMode,
          sourceFileList = sourceFileList.filter(_.trim.nonEmpty), sourceControlsShown = sourceControlsShown,
          detailsShown = details._4,
          upload = Option.when(details._8)(UploadChoice(details._5.getOrElse(UploadWindow.NoRule),
            details._6, details._7)),
          uploadShown = details._8, uploadSaveAnyway = details._9,
          toContest = RoundService.ToContest(
            if (sourceMode.contains(RoundSourceSnapshot.CommonsCategory)) details._12
            else details._10,
            details._11),
          toContestConfirmed =
            if (sourceMode.contains(RoundSourceSnapshot.CommonsCategory)) details._14
            else details._13,
          extrasToContestConfirmed = details._15)
      })(edit =>
      Some((edit, edit.round.excludeCoi, Some(edit.round.categoryRule.operation.formValue), None,
        edit.round.topImages.filter(_ > 0).map(_ => edit.round.topOrderParam),
        edit.round.rejectedByFilter.map(_.toString),
        edit.round.criterionIds.map(_.toString), edit.criteriaShown, edit.round.halfStar,
        Some(edit.round.averageRule.param), edit.round.worstMark, edit.worstMarkShown,
        Some(edit.round.rejectedByFilter.fold(NoRejectedFilter)(_ => edit.round.prevRejectedMode.param)),
        Some(edit.round.rejectedByFilter.fold(NoRejectedFilter)(rejectionFilterValue(edit.round.prevRejectedMode, _))),
        edit.round.excludeRounds.map(_.toString), edit.topUpWaiting, edit.round.track, edit.trackShown, edit.sourceMode,
        edit.sourceFileList, edit.sourceControlsShown,
        (edit.round.directions, edit.round.coordinatorNote, edit.round.deadline.map(_.toString), edit.detailsShown,
          Some(edit.uploadChoice.mode), edit.uploadChoice.firstDay, edit.uploadChoice.lastDay, edit.uploadShown,
          // the setting's box ticked in both panels (File list, Commons category): switching the source carries it
          edit.uploadSaveAnyway, edit.toContest.list, edit.toContest.extras, edit.toContest.list,
          edit.toContestConfirmed, edit.toContestConfirmed, edit.extrasToContestConfirmed))))
      .verifying(validCategories)
      .verifying(validCriteria)
      .verifying(validRejectedBy)
      .verifying(validWorstMark)
      .verifying(validExcludedRounds)
      .verifying("round.source.mode.required",
        edit =>
          ((!edit.sourceControlsShown && edit.sourceMode.isEmpty) || edit.sourceMode.exists {
            // previous rounds with another source: their own message, at the previous rounds (below), with
            // this one too for a category source with no category the round takes its files from
            case "all" | "list" => true
            case "category"     => RoundSourceSnapshot.includesCategory(edit.round)
            // a Commons category (R6b): chosen; a missing category is said at its box (below, review F53)
            case RoundSourceSnapshot.CommonsCategory => true
            case "previous"                          => edit.round.previousIds.nonEmpty
            case _                                   => false
          }))
      // a Commons category chosen with no category the round takes its files from: said at "Only files in category"
      .verifying(CommonsCategoryRequiredKey,
        edit =>
          !edit.sourceMode.contains(RoundSourceSnapshot.CommonsCategory) ||
            RoundSourceSnapshot.includesCategory(edit.round))
      // previous rounds chosen (a panel the admin left: without a script it still posts them) while
      // another source is: said at the previous rounds, whose panel then shows
      .verifying("round.source.previous.unused",
        edit =>
          edit.round.previousIds.isEmpty ||
            !edit.sourceMode.exists(
              Set("all", "category", "list", RoundSourceSnapshot.CommonsCategory)))
      // all contest files with a category the round only takes files from is the category source
      .verifying("round.source.all.category",
        edit =>
          !(edit.sourceMode.contains("all") &&
            RoundSourceSnapshot.includesCategory(edit.round)))
      .verifying("round.source.list.required",
        edit =>
          !edit.sourceMode.contains("list") ||
            edit.sourceFileList.exists(RoundSourceSnapshot.readable))
      // a list over its limits, with them: its own message
      .verifying(Constraint[EditRound]("round.source.list.too.long") { edit =>
        if (edit.sourceMode.contains("list") && edit.sourceFileList.exists(
            RoundSourceSnapshot.tooLong))
          Invalid(ValidationError(SourceListTooLongKey, RoundSourceSnapshot.MaxLines,
            RoundSourceSnapshot.MaxChars))
        else Valid
      })
  )

  /** `form` as the cut list ranks it (RoundController.cutList): a rating the form refuses (Rating with the box empty or
    * out of range, an unknown vote type, an older client's `rates` that is no rating) replaced by `ratesId`, the form
    * bound again; else `form`. The cut ranks the previous rounds' files, whatever this round's rating. The options that
    * depend on the rating (the worst mark, the criteria: a yes/no round takes neither) are left out of that binding,
    * so they don't refuse it either (CodeRabbit on #286); they rank nothing. Only the cut list binds this: a save
    * validates and shows the form as posted.
    */
  def withRating(form: Form[EditRound], ratesId: Int): Form[EditRound] =
    if (!form.errors.exists(RatingChoice.isAnyRatingError)) form
    else editRoundForm.bind(RatingChoice.replaced(form.data, ratesId)
      .filterNot { case (key, _) => key == "worstMark" || key.startsWith("criteria[") })

  /** The category boxes as the form shows them: `form` with the boxes' values in `source` and
    * `excludeCategory`, its errors kept, and the choice under "More category options".
    */
  final case class CategoryView(form: Form[EditRound], combine: CategoryCombine) {

    /** A category in either box: the Media filtering section opens by itself. */
    def hasCategory: Boolean = Seq("source", "excludeCategory").exists(form(_).value.exists(_.trim.nonEmpty))

    /** The errors of the choice, or of an older client's operation: shown under the choice, which is open then. */
    def choiceErrors: Seq[FormError] = form("categoryCombine").errors ++ form("categoryClause").errors
  }

  /** The boxes of a form: a round's rule (the form filled from it carries its operation) or an older
    * client's operation in the boxes it is saved from ([[CategoryBoxes.ofRule]], an exclusion's
    * category in the second box); the boxes and choice of a refused form as posted; an older
    * client's boxes without an operation as they were read (its inference); an invalid operation's
    * boxes as posted, its error shown under the choice.
    */
  def categoryBoxes(form: Form[EditRound]): CategoryView = {
    def value(key: String) = form(key).value.filter(_.trim.nonEmpty)
    def shown(boxes: CategoryBoxes) = CategoryView(
      form.copy(data = (form.data -- Seq("source", "excludeCategory")) ++
        boxes.first.map("source" -> _) ++ boxes.second.map("excludeCategory" -> _)),
      boxes.combine)
    val selected = form("categoryClause").value.filter(_.nonEmpty)
    val posted = form("categoryCombine").value.flatMap(CategoryCombine.parse)
    selected.flatMap(CategoryOperation.fromForm) match {
      case Some(operation) =>
        shown(CategoryBoxes.ofRule(CategoryRule(operation,
          Option.when(operation.requiresFirst)(value("source")).flatten,
          Option.when(operation.requiresSecond)(value("excludeCategory")).flatten)))
      case None if selected.isDefined || posted.isDefined => CategoryView(form, posted.getOrElse(CategoryCombine.Default))
      case None =>
        shown(CategoryBoxes.ofRule(CategoryRule.fromStored(form("source").value, form("excludeCategory").value, None)))
    }
  }

  private def roundMapping: Mapping[EditRound] =
    mapping(
      "id" -> optional(longNumber),
      "number" -> longNumber,
      // at most round.name's length (V3): a longer name is a field error, not the database's
      "name" -> optional(text.verifying(ColumnLength(Round.NameMaxLength))),
      "contest" -> longNumber,
      // the hidden field is always "jury" (editRound.scala.html); a contest role, never root or a list (G1)
      "roles" -> text.verifying("error.invalid", User.isContestRole(_)),
      // absent when no juror is chosen (round-form.js disables the select, which then sends nothing):
      // each file to all jurors, the only choice then
      "distribution" -> default(number, 0),
      // the vote type and a rating's highest rate (`voteType`, `maxRate`), or an older client's `rates`: the rates id
      "" -> of(RatingChoice.required),
      "fileList" -> optional(text),
      "minMpx" -> text,
      "previousRound" -> seq(text),
      "minJurors" -> optional(text),
      "minAvgRate" -> optional(text.verifying("error.invalid", s => s.trim.isEmpty || EditRound.threshold(s).isDefined)),
      "source" -> WikiTitle.optionalCategoryMapping,
      "excludeCategory" -> WikiTitle.optionalCategoryMapping,
      "regions" -> seq(text),
      "minSize" -> text,
      jurorsMappingKV,
      "newImages" -> boolean,
      "monumentIds" -> optional(text),
      "topImages" -> optional(number(min = 1)),
      "specialNomination" -> optional(text),
      "mediaType" -> text
    )(applyEdit)(unapplyEdit)
      .verifying(
        "error.previous.rounds.mixed.type",
        editRound => {
          val ids = editRound.round.previousIds
          // a read of its own: a constraint, read while the form is bound, before its action's read
          ids.sizeIs < 2 || PoolTxRunner.read(implicit s =>
            Round.sameRateType(Round.findByIds(editRound.round.contestId, ids)))
        }
      )

  def applyEdit(
      id: Option[Long],
      num: Long,
      name: Option[String],
      contest: Long,
      roles: String,
      distribution: Int,
      rates: Int,
      fileList: Option[String],
      minMpx: String,
      previousRounds: Seq[String],
      prevSelectedBy: Option[String],
      prevMinAvgRate: Option[String],
      category: Option[String],
      excludeCategory: Option[String],
      regions: Seq[String],
      minImageSize: String,
      jurors: Seq[String],
      newImages: Boolean,
      monumentIds: Option[String],
      topImages: Option[Int],
      specialNomination: Option[String],
      mediaType: String
  ): EditRound = {
    val previousRoundIds = previousRounds.flatMap(s => Try(s.trim.toLong).toOption)
    val round = new Round(
      id,
      num,
      name,
      contest,
      Set(roles),
      distribution,
      Round.ratesById(rates),
      limits = RoundLimits(),
      minMpx = Try(minMpx.toInt).toOption,
      previous = Option.when(previousRoundIds.nonEmpty)(previousRoundIds.mkString(",")),
      // "0", the old form's no filter (old bookmarks or forms), is no filter: None
      prevSelectedBy = prevSelectedBy.flatMap(s => Try(s.toInt).toOption).filter(_ > 0),
      prevMinAvgRate = prevMinAvgRate.flatMap(EditRound.threshold),
      category = category,
      excludeCategory = excludeCategory,
      regions = if (regions.nonEmpty) Some(regions.mkString(",")) else None,
      minImageSize = Try(minImageSize.toInt).toOption,
      // whitespace only is no filter (None), as empty is
      monuments = monumentIds.filter(_.trim.nonEmpty),
      topImages = topImages,
      specialNomination = specialNomination.filter { name =>
        ContestJuryJdbc.findById(contest).exists { c =>
          c.name == "Wiki Loves Monuments" && c.country == "Ukraine" &&
            SpecialNomination.nominations.filter(_.years.contains(c.year)).exists(_.name == name)
        }
      },
      mediaType = Option(mediaType).filterNot(_ == MediaType.All)
    ).withFixedCategories
    EditRound(round, jurors.flatMap(s => Try(s.toLong).toOption), fileList.filter(_.trim.nonEmpty), newImages)
  }

  def unapplyEdit(editRound: EditRound): Option[
    (
        Option[Long],
        Long,
        Option[String],
        Long,
        String,
        Int,
        Int,
        Option[String],
        String,
        Seq[String],
        Option[String],
        Option[String],
        Option[String],
        Option[String],
        Seq[String],
        String,
        Seq[String],
        Boolean,
        Option[String],
        Option[Int],
        Option[String],
        String
    )
  ] = {
    val round = editRound.round.withFixedCategories
    val categories = round.categoryRule
    Some(
      (
        round.id,
        round.number,
        round.name,
        round.contestId,
        round.roles.head,
        round.distribution,
        round.rates.id,
        editRound.fileList,
        round.minMpx.fold("No")(_.toString),
        round.previousIds.map(_.toString),
        round.selectedByFilter.map(_.toString),
        round.prevMinAvgRate.map(_.bigDecimal.stripTrailingZeros.toPlainString),
        categories.first,
        categories.second,
        round.regionIds,
        round.minImageSize.fold("No")(_.toString),
        editRound.jurors.map(_.toString),
        editRound.newImages,
        round.monuments,
        // a stored 0 is no top-N: filled as such, the field (at least 1) doesn't block a save
        round.topImages.filter(_ > 0),
        round.specialNomination,
        round.mediaType.getOrElse(MediaType.All)
      )
    )
  }
}
