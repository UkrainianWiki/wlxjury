package services.jobs

import play.api.i18n.{Messages, MessagesImpl}
import play.api.libs.json.{Json, OFormat}

import scala.util.Try

/** Why a job failed, as `job.error` stores it and the status shows it: a message key, its
  * arguments, and for a crash the reference of the log line that holds the exception. Never
  * an exception's text (driver or Commons client messages: SQL with values, host names);
  * that goes only to the log.
  *
  * @param args      the message's arguments before the reference (numbers, ids)
  * @param reference the logged reference, the message's last argument
  */
final case class JobError(key: String, args: Seq[String] = Nil, reference: Option[String] = None) {

  /** The message, its arguments as stored; one its pattern formats as a number (`{i,choice,…}`, a
    * plural, or `{i,number…}`) is passed as one, so that "1 juror" and "2 jurors" can differ. Every
    * other stays text (ids and round numbers aren't grouped as "12,345").
    */
  def message(implicit messages: Messages): String = {
    val numeric = JobError.numericArgs(key)
    val values: Seq[Any] = args.zipWithIndex.map { case (a, i) =>
      if (numeric(i)) a.toLongOption.getOrElse(a) else a
    }
    messages(key, (values ++ reference): _*)
  }

  /** For logs and exceptions of our own: the key, its arguments and the reference. */
  def describe: String =
    (key +: args).mkString(" ") + reference.fold("")(r => s" ref=$r")

  def encode: String = Json.stringify(Json.toJson(this)(JobError.format))
}

object JobError {

  /** A step or its preparation crashed: the exception is logged with this reference. */
  val CrashedKey = "job.error.reference"

  /** A text stored before job errors were keys (an exception's message): not shown. */
  val UnknownKey = "job.error.unknown"

  /** The count check's words before it had its own (args: the round's id, its files, the files expected): no longer
    * written; a job row stored with it still renders.
    */
  val CountMismatchKey = "job.error.count.mismatch"

  /** The count check after a job added a round's files: the round has another number of files than expected (args:
    * the round's number, its files, the files expected).
    */
  val CountTotalKey = "job.error.count.total"

  /** The count check after a job added a round's files: the total came out right, but the round has another number
    * of the files this job added than expected (args: the round's number, those files, the files expected).
    */
  val CountOwnKey = "job.error.count.own"

  /** A distribute ended with files of its round left without jurors (its end check; args: the round's number, the
    * files).
    */
  val DistributeLeftKey = "job.error.distribute.left"

  /** A distribute's "Also give out the files waiting for a juror" ended with waiting files a juror could still
    * take (args: the round's number, the files).
    */
  val DistributeWaitingKey = "job.error.distribute.waiting"

  /** A distribute's end checks: files left for its Retry, no count that differs. */
  val DistributeEndKeys: Set[String] = Set(DistributeLeftKey, DistributeWaitingKey)

  /** Its runs kept ending without an outcome (`jobs.maxAttempts` claims): given up. */
  val AttemptsKey = "job.error.attempts"

  def crashed(reference: String): JobError = JobError(CrashedKey, reference = Some(reference))

  def attemptsExhausted(attempts: Int, reference: String): JobError =
    JobError(AttemptsKey, Seq(attempts.toString), Some(reference))

  implicit val format: OFormat[JobError] = Json.using[Json.WithDefaultValues].format[JobError]

  private val NumericArg = """\{\s*(\d+)\s*,\s*(?:choice|number)""".r

  /** The arguments `key`'s pattern in the messages' language formats as numbers (its raw pattern, as
    * Play looks it up: the language's code, the language, then the defaults); none when the pattern
    * can't be read.
    */
  def numericArgs(key: String)(implicit messages: Messages): Set[Int] = messages match {
    case impl: MessagesImpl =>
      val all = impl.messagesApi.messages
      val lang = impl.lang
      Seq(lang.code, lang.language, "default", "default.play").iterator
        .flatMap(code => all.get(code).flatMap(_.get(key))).nextOption()
        .fold(Set.empty[Int])(pattern => NumericArg.findAllMatchIn(pattern).map(_.group(1).toInt).toSet)
    case _ => Set.empty
  }

  /** Keys of a handler's refusals by its own checks, stored as they are and shown as the form
    * shows them: the round distribution's rounds to leave out (V95), a top N in a tie, a source preview's
    * list gone.
    */
  val RefusalKeys: Set[String] = services.distribution.RoundDistributionHandler.ExcludeRoundsKeys ++
    // a top N cutting inside a tie, refused by the job's Rank step (the save's backstop), as the form says it; and a top N
    // a source preview's job refuses once it has looked up first uploads (no file ranked, fewer files than N): only that
    // job stores these two
    services.distribution.RoundSourcePreviewHandler.CutRefusalKeys +
    // a list's source preview whose proposed version is no longer kept (R2b PR 2, V120)
    services.distribution.SourcePreview.ListGoneKey +
    // a Commons category source with no file, or over the files a version takes (R6b)
    services.distribution.RoundDistributionHandler.CategoryEmptyKey +
    services.distribution.RoundDistributionHandler.CategoryTooLargeKey +
    // a Commons category source Commons failed to count or list, or whose name is no title (R6b)
    services.distribution.RoundDistributionHandler.CategoryUnavailableKey +
    services.distribution.RoundDistributionHandler.CategoryInvalidKey ++
    // R4's apply of a source edit refused as it runs (its preview out of date, the round no longer editable)
    services.distribution.RoundMembershipHandler.RefusalKeys ++
    // R5's change of the jurors per file refused as it runs (the round finished, its N changed, too few jurors)
    services.distribution.RoundQuorum.RefusalKeys ++
    // a disqualify or requalify of conflicts of interest refused as it runs: a change of the round half applied
    services.distribution.RoundConflictsHandler.RefusalKeys

  /** A stored `job.error`; anything that isn't one of ours (an older row's exception text)
    * reads as [[UnknownKey]], so it is never shown.
    */
  def decode(stored: String): JobError =
    Try(Json.parse(stored).as[JobError]).toOption
      .filter(e => e.key.startsWith("job.error.") || RefusalKeys.contains(e.key))
      .getOrElse(JobError(UnknownKey))
}
