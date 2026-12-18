package db.scalikejdbc

import scalikejdbc._
import scalikejdbc.orm.JoinTable

/** A user's membership in a contest, with their role in it (jury, organizer, admin, ...). */
case class UserContest(userId: Long, contestId: Long, role: String,
    /** Its contest is retired (V109; read by [[UserContestJdbc.findByUser]] only, false
      * elsewhere): the membership then opens nothing ([[opens]]).
      */
    contestRetired: Boolean = false) {

  /** The role, if exactly one allowlisted value ([[User.ContestRoles]]); else none, and the
    * membership is inactive. Never split, trimmed or case-folded: a stored `jury,root` or
    * `Root` grants nothing (root comes only from users.is_root).
    */
  lazy val roles: Set[String] =
    if (User.isContestRole(role)) Set(role)
    else {
      UserContest.log.warn(
        s"ignored a membership role that is not a contest role accountId=$userId contestId=$contestId")
      Set.empty
    }

  /** False for the edit form's "no" role and the roles without access (board, auditor,
    * staff: [[User.NON_ACCESS_ROLES]]): the user stays on the contest's user list, where
    * an admin can give them a role again, but the contest is not theirs to open (not
    * picked at login, not in the contest switcher, never the contest a request runs in).
    */
  def active: Boolean = (roles -- User.INACTIVE_ROLES).nonEmpty

  /** Whether the membership lets the user into its contest: active, and the contest not retired
    * (contest series plan §3.1: a retired contest's memberships give no access). The session's
    * paths read this ([[controllers.Secured.inCurrentContest]], `inContest`, `permitted`, the
    * contest menu); the account rules still read [[active]], which counts retired contests.
    */
  def opens: Boolean = active && !contestRetired
}

object UserContest {
  private[scalikejdbc] val log = _root_.play.api.Logger("security.roles")
}

object UserContestJdbc extends JoinTable[UserContest] {
  override val tableName = "user_contest"
  override lazy val defaultAlias = createAlias("uc")

  override def extract(rs: WrappedResultSet, n: ResultName[UserContest]): UserContest =
    UserContest(
      userId = rs.long(n.userId),
      contestId = rs.long(n.contestId),
      role = rs.string(n.role)
    )

  /** The user's memberships, the latest contest first, each marked if its contest is retired
    * ([[UserContest.contestRetired]]).
    */
  def findByUser(userId: Long)(implicit session: DBSession = AutoSession): Seq[UserContest] =
    sql"""SELECT uc.user_id, uc.contest_id, uc.role, c.retired_at IS NOT NULL AS retired
          FROM user_contest uc LEFT JOIN contest_jury c ON c.id = uc.contest_id
          WHERE uc.user_id = $userId ORDER BY uc.contest_id DESC"""
      .map(rs => UserContest(rs.long(1), rs.long(2), rs.string(3), rs.booleanOpt(4).getOrElse(false))).list.apply()

  /** The memberships of each of the users, in one query (the users page's batch). */
  def findByUsers(userIds: Seq[Long])(implicit session: DBSession = AutoSession): Map[Long, Seq[UserContest]] =
    if (userIds.isEmpty) Map.empty
    else
      sql"SELECT user_id, contest_id, role FROM user_contest WHERE user_id IN (${userIds.distinct})"
        .map(rs => UserContest(rs.long(1), rs.long(2), rs.string(3))).list.apply().groupBy(_.userId)

  def find(userId: Long, contestId: Long)(implicit session: DBSession = AutoSession): Option[UserContest] =
    where("userId" -> userId, "contestId" -> contestId).apply().headOption

  def findByContest(contestId: Long)(implicit session: DBSession = AutoSession): Seq[UserContest] =
    where("contestId" -> contestId).apply()

  /** Adds the user to the contest with the role; false, changing nothing, if already a
    * member of it (their role there stays: [[updateRole]] changes it).
    */
  def createMembership(userId: Long, contestId: Long, role: String)(implicit session: DBSession): Boolean = {
    require(User.isContestRole(role), "not a contest role")
    sql"""INSERT IGNORE INTO user_contest (user_id, contest_id, role)
          VALUES ($userId, $contestId, $role)""".update.apply() > 0
  }

  /** Adds the user to the contest with the role, or sets their role there if a member: an
    * accepted invitation's role ([[services.AccountTokenService.acceptPasswordLink]]).
    */
  def setMembership(userId: Long, contestId: Long, role: String)(implicit session: DBSession): Unit = {
    require(User.isContestRole(role), "not a contest role")
    sql"""INSERT INTO user_contest (user_id, contest_id, role) VALUES ($userId, $contestId, $role)
          ON DUPLICATE KEY UPDATE role = VALUES(role)""".update.apply()
  }

  /** Sets the member's role: one of [[User.ContestRoles]] only. In the caller's session: the inherited
    * `updateBy` runs in it (the explicit-sessions plan's `writers-no-default`: the `JoinTable`'s writers are
    * wrapped, never called directly, `security.data.SessionDefaultsSpec`).
    */
  def updateRole(userId: Long, contestId: Long, role: String)(implicit session: DBSession): Unit = {
    require(User.isContestRole(role), "not a contest role")
    updateBy(sqls.eq(column.userId, userId).and.eq(column.contestId, contestId))
      .withAttributes("role" -> role)
  }

  /** The accounts whose membership of the contest is exactly the Admin role, by id, those rows locked for update until
    * the transaction ends (one ordered locking read through the `(contest_id, role)` index): the last-admin guard's
    * read ([[services.LastAdminGuard]]). Two role changes in one contest that each read it wait for each other on the
    * Admin rows, so of two admins demoting each other at once the second sees the first's change. Taken after the
    * changed account's users row (secure-coding §14: `users`, then `user_contest`), and only for a change away from a
    * stored Admin role, so other role changes in the contest don't wait on it. Several contests' rows are taken in
    * contest id order. No gap lock is relied on: a membership made Admin meanwhile is not waited for, which only
    * refuses a demotion it would have allowed.
    */
  def lockAdmins(contestId: Long)(implicit session: DBSession): Seq[Long] =
    sql"""SELECT user_id, role FROM user_contest WHERE contest_id = $contestId AND role = ${User.ADMIN_ROLE}
          ORDER BY user_id FOR UPDATE"""
      .map(rs => rs.long(1) -> rs.string(2)).list.apply().collect { case (id, User.ADMIN_ROLE) => id }

  /** The ids of the contest's Admin memberships, as [[lockAdmins]] reads them, without a lock (a page's read). */
  def adminIds(contestId: Long)(implicit session: DBSession = AutoSession): Seq[Long] =
    sql"""SELECT user_id FROM user_contest WHERE contest_id = $contestId AND role = ${User.ADMIN_ROLE}
          ORDER BY user_id""".map(_.long(1)).list.apply()

  /** Ends the membership, in the caller's session (the inherited `deleteBy` runs in it). */
  def delete(userId: Long, contestId: Long)(implicit session: DBSession): Unit =
    deleteBy(sqls.eq(column.userId, userId).and.eq(column.contestId, contestId))
}
