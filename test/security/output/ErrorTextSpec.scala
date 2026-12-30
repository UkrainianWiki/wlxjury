package security
package output

import org.specs2.mutable.Specification

/** G13 (N9, P1 6): users see message keys and a logged reference, never an exception's text.
  * A throwable's message (`getMessage`, `getLocalizedMessage`) in `app/` is read only in a log
  * call or at a reviewed site that tests it and never shows it.
  */
class ErrorTextSpec extends Specification {
  sequential

  /** File, and how many of its reads of a message are not in a log call, with why. */
  private val Allowed: Map[String, (Int, String)] = Map(
    "app/controllers/RoundController.scala" ->
      (1 -> "refusal: the text of our own `require` on the round's settings (no driver text), shown on the form"),
    "app/services/jobs/Job.scala" -> (1 -> "isDuplicateActive: tests for the dedupe index's name"),
    "app/db/scalikejdbc/DbErrors.scala" ->
      (1 -> "isDeadlock / lock wait timeout: tests the driver's text, for JobScheduler.isTransient and CriteriaRate"),
    "app/services/RoundService.scala" -> (1 -> "submit: tests for the submit token's unique index"),
    "app/db/scalikejdbc/CriterionJdbc.scala" ->
      (1 -> "addIn: tests for the unique index on a criterion's name, answered by a message key"),
    "app/controllers/UserController.scala" ->
      (1 -> "isDuplicateKey: tests for users.email's unique key (1062, key `email`), answered by a message key"),
    "app/services/distribution/RoundListCsv.scala" ->
      (1 -> "unclosedQuote: tests FastCSV's unclosed-quote failure (#258), answered by a message key with the row")
  )

  private val Message = """\.get(?:Localized)?Message\b""".r
  private val LogCall = """\b(?:logger|log|Logger)\.(?:info|warn|error|debug|trace)\(""".r

  /** How many reads of a message in `text` are not inside a log call's arguments. */
  private def outsideLogCalls(text: String): Int = {
    val spans = LogCall.findAllMatchIn(text).map(c => c.end -> (c.end + SourceScan.callText(text, c.end).length)).toList
    Message.findAllMatchIn(text).count(m => !spans.exists { case (from, to) => m.start >= from && m.start < to })
  }

  private lazy val sources = SourceScan.files("app", ".scala", ".html")

  /** The files of `app/` with a read of a message outside a log call, and how many. */
  private lazy val counts: Map[String, Int] = (for {
    source <- sources
    outside = outsideLogCalls(source.text)
    if outside > 0
  } yield source.path -> outside).toMap

  private val JobUpdate = """JobJdbc\s*\.\s*update\s*\(""".r
  private val StoredMessage = """get(?:Localized)?Message""".r

  /** Each `JobJdbc.update(` call, where it is (file:line) and its whole argument text. */
  private def jobUpdates(in: Seq[SourceScan.Source]): Seq[(String, String)] = for {
    source <- in
    call <- JobUpdate.findAllMatchIn(source.text).toList
  } yield s"${source.path}:${source.lineOf(call.start)}" -> SourceScan.callText(source.text, call.end)

  /** The `JobJdbc.update` calls that pass a throwable's message anywhere in their arguments. */
  private def storedMessages(in: Seq[SourceScan.Source]): Seq[String] =
    jobUpdates(in).collect { case (where, args) if StoredMessage.findFirstIn(args).nonEmpty => where }

  "a throwable's message" should {
    "be read only in a log call or at a reviewed site" in {
      counts.filterNot { case (path, n) => Allowed.get(path).exists(_._1 >= n) } must beEmpty
    }

    "be found by the scan in every reviewed file (it is not vacuous)" in {
      (Allowed.keySet -- counts.keySet) aka "reviewed files where the scan finds no read of a message" must beEmpty
    }

    "count a read as logged only inside the log call's arguments (R227-2)" in {
      outsideLogCalls("""logger.warn(s"failed: ${e.getMessage}")""") === 0
      outsideLogCalls("logger.warn(\n  s\"failed: \" +\n    e.getMessage)") === 0
      outsideLogCalls("""logger.info("x"); val m = e.getMessage""") === 1
      outsideLogCalls("logger.info(\"x\")\nval m = e.getLocalizedMessage") === 1
    }

    "never be stored as a job's error" in {
      storedMessages(sources) must beEmpty
    }

    "be flagged when stored as a job's error, in any argument of the call (it is not vacuous)" in {
      val stored = Seq(
        "JobJdbc.update(jobId, JobStatus.Failed, state, p, Some(e.getMessage))",
        "JobJdbc.update(jobId, JobStatus.Failed, state, progressOf(j), Some(e.getMessage))",
        "JobJdbc.update(job.id, JobStatus.Cancelled, Json.toJsObject(st),\n  progressOf(job), Some(t.getLocalizedMessage))"
      ).zipWithIndex.map { case (t, i) => SourceScan.Source(s"app/services/T$i.scala", t) }
      storedMessages(stored) === stored.map(s => s"${s.path}:1")
    }

    "see the job updates of the scheduler and of the services that cancel a job (it is not vacuous)" in {
      jobUpdates(sources).map(_._1.takeWhile(_ != ':')).toSet must contain(allOf(
        "app/services/jobs/JobScheduler.scala", "app/services/AccountJoin.scala",
        "app/services/distribution/RoundMembershipService.scala"))
    }
  }
}
