package views

import db.scalikejdbc.Round
import play.api.libs.json.Json

/** The Directions button of a juror's gallery and large view (snippets/roundDirections, the
  * maintainer's decision of 2026-12-01, round editing parity plan R2): a round's informational
  * deadline, its directions for jurors and, for those who see its organisation info
  * (`showNote`: [[db.scalikejdbc.User.canViewOrgInfo]] of the round), its coordinator note (V119),
  * in a dialog the button opens.
  */
object RoundDirections {

  /** The coordinator note the viewer may see: none unless `showNote`. */
  def note(round: Round, showNote: Boolean): Option[String] = round.coordinatorNote.filter(_ => showNote)

  /** Whether there is anything to show the viewer: a deadline, directions, or a note they may see. */
  def shown(round: Round, showNote: Boolean): Boolean =
    round.deadline.nonEmpty || round.directions.nonEmpty || note(round, showNote).nonEmpty

  /** The version of what the viewer is shown, for round-directions.js's unread mark: 16 hex digits
    * of the SHA-256 of the deadline, the directions and the visible note as canonical JSON (each
    * null when absent), by [[services.SettingsHash]], the one place that hashes such a fingerprint,
    * so that a change to any of them brings the mark back. Not a secret: compared for equality only.
    * A juror's version never depends on the note they don't see.
    */
  def version(round: Round, showNote: Boolean): String =
    services.SettingsHash.of(Json.obj(
      "deadline" -> round.deadline.map(_.toString),
      "directions" -> round.directions,
      "note" -> note(round, showNote))).take(16)
}
