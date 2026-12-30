package db.scalikejdbc

import play.api.Configuration
import scalikejdbc._

/** The installation's switch, and whether an account may use a password (modularization P2,
  * docs/plans/2026-12-30-password-switches-plan.md). While the installation's is off, nobody may. While it is on, an
  * account may if at least one contest it is an active member of ([[UserContest.active]]), or is being invited to, has
  * passwords on ([[ContestJuryJdbc.passwordsOn]]); an account in no contest may too. A retired contest counts as the
  * others do. Root ignores the contests' switches, so that it can always sign in to undo one.
  *
  * An invitation counts while it can be accepted and would give a role: live by the database clock, sent to the
  * account's present address (or neither has one), and with a role waiting. One without a role went to a member
  * already, and gives no membership.
  *
  * It answers only the question: no switch changes a hash or ends a session.
  *
  * @param installation `wlxjury.auth.passwords`, read once at start ([[PasswordUse.from]], bound in
  *                     [[modules.AppModule]])
  */
final case class PasswordUse(installation: Boolean) {

  def allowed(accountId: Long)(implicit session: DBSession): Boolean = allowedAmong(Seq(accountId)).nonEmpty

  /** Those of the accounts that may, in one query. */
  def allowedAmong(accountIds: Seq[Long])(implicit session: DBSession): Set[Long] =
    if (!installation || accountIds.isEmpty) Set.empty
    else {
      val ids = accountIds.distinct
      // an account without a contest has no row in `m`: its MAX is NULL, and the installation's switch counts
      sql"""SELECT u.id FROM users u
            LEFT JOIN (
              SELECT uc.user_id, uc.contest_id FROM user_contest uc
              WHERE uc.user_id IN ($ids) AND BINARY uc.role IN (${User.ACCESS_ROLES.toSeq})
              UNION ALL
              SELECT t.user_id, t.contest_id FROM account_token t JOIN users a ON a.id = t.user_id
              WHERE t.user_id IN ($ids) AND t.purpose = ${AccountTokenJdbc.Invitation} AND t.role IS NOT NULL
                AND t.used_at IS NULL AND t.revoked_at IS NULL AND t.expires_at > NOW(3)
                AND t.email = COALESCE(a.email, '')
            ) m ON m.user_id = u.id
            LEFT JOIN contest_jury c ON c.id = m.contest_id
            WHERE u.id IN ($ids)
            GROUP BY u.id, u.is_root
            HAVING u.is_root OR COALESCE(MAX(c.passwords_on), 1) = 1""".map(_.long(1)).list.apply().toSet
    }

  /** A usable password that may be used: [[User.hasUsablePassword]] and [[allowed]]. */
  def usable(account: User)(implicit session: DBSession): Boolean =
    account.hasUsablePassword && account.id.exists(allowed(_))

  /** The ids of those of the accounts whose password is [[usable]], in one query (none if none has a password). */
  def usableAmong(accounts: Iterable[User])(implicit session: DBSession): Set[Long] =
    allowedAmong(accounts.filter(_.hasUsablePassword).flatMap(_.id).toSeq)
}

object PasswordUse {

  val Key = "wlxjury.auth.passwords"

  val On: PasswordUse = PasswordUse(installation = true)
  val Off: PasswordUse = PasswordUse(installation = false)

  /** `wlxjury.auth.passwords`, on when absent. Throws, failing the start, on a value other than `on` and `off`; on
    * another key under `wlxjury.auth` (a misspelling that would silently leave passwords on); and on `off` while
    * neither Google nor Wikimedia is configured (`providerConfigured`): nobody could sign in.
    */
  def from(configuration: Configuration, providerConfigured: Boolean): PasswordUse = {
    val unknown = configuration.getOptional[Configuration]("wlxjury.auth").fold(Set.empty[String])(_.subKeys) -
      "passwords"
    require(unknown.isEmpty,
      s"Unknown setting under wlxjury.auth: ${unknown.toSeq.sorted.mkString(", ")} (the only one is $Key)")
    configuration.getOptional[String](Key) match {
      case None | Some("on") => On
      case Some("off")       =>
        require(providerConfigured,
          s"$Key is off, but neither Google nor Wikimedia sign-in is configured (oauth): nobody could sign in")
        Off
      case Some(other) => throw new IllegalArgumentException(s"$Key must be on or off, not '$other'")
    }
  }
}
