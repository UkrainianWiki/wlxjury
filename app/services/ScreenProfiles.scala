package services

import db.scalikejdbc.{ScreenProfileJdbc, TxRunner}
import org.intracer.wmua.ScreenProfile

import javax.inject.{Inject, Singleton}

/** The accounts' coarse screen profiles ([[ScreenProfile]], the own-gallery plan §3.5): what a juror's gallery reports
  * by script, stored for the account itself only.
  */
@Singleton
class ScreenProfiles @Inject() (tx: TxRunner) {

  /** Stores the profile the account `userId` reported, in a transaction of its own, unless it is the stored one.
    *
    * @return whether it changed: none stored before, or another one
    */
  def report(userId: Long, profile: ScreenProfile): Boolean =
    tx.localTx { implicit session =>
      val changed = !ScreenProfileJdbc.find(userId).contains(profile)
      if (changed) ScreenProfileJdbc.save(userId, profile)
      changed
    }
}
