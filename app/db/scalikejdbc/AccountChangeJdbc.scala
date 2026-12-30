package db.scalikejdbc

import scalikejdbc._

import java.time.Instant

/** One entry of the account change log (table `account_change`, V96): a change an admin or root
  * made to another person's account, or the password a set-password link set. It holds email
  * addresses: only the contest's admins and root read it ([[controllers.AccountChangeController]],
  * the edit page).
  *
  * @param userId    whose account
  * @param actorId   who changed it; the account itself for the use of a set-password link
  *                  ([[services.AccountChangeLog.linkUsed]])
  * @param contestId the contest it was changed in (None: by root outside a contest)
  * @param field     what changed, one of [[AccountChangeJdbc.Fields]]
  * @param newValue  for a password a link set, the link's kind (`invitation`, `password_reset`); for a
  *                  link accepted with a provider's identity, the kind and [[AccountChangeJdbc.ByProvider]]
  * @param mailSent  whether the change mailed someone (None: no mail applies; for an invitation,
  *                  not known: its flag is set after the mail, and that write failed, or the mail
  *                  is still going out); for the use of a set-password link, whether that link was mailed
  *                  (false: shared)
  * @param comment   the editor's optional comment for the log
  */
final case class AccountChange(
    id: Long,
    userId: Long,
    actorId: Long,
    contestId: Option[Long],
    field: String,
    oldValue: Option[String],
    newValue: Option[String],
    mailSent: Option[Boolean],
    comment: Option[String],
    createdAt: Instant
) {

  /** The kind of the set-password link the entry is the use of, with a password or a provider's identity. */
  def usedLink: Option[String] =
    if (field != AccountChangeJdbc.Password) None
    else newValue.map(_.stripSuffix(AccountChangeJdbc.ByProvider)).filter(AccountTokenJdbc.SetsPassword.contains(_))

  /** What changed, an `account.change.field.*` message key: the field, but for a link accepted with a
    * provider's identity, which sets no password ([[AccountChangeJdbc.LinkByProvider]]).
    */
  def what: String =
    if (usedLink.nonEmpty && newValue.exists(_.endsWith(AccountChangeJdbc.ByProvider))) AccountChangeJdbc.LinkByProvider
    else field
}

/** The `account_change` table (V96). Times from the database clock. It is history for the
  * contest's admins and root to read, and the source of the owner's notices ([[services.AccountNotices]]). One rule
  * reads it: root can't confirm a series admin's grant while the log has an entry that could have handed the account
  * to someone else since the grant began to wait ([[SeriesAdminJdbc.accountChangedWhileWaiting]], which names the
  * fields: a writer of one of them must keep writing it). An admin-set address is a column of its own,
  * `users.email_set_by_admin_at` ([[User.emailSetByAdmin]]).
  */
object AccountChangeJdbc {

  val Email = "email"

  /** The password was set, by an admin or root (no new_value) or by a set-password link (the link's kind); or
    * such a link was accepted with a Google or Wikimedia identity, which clears the password: the link's kind
    * and [[ByProvider]]. One field for both, as both hand the account to who used the link
    * ([[SeriesAdminJdbc.accountChangedWhileWaiting]]).
    */
  val Password = "password"

  /** Ends the new_value of a [[Password]] entry of a link accepted with a provider's identity
    * (`invitation_by_provider`, `password_reset_by_provider`): never whose identity.
    */
  val ByProvider = "_by_provider"

  /** What the log calls such an entry ([[AccountChange.what]]): a message key's end, not a field. */
  val LinkByProvider = "link_by_provider"

  val Role = "role"
  val Name = "name"
  val WikiAccount = "wiki_account"
  val Root = "root"
  val AccountCreated = "account_created"
  val Invitation = "invitation"
  val InvitationCancelled = "invitation_cancelled"
  val PasswordLink = "password_link"
  val ShareLink = "share_link"
  val SessionsEnded = "sessions_ended"

  /** Two accounts joined (the account join plan's J-2; V106 allows it, nothing writes it yet). */
  val AccountJoined = "account_joined"

  /** An empty account retired (the existing accounts plan's A-4, V107, [[services.AccountRetirement]]):
    * on the retired account (its former address in old_value) and on the account added instead,
    * each naming the other in its comment.
    */
  val AccountRetired = "account_retired"

  /** A grant of "Series admin" (contest series plan §3.3, V112): on the grantee, by root or a series
    * admin of the series; old_value the computed default start year, new_value the chosen one,
    * comment `series #<id>` ([[seriesComment]]).
    */
  val SeriesAdminGranted = "series_admin_granted"

  /** A grant revoked (root only): old_value the start year, comment `series #<id>`. */
  val SeriesAdminRevoked = "series_admin_revoked"

  /** A grant's start year changed (root only): old and new values, comment `series #<id>`. */
  val SeriesAdminFromYear = "series_admin_from_year"

  /** Root confirmed a grant waiting since its series was un-retired: old_value the start year. */
  val SeriesAdminConfirmed = "series_admin_confirmed"

  /** A member removed from a contest (the remove-member plan, V125, [[services.MembershipRemoval]]): on the removed
    * account, in that contest, old_value the former role.
    */
  val MembershipRemoved = "membership_removed"

  /** The series fields, whose rows carry their series in the comment ([[seriesComment]]). */
  val SeriesFields: Seq[String] = Seq(SeriesAdminGranted, SeriesAdminRevoked, SeriesAdminFromYear, SeriesAdminConfirmed)

  /** The comment of a series field's row: `series #<id>`, which the contest's change log matches. */
  def seriesComment(seriesId: Long): String = s"series #$seriesId"

  /** The fields the check allows (V96's, V106's `account_joined`, V107's `account_retired`,
    * V112's series fields and V125's `membership_removed`).
    */
  val Fields: Seq[String] = Seq(Email, Password, Role, Name, WikiAccount, Root, AccountCreated, Invitation,
    InvitationCancelled, PasswordLink, ShareLink, SessionsEnded, AccountJoined, AccountRetired) ++ SeriesFields :+
    MembershipRemoved

  /** The longest old or new value, and comment, the columns take: longer ones are cut. */
  val ValueMaxLength = 255
  val CommentMaxLength = 500

  private val columns =
    sqls"id, user_id, actor_id, contest_id, field, old_value, new_value, mail_sent, comment, ${DbTime.epoch("created_at")}"

  private def extract(rs: WrappedResultSet): AccountChange =
    AccountChange(
      id = rs.long("id"),
      userId = rs.long("user_id"),
      actorId = rs.long("actor_id"),
      contestId = rs.longOpt("contest_id"),
      field = rs.string("field"),
      oldValue = rs.stringOpt("old_value"),
      newValue = rs.stringOpt("new_value"),
      mailSent = rs.booleanOpt("mail_sent"),
      comment = rs.stringOpt("comment"),
      createdAt = DbTime.instant(rs, "created_at")
    )

  private def cut(value: Option[String], max: Int): Option[String] =
    value.map(_.trim).filter(_.nonEmpty).map(v => if (v.length > max) v.take(max) else v)

  /** A new entry; its id. Values and the comment are trimmed (blank: none) and cut to the columns. */
  def create(
      userId: Long,
      actorId: Long,
      contestId: Option[Long],
      field: String,
      oldValue: Option[String] = None,
      newValue: Option[String] = None,
      mailSent: Option[Boolean] = None,
      comment: Option[String] = None
  )(implicit session: DBSession): Long = {
    require(Fields.contains(field), "not an account change field")
    val (oldV, newV) = (cut(oldValue, ValueMaxLength), cut(newValue, ValueMaxLength))
    val text = cut(comment, CommentMaxLength)
    sql"""INSERT INTO account_change
            (user_id, actor_id, contest_id, field, old_value, new_value, mail_sent, comment, created_at)
          VALUES ($userId, $actorId, $contestId, $field, $oldV, $newV, $mailSent, $text, NOW(3))"""
      .updateAndReturnGeneratedKey.apply()
  }

  /** Sets whether the entry's mail went out (an invitation's, written before its mail). */
  def setMailSent(id: Long, sent: Boolean)(implicit session: DBSession): Unit = {
    sql"UPDATE account_change SET mail_sent = $sent WHERE id = $id".update.apply()
    ()
  }

  /** The account's entries, the newest first, at most `limit`: those made in `contestId` if given
    * (an admin's view), else all of them (root's).
    */
  def findByUser(userId: Long, contestId: Option[Long], limit: Int)(implicit
      session: DBSession
  ): Seq[AccountChange] =
    sql"""SELECT $columns FROM account_change
          WHERE user_id = $userId AND (${contestId.isEmpty} OR contest_id <=> $contestId)
          ORDER BY created_at DESC, id DESC LIMIT $limit""".map(extract).list.apply()

  /** The contest's entries, the newest first: a page of `limit` after `offset`. With `seriesId`
    * (the contest's series), the series' grants, revocations and start-year changes too (contest
    * series plan §3.3, "Visible to the contest").
    */
  def findByContest(contestId: Long, limit: Int, offset: Int, seriesId: Option[Long] = None)(implicit
      session: DBSession
  ): Seq[AccountChange] =
    sql"""SELECT $columns FROM account_change WHERE ${ofContest(contestId, seriesId)}
          ORDER BY created_at DESC, id DESC LIMIT $limit OFFSET $offset""".map(extract).list.apply()

  def countByContest(contestId: Long, seriesId: Option[Long] = None)(implicit session: DBSession): Long =
    sql"SELECT COUNT(*) FROM account_change WHERE ${ofContest(contestId, seriesId)}".map(_.long(1)).single.apply()
      .getOrElse(0L)

  private def ofContest(contestId: Long, seriesId: Option[Long]): SQLSyntax =
    seriesId.fold(sqls"contest_id = $contestId") { s =>
      sqls"""(contest_id = $contestId OR (contest_id IS NULL AND field IN ($SeriesFields)
              AND (BINARY comment = ${seriesComment(s)} OR BINARY comment LIKE ${seriesComment(s) + "; %"})))"""
    }
}
