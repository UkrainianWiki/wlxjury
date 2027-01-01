package views

import db.scalikejdbc.Round

import scala.util.hashing.MurmurHash3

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

  /** The version of what the viewer is shown, for round-directions.js's unread mark: 8 hex digits
    * of a MurmurHash3 of the deadline, the directions and the visible note in a canonical text (each
    * part marked present or absent, the parts apart by NUL), so that a change to any of them brings
    * the mark back. Not a secret and not cryptographic: an unread mark compared for equality only,
    * where a rare collision at worst hides the dot once. A juror's version never depends on the
    * note they don't see.
    */
  def version(round: Round, showNote: Boolean): String = {
    val text = Seq(round.deadline.map(_.toString), round.directions, note(round, showNote))
      .map(_.fold("0")("1" + _)).mkString(0.toChar.toString)
    f"${MurmurHash3.stringHash(text) & 0xffffffffL}%08x"
  }
}
