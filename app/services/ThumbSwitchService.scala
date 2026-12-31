package services

import db.scalikejdbc.{ContestJuryJdbc, ContestThumbSizes, ImageJdbc, TxRunner}
import play.api.Logger
import scalikejdbc.DBSession
import services.LocalImageCacheService.SwitchCost
import services.jobs.{Job, JobJdbc, JobScheduler, JobStatus}
import ua.org.wikimedia.wlx.jury.{ContestJury, ThumbSizes}

import javax.inject.{Inject, Singleton}
import scala.util.control.NoStackTrace

/** "Switch to standard sizes" (the own-gallery plan §3.5, Q8): what it costs, told before it starts, and its job
  * ([[ThumbSwitchHandler]]); and "Switch back to legacy sizes", which needs no job.
  */
@Singleton
class ThumbSwitchService @Inject() (jobs: JobScheduler, cache: LocalImageCacheService, tx: TxRunner) {

  private val logger = Logger(getClass)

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

  /** Switches the contest back to the legacy sizes, by `by`, or says why not. Nothing to fill: the legacy widths stay on
    * disk (the cleanup keeps both schemes, Q13), and a miss fills at the contest's scheme. One transaction, which locks
    * only the contest's row (the flip's update), after reading its switch: refused while one is queued or running, so
    * that a switch never flips the contest to standard after it is switched back. The switch's last step holds its job
    * and then the contest, and the job is running until that step commits, so this read sees it running until then;
    * once it has committed, this flips the contest it switched. Its cached scheme is dropped after the commit
    * (db practices §3.4).
    */
  def switchBack(contestId: Long, by: Long): Either[ThumbSwitchService.Refused, Unit] = {
    val result = tx.localTx { implicit session =>
      JobJdbc.activeByDedupeKey(ThumbSwitchHandler.dedupeKey(contestId)) match {
        case Some(active) => Left(ThumbSwitchService.Running(active))
        case None         =>
          if (ContestJuryJdbc.setThumbSizes(contestId, ThumbSizes.Legacy)) Right(())
          else Left(ThumbSwitchService.AlreadyLegacy)
      }
    }
    if (result.isRight) {
      ContestThumbSizes.invalidate(contestId)
      logger.info(s"thumb_sizes_switched_back contestId=$contestId accountId=$by")
    }
    result
  }
}

object ThumbSwitchService {

  /** The contest's thumbnail scheme and its latest switch: `running` while queued or running, else `ended` if it
    * failed or was cancelled (the files page shows it, with its Retry), none once it is done.
    */
  final case class Status(sizes: ThumbSizes = ThumbSizes.Legacy, running: Option[Job] = None,
      ended: Option[Job] = None)

  /** Why a switch isn't queued ([[ThumbSwitchService.start]]), or a contest isn't switched back
    * ([[ThumbSwitchService.switchBack]]).
    */
  sealed trait Refused

  /** The contest's thumbnails are at the standard sizes already. */
  case object AlreadyStandard extends Refused

  /** The contest's thumbnails are at the legacy sizes already ([[ThumbSwitchService.switchBack]]). */
  case object AlreadyLegacy extends Refused

  /** The contest's switch is queued or running: `job`. */
  final case class Running(job: Job) extends Refused

  /** The message key that tells why. */
  def messageKey(why: Refused): String = why match {
    case AlreadyStandard => "thumbs.switch.already"
    case AlreadyLegacy   => "thumbs.legacy.already"
    case Running(_)      => "thumbs.switch.running"
  }

  /** Rolls the queuing transaction back with its reason. */
  private final case class Refusal(why: Refused) extends RuntimeException with NoStackTrace
}
