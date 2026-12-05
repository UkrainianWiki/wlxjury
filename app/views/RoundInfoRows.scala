package views

import controllers.RoundInfo
import db.scalikejdbc.RoundChanges
import db.scalikejdbc.RoundChanges.{AlsoToContestField, TrackField}
import play.api.i18n.Messages
import play.api.libs.json.{JsNull, JsValue}

/** The Round info page's rows (round info plan §5): each logged setting ([[RoundChanges.Fields]]) is a row of one
  * group, in the group's order, or left out with a reason ([[LeftOut]]); RoundInfoRowsSpec checks that every setting is
  * one or the other, so a setting added to the form is not forgotten here. A row's label is the change log's
  * ([[RoundChangeText.label]]), its value the change log's text of it ([[RoundChangeText.value]]), but for a few that
  * read better as the other pages show them ([[text]]).
  */
object RoundInfoRows {

  val Round: Seq[String] = Seq("name", TrackField)
  /** Directions for jurors, coordinator note, deadline (V119). */
  val About: Seq[String] = Seq("directions", "coordinatorNote", "deadline")
  /** Beside the file source (a row of its own, not a setting of [[RoundChanges.Fields]]). */
  val Files: Seq[String] = Seq("previous", "prevSelectedBy", "prevRejectedBy", "prevRejectedMode", "prevMinAvgRate",
    "topImages", "topBinaryOrder", "category", "excludeCategory", "categoryClause", "regions", "monuments",
    "minImageSize", "minMpx", "mediaType", "specialNomination", "excludeRounds", "uploadDates", AlsoToContestField)
  val Conflicts: Seq[String] = Seq("excludeCoi")
  val Rating: Seq[String] = Seq("rates", "averageRule", "worstMark", "criteria")
  /** Beside the number of jurors (a row of its own). */
  val Jurors: Seq[String] = Seq("distribution")

  /** The groups by their id (the section's id and its heading's message, `round.info.group.<id>`). */
  val Groups: Seq[(String, Seq[String])] = Seq("round" -> Round, "about" -> About, "files" -> Files,
    "conflicts" -> Conflicts, "rating" -> Rating, "jurors" -> Jurors)

  /** The settings left out, with why. */
  val LeftOut: Map[String, String] = Map(
    "active" -> "the head's status (open to jurors or not)",
    "status" -> "the head's status (being set up, held by a job)",
    "halfStar" -> "on no page: a new round takes it from the contest's latest criteria round")

  /** A row's help link: its form field's topic (plan §5, "Help links"); the name has none (D3's exception). */
  val Topics: Map[String, String] = Map(
    TrackField -> "tracks", "directions" -> "round-directions", "coordinatorNote" -> "coordinator-note",
    "deadline" -> "round-deadline", "prevRejectedBy" -> "rejection-filter", "topImages" -> "top-files",
    "category" -> "categories", "excludeCategory" -> "category-second", "categoryClause" -> "category-options",
    "excludeRounds" -> "leave-out-rounds", "uploadDates" -> "upload-dates", AlsoToContestField -> "files-to-contest",
    "excludeCoi" -> "leave-out-conflicts", "averageRule" -> "score-rule",
    "worstMark" -> "worst-mark", "criteria" -> "criteria", "distribution" -> "jurors-per-file",
    // help links P3: every setting (decision D3)
    "previous" -> "previous-rounds", "prevSelectedBy" -> "selected-by", "prevRejectedMode" -> "rejection-filter",
    "prevMinAvgRate" -> "top-files", "topBinaryOrder" -> "top-files-binary", "regions" -> "regions",
    "monuments" -> "regions", "minImageSize" -> "min-size", "minMpx" -> "min-size", "mediaType" -> "media-type",
    "specialNomination" -> "special-nomination", "rates" -> "rating-type")

  /** The file source row's topic. */
  val SourceTopic = "file-source"

  /** The filters: their default reads "No filtering", as the form's. */
  private val Filters: Set[String] = Set("category", "regions", "monuments", "minImageSize", "minMpx", "mediaType",
    "specialNomination")

  private def stored(s: RoundChanges.Snapshot, field: String): JsValue = s.getOrElse(field, JsNull)

  /** Whether the row applies to the round: the previous rounds' vote filters only with previous rounds, the rejected
    * files' mode with its filter, the order of the top files with them, the second category and the combination
    * only when set, "Also add these files to the contest's files" only for a list or a Commons category source (as
    * the form), the score, worst mark and criteria only for a rated round, the criteria not at all while they are
    * turned off ([[services.CriteriaSwitch]]) for a round that has none.
    */
  def shown(field: String, info: RoundInfo, s: RoundChanges.Snapshot): Boolean = field match {
    case "prevSelectedBy" | "prevRejectedBy" | "prevMinAvgRate" | "topImages" => info.round.previousIds.nonEmpty
    case "prevRejectedMode"                    => stored(s, "prevRejectedBy") != JsNull
    case "topBinaryOrder"                      => stored(s, "topImages") != JsNull && stored(s, field) != JsNull
    case "excludeCategory" | "categoryClause"  => stored(s, field) != JsNull
    case AlsoToContestField                    => info.source.flatMap(_.mode).exists(services.distribution.RoundSourceSnapshot.Checked)
    case "criteria" | "averageRule" | "worstMark" => ratingShown(field, info.round, info.edit, info.criteria.nonEmpty)
    case _                                     => true
  }

  /** Whether a row of the Rating group applies to the round ([[shown]]; "Jurors and voting"'s rating too): the score,
    * worst mark and criteria only for a rated round, the criteria not at all while they are turned off for a round
    * that has none (`hasCriteria`).
    */
  def ratingShown(field: String, round: db.scalikejdbc.Round, edit: controllers.RoundEditState, hasCriteria: Boolean): Boolean =
    field match {
      case "criteria"                  => round.isRated && !(edit.criteriaOff && !hasCriteria)
      case "averageRule" | "worstMark" => round.isRated
      case _                           => true
    }

  /** The field where a distributed round's rating can still change ([[controllers.RoundEditState]]'s locks): its type
    * if it can (on the round form, or, given out, on "Jurors and voting": [[controllers.SettingLock.Elsewhere]]), else a
    * rated round's file score or worst mark; None if none can. Round info links it: a round given out at "Jurors and
    * voting"'s Rating section, another at the round form's field; else the type's reason.
    */
  def ratingEditField(round: db.scalikejdbc.Round, edit: controllers.RoundEditState): Option[String] =
    if (edit.rates.editable || edit.rates.isInstanceOf[controllers.SettingLock.Elsewhere]) Some("voteType_field")
    else if (round.isRated && edit.scoreRule.editable) Some("averageRule_field")
    else if (round.isRated && edit.worstMark.editable) Some("worstMark_field")
    else None

  /** A row's value as text (the rows whose value is markup, the previous rounds', those left out and the directions'
    * and note's, are the template's).
    */
  def text(field: String, info: RoundInfo, s: RoundChanges.Snapshot)(implicit messages: Messages): String = field match {
    case TrackField if stored(s, field) == JsNull =>
      TrackChip.automatic(info.round.getId, info.rounds).fold(messages("round.track.automatic.new"))(t =>
        messages("round.track.automatic", t))
    case "uploadDates"  => UploadDates.rule(info.round.uploadWindow)
    case "distribution" =>
      if (info.round.distribution > 0) messages("each.file.to.i.juror.s", info.round.distribution)
      else messages("each.file.to.all.jurors")
    case f if Filters(f) && stored(s, f) == JsNull => messages("no.filter")
    case f => RoundChangeText.value(f, stored(s, f))
  }
}
