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
  * already, and gives no membership. One whose sender may no longer give the role counts too, until it expires
  * ([[services.AccountTokenService.InvitationValidSeconds]]): only the account's own holder gains by
  * it, and asking about the sender would copy that trust rule into this query. Used to set a password it is asked
  * again without it ([[services.AccountTokenService.acceptPasswordLink]]).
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
            LEFT JOIN (${PasswordUse.countedContests(sqls"$ids")}) m ON m.user_id = u.id
            LEFT JOIN contest_jury c ON c.id = m.contest_id
            WHERE u.id IN ($ids)
            GROUP BY u.id, u.is_root
            HAVING u.is_root OR COALESCE(MAX(c.passwords_on), 1) = 1""".map(_.long(1)).list.apply().toSet
    }

  /** A password that signs in now: a sign-in's own answer ([[User.usableHash]]), so that nobody is told that a
    * password works which a sign-in refuses (a legacy one after its grace period too).
    */
  def usable(account: User)(implicit session: DBSession): Boolean = User.usableHash(account, this).nonEmpty

  /** The ids of those of the accounts whose password is [[usable]], in one query (none if none has a password), and
    * one more, of the grace period, if any has a legacy one.
    */
  def usableAmong(accounts: Iterable[User])(implicit session: DBSession): Set[Long] = {
    lazy val graceOver = User.legacyGraceOver()
    allowedAmong(accounts.filter(User.signingInHash(_, graceOver).nonEmpty).flatMap(_.id).toSeq)
  }
}

object PasswordUse {

  val Key = "wlxjury.auth.passwords"

  /** The settings under `wlxjury.auth`: this one, and the mail's (`services.SendMail`). */
  private val Keys = Seq("passwords", "mail")

  val On: PasswordUse = PasswordUse(installation = true)
  val Off: PasswordUse = PasswordUse(installation = false)

  /** That the membership `uc` is active ([[UserContest.active]]). */
  val activeMembership: SQLSyntax = sqls"BINARY uc.role IN (${User.ACCESS_ROLES.toSeq})"

  /** The contests whose switches count for the accounts, a query of `(user_id, contest_id)`: their active memberships
    * and the live invitations that would give them a role. One rule for what an account may do now
    * ([[PasswordUse.allowedAmong]]) and for whom a contest's switch would leave out ([[services.SignInWays]]).
    *
    * @param accounts what `IN (…)` takes: the accounts' ids, or a query of them
    */
  def countedContests(accounts: SQLSyntax): SQLSyntax =
    sqls"""SELECT uc.user_id, uc.contest_id FROM user_contest uc
           WHERE uc.user_id IN ($accounts) AND $activeMembership
           UNION ALL
           SELECT t.user_id, t.contest_id FROM account_token t JOIN users a ON a.id = t.user_id
           WHERE t.user_id IN ($accounts) AND t.purpose = ${AccountTokenJdbc.Invitation} AND t.role IS NOT NULL
             AND t.used_at IS NULL AND t.revoked_at IS NULL AND t.expires_at > NOW(3)
             AND t.email = COALESCE(a.email, '')"""

  /** That the account `u` has a stored hash that signs in, as [[User.usableHash]] decides it, whether or not the
    * account may use it: not none, not retired, and not a legacy one after its grace period. The hash stays in the
    * database.
    */
  def storedUsable()(implicit session: DBSession): SQLSyntax = {
    val stored = sqls"u.password IS NOT NULL AND u.password <> ${StoredPassword.RetiredLegacy}"
    if (User.legacyGraceOver()) sqls"($stored AND u.password NOT REGEXP ${LegacyPasswordRetirementJdbc.LegacyPattern})"
    else sqls"($stored)"
  }

  /** `wlxjury.auth.passwords`, on when absent. Throws, failing the start, on a value other than `on` and `off`; on
    * an unknown key under `wlxjury.auth` ([[Keys]]: a misspelling would silently leave passwords or mail on); and on
    * `off` while neither Google nor Wikimedia is configured (`providerConfigured`): nobody could sign in.
    */
  def from(configuration: Configuration, providerConfigured: Boolean): PasswordUse = {
    val unknown = configuration.getOptional[Configuration]("wlxjury.auth").fold(Set.empty[String])(_.subKeys) -- Keys
    require(unknown.isEmpty,
      s"Unknown setting under wlxjury.auth: ${unknown.toSeq.sorted.mkString(", ")} (known: ${Keys.map("wlxjury.auth." + _).mkString(", ")})")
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
