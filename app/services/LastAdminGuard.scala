package services

import db.scalikejdbc.{SeriesAdminJdbc, User, UserContestJdbc}
import scalikejdbc.DBSession

/** The last-admin guard (docs/plans/2026-12-10-remove-contest-member.md, D2): nobody but root changes the role of a
  * contest's last admin to anything else, "No role" included. The last admin: the contest has no other Admin
  * membership and no other account's live series grant that gives Admin there. An admin may demote themselves or
  * another admin while another one remains. Root administers every contest, so root's change is never refused.
  *
  * Read in the role change's transaction, after the changed account's users row is locked for update. The account's
  * own membership is read first, plainly: every writer of a membership holds its account's users row for update, so
  * at READ COMMITTED it is as committed now. Only a change away from a stored Admin role goes on to lock the
  * contest's Admin memberships for update ([[UserContestJdbc.lockAdmins]]): of two admins demoting each other at once
  * the second waits for the first and then sees one admin left, and its own change is refused; any other role change
  * locks nothing more.
  *
  * Series grants are read without a lock (`series_admin`, root's and series admins' to give, revoke or mark for
  * confirmation). The accepted gap: a grant revoked or marked for confirmation by root (`SeriesAdmins.revoke`,
  * `markToConfirm`), or revoked by a join's clash (`SeriesAdmins.onJoin`), in the same moment as the last Admin
  * membership is demoted can leave the contest with no admin but root.
  */
object LastAdminGuard {

  /** The refusal's message key (Edit user's Role field). */
  val RefusedKey = "user.role.last.admin"

  /** Whether `actor`'s change of `targetId`'s role in the contest to `newRole` is refused: `actor` isn't root and the
    * change leaves the contest without an admin ([[leavesNoAdmin]]).
    */
  def refuses(actor: User, targetId: Long, contestId: Long, newRole: String)(implicit session: DBSession): Boolean =
    !actor.hasRole(User.ROOT_ROLE) && leavesNoAdmin(targetId, contestId, newRole)

  /** Whether setting `targetId`'s role in the contest to `newRole` leaves the contest without an admin: `targetId`'s
    * membership is Admin now ([[isAdmin]], a plain read under its users row's lock), `newRole` is another role,
    * `targetId` holds the contest's only Admin membership (read under [[UserContestJdbc.lockAdmins]]), and no other
    * account's live series grant gives Admin there. The caller holds `targetId`'s users row for update.
    * `locking = false`: the same read without locks, for a page that only shows the answer (a GET).
    */
  def leavesNoAdmin(targetId: Long, contestId: Long, newRole: String, locking: Boolean = true)(implicit
      session: DBSession): Boolean =
    newRole != User.ADMIN_ROLE && isAdmin(targetId, contestId) && {
      val admins = if (locking) UserContestJdbc.lockAdmins(contestId) else UserContestJdbc.adminIds(contestId)
      admins.forall(_ == targetId) && !seriesAdministered(contestId, targetId)
    }

  /** Whether the account's membership of the contest is exactly Admin, as committed (a plain read). */
  def isAdmin(accountId: Long, contestId: Long)(implicit session: DBSession): Boolean =
    UserContestJdbc.find(accountId, contestId).exists(_.role == User.ADMIN_ROLE)

  /** Whether another account than `targetId` administers the contest by a live series grant: a holder in
    * [[SeriesAdminJdbc.liveForContest]] whose grant reaches the contest as Admin as the account rules read it
    * ([[SeriesAdminJdbc.seriesAccountContests]]: the grant's start year, a live contest, no Juror row there). Plain
    * reads (the gap is in the object's doc).
    */
  private def seriesAdministered(contestId: Long, targetId: Long)(implicit session: DBSession): Boolean =
    SeriesAdminJdbc.liveForContest(contestId).map(_.userId).distinct.filter(_ != targetId)
      .exists(holder => SeriesAdminJdbc.seriesAccountContests(holder).contains(contestId))
}
