package services

import db.scalikejdbc.{PasswordUse, SeriesAdminJdbc, User}
import scalikejdbc._
import services.oauth.{IdentityLinker, OAuthProviders}

/** Who would be left without a way to sign in if a contest's passwords, or the installation's, were off
  * (modularization P2, docs/plans/2026-12-30-password-switches-plan.md): shown before the switch, which itself changes no
  * hash and ends no session. A way in is a linked account of a provider offered; where Wikimedia is, the wiki
  * account of somebody nobody has signed in as yet, whose first sign-in is linked by the name
  * ([[IdentityLinker.signInWithWikimedia]]); or a password that signs in and may be used through another contest, as
  * [[PasswordUse]] counts the contests. A verified email that a Google or Wikimedia account has too is one as well, but
  * only that sign-in tells, so such a member is listed.
  *
  * The answer is the same whatever the contest's own switch says now. The database compares the hashes, but the
  * accounts [[leftOut]] lists are whole [[User]] rows: what shows or logs them leaves their hash out.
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

  /** Per contest, how many [[leftOut]] lists; in the same queries for all. */
  def leftOutCounts(contestIds: Seq[Long], providers: Seq[String], passwords: PasswordUse)(
      implicit s: DBSession): Map[Long, Int] = {
    val counts = rows(contestIds, providers, passwords).groupBy(_.contestId).view.mapValues(_.size).toMap
    contestIds.map(id => id -> counts.getOrElse(id, 0)).toMap
  }

  /** Accounts with no way to sign in if the installation's passwords are off, when no password counts: root's too, the
    * active members' of any contest, and the series admins' with a live grant, who need no membership. An account that
    * is none of these has nothing to sign in to.
    */
  def leftOutOfInstallation(providers: Seq[String])(implicit s: DBSession): Int = {
    val accounts = sql"""SELECT u.id, ${byName(providers)} FROM users u
          WHERE u.deleted_at IS NULL AND ${notLinked(providers)}
            AND (u.is_root OR EXISTS (
              SELECT 1 FROM user_contest uc WHERE uc.user_id = u.id AND ${PasswordUse.activeMembership})
              OR ${SeriesAdminJdbc.holdsLiveGrant(sqls"u.id")})"""
      .map(rs => (rs.long(1), rs.stringOpt(2))).list.apply()
    withoutNamed(accounts)(identity).size
  }

  /** `byName`: the wiki account to sign in with, if no other account has it ([[byName]]). */
  private final case class Row(contestId: Long, userId: Long, hasPassword: Boolean, byName: Option[String])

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
      val left = sql"""SELECT uc.contest_id, u.id, MAX($usable), MAX(${byName(providers)}) FROM user_contest uc
            JOIN users u ON u.id = uc.user_id
            JOIN (${PasswordUse.countedContests(sqls"SELECT user_id FROM user_contest WHERE contest_id IN ($ids)")}) m
              ON m.user_id = u.id
            JOIN contest_jury c ON c.id = m.contest_id
            WHERE uc.contest_id IN ($ids) AND ${PasswordUse.activeMembership} AND NOT u.is_root
              AND u.deleted_at IS NULL AND ${notLinked(providers)}
            GROUP BY uc.contest_id, u.id
            HAVING MAX($elsewhere) = 0"""
        .map(rs => Row(rs.long(1), rs.long(2), rs.boolean(3), rs.stringOpt(4))).list.apply()
      withoutNamed(left)(r => r.userId -> r.byName)
    }

  /** The wiki account that the account `u` may sign in with for the first time, where Wikimedia is offered, else NULL. */
  private def byName(providers: Seq[String]): SQLSyntax =
    if (providers.contains(OAuthProviders.Wikimedia)) IdentityLinker.unclaimedWikiAccount else sqls"NULL"

  /** The rows without those whose account signs in by its wiki account ([[IdentityLinker.soleByName]]). */
  private def withoutNamed[A](rows: Seq[A])(account: A => (Long, Option[String]))(implicit s: DBSession): Seq[A] = {
    val signIn = IdentityLinker.soleByName(rows.map(account).collect { case (id, Some(name)) => id -> name }.distinct)
    rows.filterNot(row => signIn.contains(account(row)._1))
  }

  /** That the account `u` has no linked account of these providers (an unlinked one's row stays, a tombstone). */
  private def notLinked(providers: Seq[String]): SQLSyntax =
    if (providers.isEmpty) sqls"TRUE"
    else
      sqls"""NOT EXISTS (SELECT 1 FROM user_identity i
             WHERE i.user_id = u.id AND i.unlinked_at IS NULL AND i.provider IN ($providers))"""
}
