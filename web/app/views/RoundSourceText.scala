package views

import play.api.i18n.Messages

/** A round's file source in one line ([[views.html.snippets.roundSource]]): its texts start with "Source: " in each
  * language (`round.source.summary.*`); beside a row already labelled "File source" (the Round info page) they are
  * shown without it (`bare`).
  */
object RoundSourceText {

  /** The texts' common start in the viewer's language: `round.source.summary.all`'s up to its first colon, with the
    * spaces after it ("Source: ", "Source : ").
    */
  private def prefix(implicit messages: Messages): Option[String] = {
    val all = messages("round.source.summary.all")
    val colon = all.indexOf(':')
    Option.when(colon > 0)(all.substring(0, colon + 1))
  }

  /** `key`'s text with `args`; `bare`: without the common start, when it has it. */
  def text(key: String, args: Seq[Any], bare: Boolean)(implicit messages: Messages): String = {
    val t = messages(key, args: _*)
    prefix.filter(p => bare && t.startsWith(p)).fold(t)(p => t.substring(p.length).trim)
  }
}
