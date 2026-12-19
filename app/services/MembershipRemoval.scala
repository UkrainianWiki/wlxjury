package services

import db.scalikejdbc.SeriesAdminJdbc
import db.scalikejdbc.{
  AccountChangeJdbc,
  AccountJoinJdbc,
  AccountTokenJdbc,
  User,
  UserContest,
  UserContestJdbc,
  WorkInContest,
  WriteTx
}
import play.api.Logger
import scalikejdbc._
import services.jobs.JobJdbc

/** Removing a person from one contest (docs/plans/2026-12-10-remove-contest-member.md, step 2; decisions D1-D8 by the
  * maintainer 2026-12-10): an admin of the contest (a series admin through its account reach too), or root, deletes a
  * member's `user_contest` row, revokes the account's unused invitations into the contest and the password links made
  * in it, and records it in the account change log (`membership_removed`, the former role in `old_value`). The
  * account and its other contests stay as they are.
  *
  * '''Refused''' (a [[Refusal]]; the page says why and offers "No role" where that is the way):
  *  - the actor no longer administers the contest, as stored now ([[NotAllowed]]);
  *  - a root account or a series admin ([[User.isProtectedTarget]]), by anyone but root, themselves included
  *    ([[Protected]]);
  *  - an account an account join holds ([[InJoin]]);
  *  - the contest's last admin, by anyone but root, themselves included (D2, D3; [[LastAdminGuard.leavesNoAdmin]]:
  *    no other Admin membership, no other account's live series grant giving Admin there) ([[LastAdmin]]);
  *  - a member with rounds, votes or comments in the contest (D1; [[User.workInContest]]): their results keep them,
  *    and "No role" is the way ([[Work]]);
  *  - while a `round_distribution` or `round_rebalance` job is queued or running in the contest (the M4 rule of
  *    [[AccountRetirement]], limited to this contest) ([[RoundJob]]);
  *  - a pending invitee, who has an invitation into the contest but no membership: Cancel on the users page covers
  *    it ([[Invitee]]).
  *
  * '''A placeholder''' ([[UserService.isPlaceholder]]) that is in no other contest and has no live invitation into
  * another one is retired in the same transaction ([[AccountRetirement.retireIn]], D4), where retirement's own rules
  * allow it ([[AccountRetirement.refusal]], read under the same lock); otherwise only its membership goes. A
  * retirement refused inside the transaction after all (a round job queued, or work written, after the rules were
  * read) refuses the removal as [[RoundJob]] or [[Work]].
  *
  * '''One transaction''' (secure-coding §14's lock order: the account's `users` row, then `user_contest`, then
  * `account_token`): the account's row locked ([[User.lockRow]]), every rule read again under it (the contest's Admin
  * memberships locked for a removal of an admin, [[UserContestJdbc.lockAdmins]]), the links revoked, the membership
  * deleted (or the account retired), then "nothing in this contest" read once more: an assignment, a vote or a comment
  * that committed first refuses, and the caller rolls all of it back. Every `round_user` writer that gives a juror
  * new tasks re-checks the jury membership under a shared lock on the account's row ([[User.lockLiveJurors]]), so
  * it either committed before (refused here) or leaves the removed person out.
  *
  * '''The accepted gap:''' a comment's insert takes no lock on its author's `users` row, so a comment by the person
  * that commits between the last read and the removal's commit stays, by someone no longer a member (an organizer's
  * comment on a file, say). The comment writers are not changed for it (secure-coding §14).
  *
  * '''Logged''' on `security.account` by ids only, after the commit: `membership_removed accountId= byAccountId=
  * contestId= role= links= retired=` (and `account_retired accountId= byAccountId= contestId= via=membership_removed`
  * when the account was retired too) and `membership_remove_refused accountId= byAccountId= contestId= reason=`.
  */
object MembershipRemoval {

  private val accountLogger = Logger("security.account")

  /** Why a person is not removed: the message key (with the person's name as `{0}` where it has one) and the log's
    * reason.
    */
  sealed abstract class Refusal(val key: String, val reason: String)

  /** No such account, retired, or neither a member nor invited: a 404. */
  case object Gone extends Refusal("error.user.not.found", "gone")
  case object NotAllowed extends Refusal("access.denied.explanation", "not_allowed")
  case object Invitee extends Refusal("member.remove.invitee", "invitee")
  case object Protected extends Refusal("member.remove.refused.protected", "protected")
  case object InJoin extends Refusal("account.join.in.progress", "join")
  case object LastAdmin extends Refusal("member.remove.refused.last.admin", "last_admin")
  case object Work extends Refusal("member.remove.refused.work", "work")
  case object RoundJob extends Refusal("member.remove.refused.round.job", "round_job")

  /** What the confirm page shows: the member's role, what they have in the contest, whether their files stop being
    * conflicts of interest with the removal (not a root user's, nor those of a holder of a live grant on the contest's
    * series: [[db.scalikejdbc.CoiMembers.forContest]] keeps both), whether the account will be closed too, whether the
    * actor removes themselves, and whether the account can still open the contest afterwards (root, or that grant).
    */
  final case class Facts(role: String, work: WorkInContest, coi: Boolean, closesAccount: Boolean, self: Boolean,
      keepsAccess: Boolean)

  /** The confirm page: the member (None: a pending invitee) and their facts, and the refusal if any. */
  final case class Preview(account: User, facts: Option[Facts], refusal: Option[Refusal])

  /** A removal done: the former role, the links revoked, and whether the account was retired too. */
  final case class Removed(accountId: Long, role: String, links: Int, retired: Boolean)

  /** A refusal inside [[removeIn]]'s transaction: the caller rolls it back. */
  final class Refused(val refusal: Refusal) extends RuntimeException(refusal.reason, null, false, false)

  private def isRoot(u: User): Boolean = u.isRoot || u.hasRole(User.ROOT_ROLE)

  /** The confirm page's preview: plain reads ([[remove]] decides all of it again under the account's lock). None: no
    * such account, retired, or neither a member of the contest nor invited into it (a 404).
    */
  def preview(actor: User, accountId: Long, contestId: Long)(implicit
      session: DBSession = AutoSession): Option[Preview] =
    User.findById(accountId).filter(_.deletedAt.isEmpty).flatMap { account =>
      UserContestJdbc.find(accountId, contestId) match {
        case Some(membership) =>
          val work = User.workInContest(accountId, contestId)
          Some(Preview(account, Some(facts(actor, account, membership, work)),
            rules(actor, account, membership, work)))
        case None =>
          Option.when(invited(accountId, contestId))(Preview(account, None, Some(Invitee)))
      }
    }

  /** Removes `accountId` from the contest for `actor` (see the object's comment), in its own transaction (retried on
    * a deadlock). Left, with nothing written, if refused; logged after the commit.
    */
  def remove(actor: User, accountId: Long, contestId: Long): Either[Refusal, Removed] = {
    val result =
      try Right(WriteTx.write(implicit session => removeIn(actor, accountId, contestId)))
      catch { case r: Refused => Left(r.refusal) }
    result match {
      case Right(done) =>
        accountLogger.info(s"membership_removed accountId=$accountId byAccountId=${actor.getId} contestId=$contestId " +
          s"role=${done.role} links=${done.links} retired=${done.retired}")
        // as AccountRetirement.retire logs it, so a search for retirements finds this one too
        if (done.retired)
          accountLogger.info(s"account_retired accountId=$accountId byAccountId=${actor.getId} contestId=$contestId " +
            "via=membership_removed")
      case Left(Gone)    =>
      case Left(refusal) =>
        accountLogger.info(s"membership_remove_refused accountId=$accountId byAccountId=${actor.getId} " +
          s"contestId=$contestId reason=${refusal.reason}")
    }
    result
  }

  /** [[remove]] in the caller's transaction, which must take no lock after `users` that this takes before it (the
    * account's row first, secure-coding §14). Throws [[Refused]] on a refusal, after which the caller must roll back:
    * links and the membership may be gone already. Logs nothing (the caller does, after its commit).
    */
  def removeIn(actor: User, accountId: Long, contestId: Long)(implicit session: DBSession): Removed = {
    def refuse(r: Refusal): Nothing = throw new Refused(r)
    val account = User.lockRow(accountId).filter(_.deletedAt.isEmpty).getOrElse(refuse(Gone))
    // every writer of a membership holds its account's row for update: as committed now
    val membership = UserContestJdbc.find(accountId, contestId)
      .getOrElse(refuse(if (invited(accountId, contestId)) Invitee else Gone))
    rules(actor, account, membership, User.workInContest(accountId, contestId), locking = true).foreach(refuse)
    val retire = closesAccount(actor, account, contestId)
    val invitations = AccountTokenJdbc.revokeInvitations(accountId, contestId)
    val passwordLinks = AccountTokenJdbc.revokeUnused(accountId, Seq(AccountTokenJdbc.PasswordReset), Some(contestId))
    // one row per invitation revoked (the plan's audit), each as Cancel writes it
    for (_ <- 1 to invitations)
      AccountChangeLog.record(actor, accountId, Some(contestId), AccountChangeJdbc.InvitationCancelled)
    // on the account even when it is the actor's own (D3): the change log is the removal's record
    AccountChangeJdbc.create(accountId, actor.getId, Some(contestId), AccountChangeJdbc.MembershipRemoved,
      oldValue = Some(membership.role))
    // the retirement deletes the membership itself, and needs it there first (its tie to the contest)
    val retiredLinks =
      if (retire)
        try AccountRetirement.retireIn(actor, accountId, Some(contestId), None).links
        catch {
          // a round job queued, or work written, since the rules were read: the removal is refused as they would be
          case r: AccountRetirement.Refused =>
            refuse(if (r.refusal == AccountRetirement.RoundBusy) RoundJob else Work)
        }
      else { UserContestJdbc.delete(accountId, contestId); 0 }
    // again, once the membership is gone: an assignment, a vote or a comment that committed meanwhile refuses
    if (!User.workInContest(accountId, contestId).isEmpty) refuse(Work)
    Removed(accountId, membership.role, invitations + passwordLinks + retiredLinks, retire)
  }

  /** The first rule that refuses the removal, if any (the object's comment). `locking`: under the account's row lock,
    * the contest's Admin memberships locked for a removal of an admin; else the same read without holding locks.
    */
  private def rules(actor: User, account: User, membership: UserContest, work: WorkInContest,
      locking: Boolean = false)(implicit session: DBSession): Option[Refusal] = {
    val current = actor.id.flatMap(User.findById(_)).filter(_.deletedAt.isEmpty)
    val root = current.exists(isRoot)
    val contestId = membership.contestId
    if (current.isEmpty || !root && !administers(actor.getId, contestId)) Some(NotAllowed)
    else if (!root && User.isProtectedTarget(account)) Some(Protected)
    else if (AccountJoinJdbc.joining(Seq(account.getId)).nonEmpty) Some(InJoin)
    else if (!root && lastAdmin(account.getId, contestId, locking)) Some(LastAdmin)
    else if (!work.isEmpty) Some(Work)
    else if (JobJdbc.activeInContest(contestId, AccountRetirement.RoundJobKinds)) Some(RoundJob)
    else None
  }

  /** The removal leaves the contest without an admin. Under the lock: [[LastAdminGuard.leavesNoAdmin]], which locks
    * the contest's Admin memberships; the preview (a GET) reads the same without a lock.
    */
  private def lastAdmin(accountId: Long, contestId: Long, locking: Boolean)(implicit session: DBSession): Boolean =
    LastAdminGuard.leavesNoAdmin(accountId, contestId, User.NO_ROLE, locking)

  /** Whether the account administers the contest as stored now: an active Admin membership there, or a live series
    * grant whose account reach includes it (CA17).
    */
  private def administers(accountId: Long, contestId: Long)(implicit session: DBSession): Boolean =
    UserContestJdbc.find(accountId, contestId).exists(_.role == User.ADMIN_ROLE) ||
      SeriesAdminJdbc.seriesAccountContests(accountId).contains(contestId)

  /** Whether the account has a live invitation into the contest. */
  private def invited(accountId: Long, contestId: Long)(implicit session: DBSession): Boolean =
    AccountTokenJdbc.findByUser(accountId)
      .exists(t => t.live && t.purpose == AccountTokenJdbc.Invitation && t.contestId.contains(contestId))

  /** Whether the removal retires the account too (D4): a placeholder in no other contest, with no live invitation
    * into another one, that retirement's own rules let `actor` retire from this contest.
    */
  private def closesAccount(actor: User, account: User, contestId: Long)(implicit session: DBSession): Boolean =
    UserService.isPlaceholder(account) &&
      UserContestJdbc.findByUser(account.getId).forall(_.contestId == contestId) &&
      !AccountTokenJdbc.findByUser(account.getId).exists(t => t.live && !t.contestId.contains(contestId)) &&
      AccountRetirement.refusal(actor, account, Some(contestId)).isEmpty

  private def facts(actor: User, account: User, membership: UserContest, work: WorkInContest)(implicit
      session: DBSession): Facts = {
    // a live grant on the contest's series: its holder stays a conflict-of-interest person and opens the contest
    // without a membership (CoiMembers.forContest, SeriesAdminJdbc.seriesContests; a Juror row's exclusion goes with
    // the membership)
    val seriesHolder =
      SeriesAdminJdbc.liveForContest(membership.contestId).exists(_.userId == account.getId)
    Facts(membership.role, work, coi = !isRoot(account) && !seriesHolder && User.COI_ROLES.contains(membership.role),
      closesAccount = work.isEmpty && closesAccount(actor, account, membership.contestId),
      self = actor.id.contains(account.getId), keepsAccess = isRoot(account) || seriesHolder)
  }
}
