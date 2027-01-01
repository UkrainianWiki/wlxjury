package services.jobs

/** What a job does, for its status line's label and its status JSON: a message key and its arguments, made a text in
  * the reader's language where it is shown (`views.JobTitleText`). Computed from the job's row each time, never
  * stored: a job row from before a title changed is shown with the new one.
  */
sealed trait JobTitle {
  def key: String
  def args: Seq[Any]
}

object JobTitle {

  /** A title that names no round ("Importing files from {0}"). No argument sits after the word "round". */
  final case class Plain(key: String, args: Seq[Any] = Nil) extends JobTitle

  /** A title about the round with id `round` (the job's subject): the key's `{0}` is the round's label, as its heading
    * names it ("round 3", "round “Final”", `views.RoundLabel`), put in where the title is shown; `args` are `{1}` on.
    * No other argument sits after the word "round", and never the round's id (`security.output.RoundArgIdsSpec`).
    */
  final case class OfRound(key: String, round: Option[Long], args: Seq[Any] = Nil) extends JobTitle

  /** The title of a job whose kind has no handler here (`{0}`: its kind). */
  val KindKey = "job.title.kind"
}
