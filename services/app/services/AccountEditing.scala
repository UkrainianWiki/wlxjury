package services

import db.scalikejdbc.{SeriesAdminJdbc, User, UserContestJdbc}
import scalikejdbc.DBSession

/** Who may edit another account. */
object AccountEditing {

  /** `UserController.canEditAccount` again, read with the transaction's session under the
    * account's row lock (`account` as locked): root, oneself, or an admin of every contest the
    * account is in or worked in, never a root account.
    */
  def mayEditAccountNow(actor: User, account: User)(implicit session: DBSession): Boolean =
    actor.hasRole(User.ROOT_ROLE) || actor.id == account.id || !User.isProtectedTarget(account) && {
      // real Admin rows, and the contests the actor's live series grants reach (CA17)
      val adminOf = UserContestJdbc.findByUser(actor.getId).filter(_.role == User.ADMIN_ROLE).map(_.contestId).toSet ++
        SeriesAdminJdbc.seriesAccountContests(actor.getId)
      (UserContestJdbc.findByUser(account.getId).map(_.contestId) ++ User.contestsWorkedIn(account.getId))
        .forall(adminOf.contains)
    }
}
