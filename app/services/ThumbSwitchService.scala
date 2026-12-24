package services

import db.scalikejdbc.{ContestJuryJdbc, ImageJdbc, TxRunner}
import org.intracer.wmua.{ContestJury, ThumbSizes}
import scalikejdbc.DBSession
import services.LocalImageCacheService.SwitchCost
import services.jobs.{Job, JobJdbc, JobScheduler, JobStatus}

import javax.inject.{Inject, Singleton}
import scala.util.control.NoStackTrace

/** "Switch to standard sizes" (the own-gallery plan §3.5, Q8): what it costs, told before it starts, and its job
  * ([[ThumbSwitchHandler]]).
  */
@Singleton
class ThumbSwitchService @Inject() (jobs: JobScheduler, cache: LocalImageCacheService, tx: TxRunner) {

  /** The contest's scheme and its switch ([[ThumbSwitchService.Status]]), read in the action's read: the one holding
    * its key, else the latest (an older failed switch retried after a newer one was cancelled holds the key).
    */
  def status(contestId: Long)(implicit session: DBSession): ThumbSwitchService.Status = {
    val running = JobJdbc.activeByDedupeKey(ThumbSwitchHandler.dedupeKey(contestId))
    val ended =
      if (running.isDefined) None else JobJdbc.ofContest(contestId, Seq(ThumbSwitchHandler.Kind), 1).headOption
    ThumbSwitchService.Status(ContestJuryJdbc.thumbSizes(contestId), running,
      ended.filter(j => j.isFailed || j.status == JobStatus.Cancelled))
  }

  /** What switching the contest's files costs ([[LocalImageCacheService.switchCost]]): its files read in the action's
    * read, counted against the cache's registry. None while the registry is still read at the start.
    */
  def cost(contest: ContestJury)(implicit session: DBSession): Option[SwitchCost] =
    cache.switchCost(ImageJdbc.findByContest(contest))

  /** Queues the contest's switch, by `by`: the job, or why not. Decided in the queuing transaction (db practices §5.4),
    * after the job's insert: a switch that has just ended committed its flip with its end, so once its key is free the
    * contest's stored scheme says it switched, whatever the cache still says; then the insert is rolled back.
    */
  def start(contestId: Long, by: Long): Either[ThumbSwitchService.Refused, Job] =
    try {
      val job = tx.localTx { implicit session =>
        jobs.enqueue(ThumbSwitchHandler.newJob(contestId, by)) match {
          case Left(active) => throw ThumbSwitchService.Refusal(ThumbSwitchService.Running(active))
          case Right(_) if ContestJuryJdbc.storedThumbSizes(contestId) == ThumbSwitchHandler.Target =>
            throw ThumbSwitchService.Refusal(ThumbSwitchService.AlreadyStandard)
          case Right(job) => job
        }
      }
      jobs.started(job.id)
      Right(job)
    } catch { case ThumbSwitchService.Refusal(why) => Left(why) }
}

object ThumbSwitchService {

  /** The contest's thumbnail scheme and its latest switch: `running` while queued or running, else `ended` if it
    * failed or was cancelled (the files page shows it, with its Retry), none once it is done.
    */
  final case class Status(sizes: ThumbSizes = ThumbSizes.Legacy, running: Option[Job] = None,
      ended: Option[Job] = None)

  /** Why a switch isn't queued ([[ThumbSwitchService.start]]). */
  sealed trait Refused

  /** The contest's thumbnails are at the standard sizes already. */
  case object AlreadyStandard extends Refused

  /** The contest's switch is queued or running: `job`. */
  final case class Running(job: Job) extends Refused

  /** Rolls the queuing transaction back with its reason. */
  private final case class Refusal(why: Refused) extends RuntimeException with NoStackTrace
}
