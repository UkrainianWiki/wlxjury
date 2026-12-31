package services

import db.scalikejdbc.{Round, ScreenProfileJdbc, TxRunner, User}
import services.ThumbPrefetchHandler.widthClass
import services.jobs.JobScheduler
import ua.org.wikimedia.wlx.jury.ScreenProfile

import javax.inject.{Inject, Singleton}

/** The accounts' coarse screen profiles ([[ScreenProfile]], the own-gallery plan §3.5): what a juror's gallery reports
  * by script, stored for the account itself only, and the paced prefetch a juror's first profile queues.
  */
@Singleton
class ScreenProfiles @Inject() (tx: TxRunner, jobs: JobScheduler) {

  /** Stores the profile the account `userId` reported, in a transaction of its own, unless it is the stored one. The
    * account's row is locked first (db practices §7.1: `users`, then its child rows), so that two reports of one
    * account (two tabs' first visits) take turns and only the first sees a change; a retired account stores none.
    *
    * A first profile, or one that takes other widths ([[ThumbPrefetchHandler.widthClass]]: not 2 to 3; the width
    * bucket doesn't change the sizes), asks in the same transaction for the paced prefetch of each of the juror's open
    * rounds in a contest at the standard sizes ([[ThumbPrefetchHandler.request]]): one per round, a round's active
    * one covering the juror's files then. Started once committed.
    *
    * @return whether it changed: none stored before, or another one
    */
  def report(userId: Long, profile: ScreenProfile): Boolean = {
    val (changed, queued) = tx.localTx { implicit session =>
      if (!User.lockRow(userId).exists(_.deletedAt.isEmpty)) (false, Nil)
      else {
        val before = ScreenProfileJdbc.find(userId)
        val changed = !before.contains(profile)
        if (changed) ScreenProfileJdbc.save(userId, profile)
        val queued =
          if (before.exists(b => widthClass(b.density) == widthClass(profile.density))) Nil
          else
            for {
              (roundId, contestId) <- Round.openStandardOfJuror(userId)
              job <- ThumbPrefetchHandler.request(roundId, contestId, Seq(userId), Some(userId)).toSeq
              queued <- jobs.enqueue(job).toOption.toSeq
            } yield queued
        (changed, queued)
      }
    }
    queued.foreach(job => jobs.started(job.id))
    changed
  }
}
