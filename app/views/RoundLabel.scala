package views

import db.scalikejdbc.Round
import play.api.i18n.Messages

/** How running text names a round, after a word such as "Round" (the maintainer, 2026-12-02): a named round
  * by its name in the language's quotes ([[NamedKey]]: “Final”, «Фінал», « Finale »), a round with no name
  * by its number ("Round 3"). Its number alone is no name: it shows only on the Rounds page, and a number
  * in parentheses read as a count ("Round 3 (3)"). Plain text: Messages and Twirl escape it as any argument.
  */
object RoundLabel {

  /** The quotes around a round's name, one pattern per language. */
  val NamedKey = "round.label.named"

  def of(round: Round)(implicit messages: Messages): String = of(round.number, round.name)

  /** For a round's number and name where no [[Round]] is at hand (a name posted with a form). */
  def of(number: Long, name: Option[String])(implicit messages: Messages): String =
    name.map(_.trim).filter(_.nonEmpty).fold(number.toString)(n => messages(NamedKey, n))
}
