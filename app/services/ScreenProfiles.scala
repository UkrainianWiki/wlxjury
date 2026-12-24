package services

import db.scalikejdbc.{ScreenProfileJdbc, TxRunner, User}
import org.intracer.wmua.ScreenProfile

import javax.inject.{Inject, Singleton}

/** The accounts' coarse screen profiles ([[ScreenProfile]], the own-gallery plan §3.5): what a juror's gallery reports
  * by script, stored for the account itself only.
  */
@Singleton
class ScreenProfiles @Inject() (tx: TxRunner) {

  /** Stores the profile the account `userId` reported, in a transaction of its own, unless it is the stored one. The
    * account's row is locked first (db practices §7.1: `users`, then its child rows), so that two reports of one
    * account (two tabs' first visits) take turns and only the first sees a change; a retired account stores none.
    *
    * @return whether it changed: none stored before, or another one
    */
  def report(userId: Long, profile: ScreenProfile): Boolean =
    tx.localTx { implicit session =>
      User.lockRow(userId).exists(_.deletedAt.isEmpty) && {
        val changed = !ScreenProfileJdbc.find(userId).contains(profile)
        if (changed) ScreenProfileJdbc.save(userId, profile)
        changed
      }
    }
}
