package services

import db.scalikejdbc.{
  AccountChange,
  AccountChangeJdbc,
  AccountToken,
  AccountTokenJdbc,
  ContestJuryJdbc,
  User,
  UserContestJdbc
}
import scalikejdbc.DBSession
import scalikejdbc.sqls
import ua.org.wikimedia.wlx.jury.ContestJury

/** The account change log (V96, the maintainer's decision of 2026-11-12): what an admin or root
  * changed in another person's account, written in the transaction of the change where there is
  * one, never for a refused change. One's own changes are not logged here, but for one: the
  * use of a set-password link ([[linkUsed]], the maintainer, 2026-12-05: whether a person
  * used their link). The `security.account` lines stay as they are (ids only); this log is for the
  * contest's admins and root, and holds addresses.
  */
object AccountChangeLog {

  /** Records the change `actor` made to account `accountId` in `contestId`, unless it is the
    * actor's own account; the entry's id, if one was written.
    */
  def record(
      actor: User,
      accountId: Long,
      contestId: Option[Long],
      field: String,
      oldValue: Option[String] = None,
      newValue: Option[String] = None,
      mailSent: Option[Boolean] = None,
      comment: Option[String] = None
  )(implicit session: DBSession): Option[Long] =
    for (actorId <- actor.id if actorId != accountId)
      yield AccountChangeJdbc.create(accountId, actorId, contestId, field, oldValue, newValue, mailSent, comment)

  /** Records that `link`, an invitation or a New password link, set account `accountId`'s password:
    * "Password set" by the account itself, the link's kind as its new value and, as its mail flag,
    * whether the link was mailed (true) or shared (false); never the token, its hash or any part
    * of the link. In the contest the link was made in: an invitation's; a password link's if the
    * account is a member of it now, else none (root's mailed reset has none). That is mostly where
    * the link's creation was logged ([[ShareLinkService.create]]'s rule, checked then), so that root
    * and that contest's admins see both; but the membership is read after [[AccountTokenService]]'s
    * proof, which may just have given a pending invitation's role: a password link root made naming
    * a contest the account was only invited into is created without a contest and used in it. In the
    * caller's transaction (the link's use); the entry's id. `byProvider`: accepted with a Google or
    * Wikimedia identity in place of a password ([[AccountTokenService.acceptLinkByProvider]]), which the new
    * value tells ([[AccountChangeJdbc.ByProvider]]; never whose identity).
    */
  def linkUsed(link: AccountToken, accountId: Long, byProvider: Boolean = false)(implicit session: DBSession): Long = {
    val invitation = link.purpose == AccountTokenJdbc.Invitation
    val logContest = link.contestId.filter(c => invitation || UserContestJdbc.find(accountId, c).nonEmpty)
    AccountChangeJdbc.create(accountId, accountId, logContest, AccountChangeJdbc.Password,
      newValue = Some(if (byProvider) link.purpose + AccountChangeJdbc.ByProvider else link.purpose),
      mailSent = Some(!link.shared))
  }

  /** How many entries the edit page shows. */
  val ShownOnEditPage = 50

  /** Entries per page of the contest's "Account changes". */
  val PageSize = 100

  /** An entry as the pages show it: with its actor's and account's names, and for an add from
    * another contest ([[UserService.fromContestComment]]) that contest's id and the contest, if it
    * still exists (the maintainer, 2026-11-18: the new contest's admins see where people come
    * from).
    */
  final case class Row(change: AccountChange, actor: Option[User], account: Option[User],
      fromContest: Option[(Long, Option[ContestJury])] = None)

  /** The entries with their actors, accounts and source contests, read in one query each. */
  def rows(changes: Seq[AccountChange])(implicit session: DBSession): Seq[Row] = {
    val ids = (changes.map(_.actorId) ++ changes.map(_.userId)).distinct
    val users = User.findByIds(ids).flatMap(u => u.id.map(_ -> u)).toMap
    val sources = changes.flatMap(_.comment).flatMap(UserService.fromContestId).distinct
    val contests = if (sources.isEmpty) Map.empty[Long, ContestJury]
    else ContestJuryJdbc.findAllBy(sqls.in(ContestJuryJdbc.defaultAlias.id, sources))
      .flatMap(c => c.id.map(_ -> c)).toMap
    changes.map { c =>
      val from = c.comment.flatMap(UserService.fromContestId).map(id => id -> contests.get(id))
      Row(c, users.get(c.actorId), users.get(c.userId), from)
    }
  }
}
