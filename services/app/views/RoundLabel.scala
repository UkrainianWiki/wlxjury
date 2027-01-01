package views

import db.scalikejdbc.Round
import play.api.i18n.{Messages, MessagesImpl}
import services.jobs.JobError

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

  /** An argument after the word "round" in a message's English text, alone (`{1}`, not `{1,number}`): a round. */
  private val RoundArg = """(?i)\bround \{\s*(\d+)\s*\}""".r

  /** The arguments of `key` that name a round: those its English text (`messages.en`, the one every language
    * translates) puts right after the word "round" ("round {0}", "Round {1}"), alone. None when the pattern can't
    * be read (a [[Messages]] other than Play's).
    *
    * The convention every message keeps: an argument right after "round" is a round's **number**. A round's id, or
    * any other text that names a round (a stored label such as "Final (#17)"), is written otherwise: "This round
    * (id {0})", "A round, {0}, …". Else [[relabel]] would read an id as a number and name another round.
    * `security.output.RoundArgIdsSpec` checks the refusals and job errors built in `app/`, every message a page looks up (an
    * argument there must read as a round's label or number) and every job title ([[JobTitleText]]).
    */
  def roundArgs(key: String)(implicit messages: Messages): Set[Int] = messages match {
    case impl: MessagesImpl =>
      val all = impl.messagesApi.messages
      Seq("en", "default").iterator.flatMap(code => all.get(code).flatMap(_.get(key))).nextOption()
        .fold(Set.empty[Int])(pattern => RoundArg.findAllMatchIn(pattern).map(_.group(1).toInt).toSet)
    case _ => Set.empty
  }

  /** `args` of message `key` as a page names its rounds: an argument that names a round ([[roundArgs]]) and is the
    * number of one of `rounds` (the round at hand first; its contest's others where the caller has them, e.g. a
    * later round that takes its files) becomes that round's label; any other as it is (a round the caller doesn't
    * have keeps its number). For a refusal the page shows now, in the reader's language; never for an error stored
    * in a job row, whose round may have been renamed or deleted since.
    */
  def relabel(key: String, args: Seq[Any], rounds: Seq[Round])(implicit messages: Messages): Seq[Any] = {
    val at = roundArgs(key)
    if (at.isEmpty) args
    else {
      val byNumber = rounds.reverse.map(r => r.number.toString -> r).toMap
      args.zipWithIndex.map { case (a, i) => if (at(i)) byNumber.get(a.toString).fold(a)(of(_)) else a }
    }
  }

  /** A service's refusal (a [[JobError]] not stored in a job) as the page names its rounds: [[relabel]]. */
  def message(error: JobError, rounds: Seq[Round])(implicit messages: Messages): String =
    error.copy(args = relabel(error.key, error.args, rounds).map(_.toString)).message
}
