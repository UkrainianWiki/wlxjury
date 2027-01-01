package views

import play.api.i18n.Messages
import services.distribution.RoundQuorum

/** What a change of a round's jurors per file does, in plain words, before the table (round/jurors/quorum.scala.html,
  * the preview on "Jurors and voting"): the tasks added and removed, the votes kept, and the outcome per file. Lines of
  * message keys and arguments, so that the cases (lower, raise, every juror, no task changing) read in a spec without a page.
  */
object QuorumSummary {

  /** One sentence: its element id's suffix (`round-quorum-summary-<id>`), its key and arguments. */
  final case class Line(id: String, key: String, args: Seq[Any])

  val NoneKey = "round.quorum.summary.none"
  val AddedKey = "round.quorum.summary.added"
  val RemovedKey = "round.quorum.summary.removed"
  val VotesKey = "round.quorum.summary.votes"
  val AtKey = "round.quorum.summary.at"
  val AboveKey = "round.quorum.summary.above"
  val AllKey = "round.quorum.summary.all"

  /** To every juror, when some files are held by an eligible juror only aside (restored with the row still set aside):
    * those files don't go to that juror again (review of #295).
    */
  val AllAsideKey = "round.quorum.summary.all.aside"

  /** Files that can't reach N, by reason: shown as before, now in the summary. */
  val ShortKey = "round.quorum.short"

  /** Every key of the summary (the messages completeness spec). */
  val Keys: Seq[String] = Seq(NoneKey, AddedKey, RemovedKey, VotesKey, AtKey, AboveKey, AllKey, AllAsideKey, ShortKey)

  /** The sentences, in order: what happens to tasks and votes (or that nothing does), then the files afterwards. */
  def lines(plan: RoundQuorum.Plan): Seq[Line] = {
    val tasks =
      if (!plan.changes) Seq(Line("none", NoneKey, Nil))
      else
        Seq(Line("added", AddedKey, Seq(plan.added)), Line("removed", RemovedKey, Seq(plan.removed, plan.removedDeparted)),
          Line("votes", VotesKey, Nil))
    val files =
      if (plan.to <= 0)
        Seq(if (plan.heldAside > 0) Line("all", AllAsideKey, Seq(plan.heldAside)) else Line("all", AllKey, Nil))
      else
        Option.when(plan.atTarget > 0)(Line("at", AtKey, Seq(plan.atTarget, plan.to))).toSeq ++
          plan.aboveRange.map { case (min, max) =>
            Line("above", AboveKey, Seq(plan.aboveFiles, plan.to, if (min == max) s"$min" else s"$min–$max"))
          } ++
          Option.when(plan.shortFiles > 0)(Line("short", ShortKey,
            Seq(plan.shortFiles, plan.to,
              plan.shortBy(RoundQuorum.Reason.Jurors), plan.shortBy(RoundQuorum.Reason.Author))))
    tasks ++ files
  }

  def text(line: Line)(implicit messages: Messages): String = Messages(line.key, line.args: _*)
}
