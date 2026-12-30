package services

import db.scalikejdbc.{PasswordUse, User}
import scalikejdbc._

/** Who would be left without a way to sign in if a contest's passwords, or the installation's, were off
  * (modularization P2, docs/plans/2026-12-30-password-switches-plan.md): shown before the switch, which itself changes no
  * hash and ends no session. A way in is a linked account of a provider offered, or a password that signs in and
  * may be used through another contest, as [[PasswordUse]] counts the contests.
  *
  * The answer is the same whatever the contest's own switch says now. Accounts are told by their rows only: no hash
  * leaves the database for the question.
  */
object SignInWays {

  /** `hasPassword`: has a password that would sign in if the switches allowed it, whatever they say now
    * ([[PasswordUse.storedUsable]]); else has no way in yet.
    */
  final case class LeftOut(user: User, hasPassword: Boolean)

  /** The contest's active members with no way to sign in if its passwords are off, by id, each with their role in it.
    * Never root, which no contest's switch concerns.
    *
    * @param providers those to sign in with ([[services.oauth.OAuthSettings.providersFor]] the page's host)
    */
  def leftOut(contestId: Long, providers: Seq[String], passwords: PasswordUse)(implicit
      s: DBSession): Seq[LeftOut] = {
    val hasPassword = rows(Seq(contestId), providers, passwords).map(r => r.userId -> r.hasPassword).toMap
    User.contestMembers(contestId, ids = Some(hasPassword.keys.toSeq)).map(u => LeftOut(u, hasPassword(u.getId)))
  }

  /** Per contest, how many [[leftOut]] lists; in one query for all. */
  def leftOutCounts(contestIds: Seq[Long], providers: Seq[String], passwords: PasswordUse)(
      implicit s: DBSession): Map[Long, Int] = {
    val counts = rows(contestIds, providers, passwords).groupBy(_.contestId).view.mapValues(_.size).toMap
    contestIds.map(id => id -> counts.getOrElse(id, 0)).toMap
  }

  /** Accounts with no way to sign in if the installation's passwords are off, when no password counts: root's too, and
    * the active members' of any contest. An account that is neither has nothing to sign in to.
    */
  def leftOutOfInstallation(providers: Seq[String])(implicit s: DBSession): Int =
    sql"""SELECT COUNT(*) FROM users u
          WHERE u.deleted_at IS NULL AND ${notLinked(providers)}
            AND (u.is_root OR EXISTS (
              SELECT 1 FROM user_contest uc WHERE uc.user_id = u.id AND ${PasswordUse.activeMembership}))"""
      .map(_.int(1)).single.apply().getOrElse(0)

  private final case class Row(contestId: Long, userId: Long, hasPassword: Boolean)

  private def rows(contestIds: Seq[Long], providers: Seq[String], passwords: PasswordUse)(implicit
      s: DBSession): Seq[Row] =
    if (contestIds.isEmpty) Nil
    else {
      val ids = contestIds.distinct
      val usable = PasswordUse.storedUsable()
      // a password helps through another contest that is on, and nowhere while the installation's are off
      val elsewhere =
        if (passwords.installation) sqls"$usable AND c.passwords_on AND c.id <> uc.contest_id" else sqls"FALSE"
      // every member has a row in `m`, this membership's own: `c` is each contest that counts for the account
      sql"""SELECT uc.contest_id, u.id, MAX($usable) FROM user_contest uc
            JOIN users u ON u.id = uc.user_id
            JOIN (${PasswordUse.countedContests(sqls"SELECT user_id FROM user_contest WHERE contest_id IN ($ids)")}) m
              ON m.user_id = u.id
            JOIN contest_jury c ON c.id = m.contest_id
            WHERE uc.contest_id IN ($ids) AND ${PasswordUse.activeMembership} AND NOT u.is_root
              AND u.deleted_at IS NULL AND ${notLinked(providers)}
            GROUP BY uc.contest_id, u.id
            HAVING MAX($elsewhere) = 0"""
        .map(rs => Row(rs.long(1), rs.long(2), rs.boolean(3))).list.apply()
    }

  /** That the account `u` has no linked account of these providers (an unlinked one's row stays, a tombstone). */
  private def notLinked(providers: Seq[String]): SQLSyntax =
    if (providers.isEmpty) sqls"TRUE"
    else
      sqls"""NOT EXISTS (SELECT 1 FROM user_identity i
             WHERE i.user_id = u.id AND i.unlinked_at IS NULL AND i.provider IN ($providers))"""
}
