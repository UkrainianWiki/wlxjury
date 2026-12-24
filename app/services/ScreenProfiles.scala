package services

import db.scalikejdbc.{Round, ScreenProfileJdbc, TxRunner, User}
import org.intracer.wmua.ScreenProfile
import services.jobs.JobScheduler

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
    * A first profile, or one of another density class (the width bucket doesn't change the sizes), queues in the same
    * transaction the paced prefetch of the juror's files of each of their open rounds in a contest at the standard
    * sizes ([[ThumbPrefetchHandler]]), under a key of the round and the account: a prefetch of theirs still queued
    * or running there is not queued again. Started once committed.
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
          if (before.exists(_.density == profile.density)) Nil
          else
            for {
              (roundId, contestId) <- Round.openStandardOfJuror(userId)
              job <- ThumbPrefetchHandler.newJob(roundId, contestId, Seq(userId), s"account$userId", Some(userId)).toSeq
              queued <- jobs.enqueue(job).toOption.toSeq
            } yield queued
        (changed, queued)
      }
    }
    queued.foreach(job => jobs.started(job.id))
    changed
  }
}
