package services

import db.scalikejdbc.{ContestJuryJdbc, ImageJdbc, TxRunner}
import org.intracer.wmua.{ContestJury, ThumbSizes}
import scalikejdbc.DBSession
import services.LocalImageCacheService.SwitchCost
import services.jobs.{Job, JobJdbc, JobScheduler}

import javax.inject.{Inject, Singleton}

/** "Switch to standard sizes" (the own-gallery plan §3.5, Q8): what it costs, told before it starts, and its job
  * ([[ThumbSwitchHandler]]).
  */
@Singleton
class ThumbSwitchService @Inject() (jobs: JobScheduler, cache: LocalImageCacheService, tx: TxRunner) {

  /** The contest's scheme and its switch's job, if one is queued or running, read in the action's read. */
  def status(contestId: Long)(implicit session: DBSession): (ThumbSizes, Option[Job]) =
    (ContestJuryJdbc.thumbSizes(contestId), JobJdbc.activeByDedupeKey(ThumbSwitchHandler.dedupeKey(contestId)))

  /** What switching the contest's files costs ([[LocalImageCacheService.switchCost]]): its files read in the action's
    * read, counted against the cache's registry. None while the registry is still read at the start.
    */
  def cost(contest: ContestJury)(implicit session: DBSession): Option[SwitchCost] =
    cache.switchCost(ImageJdbc.findByContest(contest))

  /** Queues the contest's switch, by `by`: the job (Right), or the switch already queued or running (Left). */
  def start(contestId: Long, by: Long): Either[Job, Job] = {
    val job = tx.localTx(implicit session => jobs.enqueue(ThumbSwitchHandler.newJob(contestId, by)))
    job.foreach(j => jobs.started(j.id))
    job
  }
}
