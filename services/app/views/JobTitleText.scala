package views

import db.scalikejdbc.Round
import play.api.i18n.Messages
import services.jobs.JobTitle

/** A job's title ([[JobTitle]]) as its status line's label and its status JSON show it, in the reader's language. */
object JobTitleText {

  /** What stands for a round that no longer exists, or a job with no round recorded: its id is no name. */
  val GoneRound = "?"

  /** `title`'s text; a round it names by its label ([[RoundLabel.of]]): one of `rounds` (the page's, so that a page of
    * many jobs reads none), else read; [[GoneRound]] for a round that no longer exists.
    */
  def apply(title: JobTitle, rounds: Seq[Round] = Nil)(implicit messages: Messages): String = title match {
    case JobTitle.Plain(key, args)          => messages(key, args: _*)
    case JobTitle.OfRound(key, round, args) =>
      val label = round
        .flatMap(id => rounds.find(_.id.contains(id)).orElse(Round.findById(id)))
        .fold(GoneRound)(RoundLabel.of(_))
      messages(key, (label +: args): _*)
  }
}
