package services

import db.scalikejdbc._
import play.api.Configuration
import scalikejdbc.DBSession
import services.distribution.{RoundConflictsHandler, RoundConflictsService}
import services.jobs.{Job, JobError}
import services.jobs.{JobJdbc, JobScheduler, JobStatus}

/** Disqualifying and requalifying a round's conflicts of interest in a spec as the app does it since part 1 of
  * docs/plans/2026-12-06-disqualify-open-round.md: [[RoundConflictsService]] queues a `round_conflicts` job under the
  * round's lock and an inline scheduler runs it to its end, in the caller's thread. The answer says what happened, and
  * each caller asserts what it expects: `Right` the files the job disqualified (or requalified), it having ended Done;
  * `Left` a key: the refusal in the tab's words, none of the files asked left to do (`coi.disqualify.stale`,
  * `coi.requalify.stale`), or the job's failure. Nothing is turned into success.
  */
object TestConflicts {

  private val distribution = TestRoundServices.handler()
  private val handler = new RoundConflictsHandler(Configuration.empty)
  private val scheduler =
    new JobScheduler(Seq(handler, distribution), JobScheduler.Settings(mode = JobScheduler.Mode.Inline))
  private val service = new RoundConflictsService(scheduler)

  private def dq(roundId: Long): Set[Long] =
    PoolTxRunner.read(implicit s => RoundImageJdbc.disqualified(roundId)).map(_.pageId).toSet

  /** The round's conflicts (`only` those, if given) disqualified by `by`; with `excludeCoi`, as the round form's tick
    * ([[RoundConflictsService.leaveOutIn]]: the flag too).
    */
  def disqualify(roundId: Long, by: User, only: Option[Set[Long]] = None, excludeCoi: Boolean = false)
      : Either[String, Seq[Long]] =
    run(roundId, by,
      (round, s) =>
        if (excludeCoi) service.leaveOutIn(by, round)(s)
        else service.queueIn(by, round, RoundConflictsHandler.Action.Disqualify,
          only.fold[RoundConflictsService.Selection](RoundConflictsService.Selection.All)(ids =>
            RoundConflictsService.Selection.Pages(ids.toSeq.sorted)),
          None, RoundConflictsHandler.Source.Tab)(s))(
      (before, after) => (after -- before).toSeq.sorted)

  /** The round's disqualified files among `pageIds` requalified by `by` with `reason`. */
  def requalify(roundId: Long, pageIds: Seq[Long], by: User,
      reason: String = RoundConflicts.RequalifyReason.MistakenMatch): Either[String, Seq[Long]] =
    run(roundId, by,
      (round, s) =>
        service.queueIn(by, round, RoundConflictsHandler.Action.Requalify,
          RoundConflictsService.Selection.Pages(pageIds), Some(reason), RoundConflictsHandler.Source.Tab)(s))(
      (before, after) => (before -- after).toSeq.sorted)

  private def run(roundId: Long, by: User,
      queue: (Round, DBSession) => Either[JobError, Job])(
      files: (Set[Long], Set[Long]) => Seq[Long]): Either[String, Seq[Long]] =
    Round.findById(roundId) match {
      case None        => Left("error.round.not.found")
      case Some(round) =>
        val before = dq(roundId)
        WriteTx.write(s => queue(round, s)) match {
          case Left(e)    => Left(e.key)
          case Right(job) =>
            scheduler.started(job.id)
            val done = PoolTxRunner.read(implicit s => JobJdbc.findById(job.id)).get
            if (done.status != JobStatus.Done) Left(done.failure.fold(done.status)(_.key))
            else Right(files(before, dq(roundId)))
        }
    }
}
