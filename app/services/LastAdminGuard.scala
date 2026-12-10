package services

import db.scalikejdbc.{ContestJuryJdbc, SeriesAdminJdbc, User, UserContestJdbc}
import scalikejdbc.DBSession

/** The last-admin guard (docs/plans/2026-12-10-remove-contest-member.md, D2): nobody but root changes the role of a
  * contest's last admin to anything else, "No role" included. The last admin: the contest has no other Admin
  * membership and no live series admin grant that gives Admin there. An admin may demote themselves or another admin
  * while another one remains. Root administers every contest, so root's change is never refused.
  *
  * Read in the role change's transaction, after the changed account's users row is locked: the contest's Admin
  * memberships are locked for update ([[UserContestJdbc.lockAdmins]]), so of two admins demoting each other at once
  * the second waits for the first and then sees one admin left: its own change is refused.
  */
object LastAdminGuard {

  /** The refusal's message key (Edit user's Role field). */
  val RefusedKey = "user.role.last.admin"

  /** Whether `actor`'s change of `targetId`'s role in the contest to `newRole` is refused: `actor` isn't root and the
    * change leaves the contest without an admin ([[leavesNoAdmin]]).
    */
  def refuses(actor: User, targetId: Long, contestId: Long, newRole: String)(implicit session: DBSession): Boolean =
    !actor.hasRole(User.ROOT_ROLE) && leavesNoAdmin(targetId, contestId, newRole)

  /** Whether setting `targetId`'s role in the contest to `newRole` leaves the contest without an admin: `targetId`
    * holds its only Admin membership (read under [[UserContestJdbc.lockAdmins]]), `newRole` is another role, and no
    * other account's live series grant gives Admin there.
    */
  def leavesNoAdmin(targetId: Long, contestId: Long, newRole: String)(implicit session: DBSession): Boolean =
    newRole != User.ADMIN_ROLE && {
      val admins = UserContestJdbc.lockAdmins(contestId)
      admins.contains(targetId) && admins.forall(_ == targetId) && !seriesAdministered(contestId, targetId)
    }

  /** Whether another account than `targetId` administers the contest by a live series grant
    * ([[SeriesAdminJdbc.liveForContest]]) that gives Admin there (as the grant's reach decides it: a live contest of
    * the grant's start year or later, the holder without a Juror row there, CA7). Plain reads: a grant is root's to
    * give or revoke.
    */
  private def seriesAdministered(contestId: Long, targetId: Long)(implicit session: DBSession): Boolean =
    ContestJuryJdbc.findById(contestId).filterNot(_.retired).exists { contest =>
      SeriesAdminJdbc.liveForContest(contestId).exists(g => g.userId != targetId && contest.year >= g.adminFromYear &&
        !UserContestJdbc.find(g.userId, contestId).exists(_.role == User.JURY_ROLE))
    }
}
