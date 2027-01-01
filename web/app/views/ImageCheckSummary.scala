package views

import play.api.i18n.Messages
import services.distribution.{ImageCheckState, RoundImageCheckHandler}
import services.jobs.Job

import java.time.{Instant, ZoneOffset}

/** A finished `round_image_check` job's outcome as one line, from what
  * [[RoundImageCheckHandler]] keeps in the job's state (message keys only, no raw JSON):
  * "Repair of every round's file list (job 29, 2026-11-12): 1,823 rounds checked, no mismatches".
  */
object ImageCheckSummary {

  /** The messages that name the repair: each key for one round's, its `.all` for every round's ([[key]]). */
  val Bases: Seq[String] = Seq("queued", "running", "status", "result").map("round.images.check." + _)

  /** Every key of [[Bases]], both forms (the messages completeness spec). */
  val Keys: Seq[String] = Bases.flatMap(b => Seq(b, s"$b.all"))

  /** `base` (one of [[Bases]]) for one round's repair, `base.all` for every round's. */
  def key(base: String, all: Boolean): String = if (all) s"$base.all" else base

  /** The job repairs every round's file list (root's from the Rounds page), not one round's. */
  def isAll(job: Job): Boolean = RoundImageCheckHandler.roundOf(job).isEmpty

  /** The summary; None if the job's state can't be read (not shown as "no mismatches"). */
  def text(job: Job)(implicit messages: Messages): Option[String] =
    job.state.validate[ImageCheckState].asOpt.map(summary(job, _))

  private def summary(job: Job, st: ImageCheckState)(implicit messages: Messages): String = {
    val all = isAll(job)
    val counts = Seq(
      "added" -> st.added,
      "status.fixed" -> st.statusFixed,
      "removed" -> st.removed,
      "monument.fixed" -> st.monumentFixed,
      "orphans" -> st.orphansArchived,
      "not.repaired" -> (st.notMarkedDeleted + st.dqWithVotes),
      "skipped" -> st.skipped.size.toLong
    ).filter(_._2 > 0).map { case (key, n) => messages(s"round.images.check.$key", n) }
    val outcome = (if (all) Seq(messages("round.images.check.rounds", st.rounds)) else Nil) :+
      (if (counts.isEmpty) messages("round.images.check.clean") else counts.mkString(", "))
    messages(key("round.images.check.result", all), job.id.toString, date(job.finishedAt.getOrElse(job.createdAt)),
      outcome.mkString(", "))
  }

  private def date(at: Instant): String = at.atZone(ZoneOffset.UTC).toLocalDate.toString
}
