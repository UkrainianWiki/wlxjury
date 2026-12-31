package services

import db.scalikejdbc.{AccountChangeJdbc, AccountJoinJdbc, SeriesAdminJdbc}
import db.scalikejdbc.{
  AccountToken,
  AccountTokenJdbc,
  ApiTokenJdbc,
  PasswordUse,
  PoolTxRunner,
  QuietSession,
  User,
  UserContestJdbc,
  UserIdentityJdbc,
  WriteTx
}
import play.api.Logger
import scalikejdbc._
import ua.org.wikimedia.wlx.jury.LoginText

import java.security.SecureRandom
import java.sql.SQLIntegrityConstraintViolationException
import java.util.Base64
import scala.util.control.NonFatal

/** The links mailed to an account (V77, [[AccountTokenJdbc]]): an invitation and root's
  * password link set the password and prove the email; an email change's link proves the new
  * address. A link holds 32 random bytes; only their SHA-256 is stored. Single use, revocable,
  * expiring, bound to the account and to the address it was sent to. An invitation or a password
  * link may be accepted with a Google or Wikimedia identity in place of a password
  * ([[AccountTokenService.acceptLinkByProvider]]). It may instead be shared (V94,
  * [[ShareLinkService]]): shown once to the admin or root who created it, to pass on; accepting
  * one proves no email.
  *
  * Log lines (`security.account`) name accounts and links by id only: never an email, a name
  * or a token.
  */
object AccountTokenService {

  private val logger = Logger("security.account")

  /** How long a link is good for, by purpose. */
  val InvitationValidSeconds: Long = 7L * 24 * 3600
  val PasswordResetValidSeconds: Long = 7L * 24 * 3600
  val EmailChangeValidSeconds: Long = 24L * 3600

  /** As long as the chooser's choice waits in the session (F5). */
  val OAuthChooseValidSeconds: Long = 15L * 60

  def validSeconds(purpose: String): Long = purpose match {
    case AccountTokenJdbc.EmailChange   => EmailChangeValidSeconds
    case AccountTokenJdbc.PasswordReset => PasswordResetValidSeconds
    case AccountTokenJdbc.OAuthChoose   => OAuthChooseValidSeconds
    case _                              => InvitationValidSeconds
  }

  private val random = new SecureRandom()

  /** 32 random bytes, base64url without padding: 43 characters. */
  private val Format = "[A-Za-z0-9_-]{43}".r

  def generate(): String = {
    val bytes = new Array[Byte](32)
    random.nextBytes(bytes)
    Base64.getUrlEncoder.withoutPadding.encodeToString(bytes)
  }

  def hash(token: String): String = ApiTokenService.hash(token)

  /** A new link of the account, sent to `email` (or, `shared`, shown to its creator to pass on,
    * the account's address as it is now); its id and the token, to be mailed or shown once.
    * `unsent`: an invitation kept without a mail (V96), whose token nobody is shown. Logged
    * (`account_token_created`) at once, or, `logCreated` false (made inside a caller's
    * transaction), by the caller with [[logCreated]] once that has committed.
    */
  def create(
      userId: Long,
      purpose: String,
      email: String,
      contestId: Option[Long] = None,
      role: Option[String] = None,
      createdBy: Option[Long] = None,
      shared: Boolean = false,
      unsent: Boolean = false,
      logCreated: Boolean = true
  )(implicit session: DBSession): (Long, String) = {
    val token = generate()
    val id = AccountTokenJdbc.create(userId, purpose, hash(token), LoginText.email(email), contestId, role, createdBy,
      validSeconds(purpose), shared, unsent)
    if (logCreated) this.logCreated(id, userId, purpose, contestId, role, createdBy, shared, unsent)
    (id, token)
  }

  /** The `account_token_created` line of a link [[create]] made. */
  def logCreated(id: Long, userId: Long, purpose: String, contestId: Option[Long], role: Option[String],
      createdBy: Option[Long], shared: Boolean = false, unsent: Boolean = false): Unit =
    logger.info(
      s"account_token_created purpose=$purpose tokenId=$id accountId=$userId" +
        createdBy.fold("")(c => s" byAccountId=$c") + contestId.fold("")(c => s" contestId=$c") +
        role.fold("")(r => s" role=$r") + (if (shared) " shared=true" else "") + (if (unsent) " unsent=true" else ""))

  /** Why a link is refused: logged, never shown (every refusal shows the same page, N7). */
  sealed abstract class Refusal(val reason: String)
  case object Malformed extends Refusal("malformed")
  case object Unknown extends Refusal("unknown")
  case object WrongPurpose extends Refusal("purpose")
  case object NotLive extends Refusal("used_revoked_or_expired")
  case object AccountGone extends Refusal("account_missing")
  case object OtherAddress extends Refusal("email_changed")
  case object AddressTaken extends Refusal("email_taken")

  /** A shared link whose creator may no longer create it for the account ([[ShareLinkService]]). */
  case object CreatorNotAllowed extends Refusal("shared_link_creator_not_allowed")

  /** A shared link of an account without an email while Wikimedia sign-in is offered. */
  case object SignsInWithWikimedia extends Refusal("shared_link_signs_in_with_wikimedia")

  /** The account is in an account join (J-2): no link of it is accepted meanwhile (no role it would give). */
  case object InJoin extends Refusal("account_in_join")

  /** The account may use no password ([[db.scalikejdbc.PasswordUse]]): the link, unused, still takes a provider. */
  case object PasswordsOff extends Refusal("passwords_off")

  private def refused(refusal: Refusal, token: Option[AccountToken]): Left[Refusal, Nothing] = {
    val line =
      s"account_token_refused reason=${refusal.reason}" + token.fold("")(t => s" tokenId=${t.id} accountId=${t.userId}")
    // an unknown or malformed one is anyone's guess: INFO; a real link refused: WARN
    if (token.isEmpty) logger.info(line) else logger.warn(line)
    Left(refusal)
  }

  /** The link and its account, if `token` is a live link of one of `purposes` whose account
    * exists (not deleted) and, for a link that sets the password, still has the address it
    * was sent to. `wikimediaSignIn`: Wikimedia sign-in is offered, so a shared link of an account
    * without an email is refused ([[ShareLinkService]]: it signs in with Wikimedia).
    */
  def check(token: String, purposes: Seq[String], wikimediaSignIn: Boolean = false)(implicit
      session: DBSession
  ): Either[Refusal, (AccountToken, User)] =
    if (!Format.matches(token)) {
      logger.debug("account_token_refused reason=malformed")
      Left(Malformed)
    } else
      AccountTokenJdbc.findByHash(hash(token)) match {
        case None                                     => refused(Unknown, None)
        case Some(t) if !purposes.contains(t.purpose) => refused(WrongPurpose, Some(t))
        case Some(t)                                  => checked(t, wikimediaSignIn)
      }

  /** [[usable]], a refusal logged at once. */
  private def checked(t: AccountToken, wikimediaSignIn: Boolean = false)(implicit
      session: DBSession): Either[Refusal, (AccountToken, User)] =
    usable(t, wikimediaSignIn).left.flatMap(refused(_, Some(t)))

  /** The link and its account, if it is live and may be used now, or why not, for the caller to log. */
  private def usable(t: AccountToken, wikimediaSignIn: Boolean)(implicit
      session: DBSession): Either[Refusal, (AccountToken, User)] =
    if (!t.live) Left(NotLive)
    else
      User.findById(t.userId)(session).filter(_.deletedAt.isEmpty) match {
        case None => Left(AccountGone)
        case Some(user) if AccountTokenJdbc.BoundToEmail.contains(t.purpose) && user.emailLo != t.email =>
          Left(OtherAddress)
        // a shared link only while its creator could still create it for the account: a root
        // account, an admin, or a member of another contest since is no longer theirs to give
        case Some(user) if t.shared && !ShareLinkService.creatorMayStillShare(t, user) =>
          Left(CreatorNotAllowed)
        // nor, without an email, once Wikimedia sign-in is offered (configured since it was created)
        case Some(user) if t.shared && wikimediaSignIn && user.emailLo.isEmpty =>
          Left(SignsInWithWikimedia)
        // held by an account join (J-2): an acceptance (under the account's row lock, which the
        // join's start takes too) would give roles and a password to an account being joined
        case Some(user) if AccountJoinJdbc.joining(Seq(user.getId)).nonEmpty =>
          Left(InJoin)
        case Some(user) => Right(t -> user)
      }

  /** Accepts an invitation or a password link, in one transaction, the link's row locked:
    * the password becomes `passwordHash` (the old one stops working), and what accepting a link
    * proves follows ([[proveEmail]]; a shared link proves no email), and the account change log
    * gets its "Password set" entry, by the account itself ([[AccountChangeLog.linkUsed]]). The
    * account, as stored now. [[PasswordsOff]], nothing changed and the link still live, if the account may use no
    * password (`passwords`): asked under the locks, before the link is used, so that an invitation counts itself, and
    * again once it is, since an invitation whose sender may no longer give its role leaves the account without the
    * contest that allowed one. A provider may still accept the link then.
    */
  def acceptPasswordLink(token: String, passwordHash: String, passwords: PasswordUse, wikimediaSignIn: Boolean = false)
      : Either[Refusal, (AccountToken, User)] =
    if (!Format.matches(token)) Left(Malformed)
    else {
      // quiet: the statements bind the password hash, which must not reach the SQL log
      val result = undoneIfOff(PoolTxRunner.quiet.localTx { quiet =>
        implicit val session: DBSession = quiet.session
        // the account's row first, then the link's (the order of every transaction that locks
        // both: ShareLinkService.create, UserService.sendChooseLink, acceptByProvider,
        // acceptLinkByProvider, confirmEmailChange; UserService.addToContest's the account's row alone), before
        // the checks read its memberships: an add into another contest (UserService.addToContest,
        // which takes the account's lock too) commits before them, and READ COMMITTED reads it,
        // or waits for this acceptance
        AccountTokenJdbc.findByHash(hash(token)).foreach(t => User.lockRow(t.userId))
        AccountTokenJdbc.lockByHash(hash(token)) match {
          case None                                                          => refused(Unknown, None)
          case Some(t) if !AccountTokenJdbc.SetsPassword.contains(t.purpose) => refused(WrongPurpose, Some(t))
          case Some(t)                                                       =>
            checked(t, wikimediaSignIn).flatMap { case (link, user) =>
              if (!passwords.allowed(user.getId)) refused(PasswordsOff, Some(link))
              else proveEmail(link, user, NewPassword(passwordHash, quiet), emailProven = !link.shared)
                .fold(refused(_, Some(link)),
                  { case (proven, lines) =>
                    mustBeAllowed(user.getId, passwords, Some(link))
                    Right((link, proven, lines))
                  })
            }
        }
      })(refused(PasswordsOff, _))
      // the acceptance's lines after the commit (the write-path batch's rule)
      result.map { case (link, proven, lines) => lines.log(); link -> proven }
    }

  /** Thrown in the transaction of a new password, so that all of it is rolled back ([[mustBeAllowed]]). */
  private final class SwitchedOff(val link: Option[AccountToken]) extends RuntimeException(null, null, false, false)

  /** Undoes the transaction, a new password's, if the account may use no password after what it changed: the
    * invitations that allowed one before it are used or revoked by now ([[applyProof]]), their roles given or not.
    */
  private def mustBeAllowed(userId: Long, passwords: PasswordUse, link: Option[AccountToken] = None)(implicit
      session: DBSession): Unit =
    if (!passwords.allowed(userId)) throw new SwitchedOff(link)

  /** The transaction `tx`'s result, or `off` of its link once [[mustBeAllowed]] undid it. */
  private def undoneIfOff[A](tx: => A)(off: Option[AccountToken] => A): A =
    try tx
    catch { case e: SwitchedOff => off(e.link) }

  /** Accepts the account's live invitation or password link by a Google or Wikimedia sign-in
    * whose provider verified `verifiedEmail` (the user's decision 1, review B3): for an account
    * without a password only, whose current email, the link's address and `verifiedEmail` are
    * the same. In one transaction, the account's row and then the links' locked: what accepting
    * the link proves follows ([[proveEmail]], without a password), then `link` (the identity's
    * row, in the same transaction). The account as stored now; refused, changing nothing, without
    * such a link. Run again on a deadlock ([[db.scalikejdbc.WriteTx.retry]]): the body decides from
    * what it reads inside, and its log lines come after the commit.
    */
  def acceptByProvider[A](userId: Long, verifiedEmail: String)(
      link: (User, DBSession) => Either[A, Unit]): Either[Option[A], User] = {
    final class Abort(val error: Option[Any], val reason: String = "no_live_link")
        extends RuntimeException(null, null, false, false)
    try {
      val (proven, lines) = WriteTx.write { implicit session =>
        val email = LoginText.email(verifiedEmail)
        // the account's row, then its links' (acceptPasswordLink's order)
        val user = User.lockRow(userId).filter(_.deletedAt.isEmpty)
        val links = AccountTokenJdbc.lockLive(userId, AccountTokenJdbc.SetsPassword, email)
        // held by an account join (J-2): no link accepted meanwhile, under the row lock the join's start takes
        if (user.nonEmpty && AccountJoinJdbc.joining(Seq(userId)).nonEmpty)
          throw new Abort(None, reason = InJoin.reason)
        (links.headOption, user) match {
          case (Some(t), Some(u)) if u.password.isEmpty && u.emailLo == email && t.email == email =>
            // the provider verified the address: proven, whether the link was mailed or shared
            val (proven, lines) =
              proveEmail(t, u, NoPassword(session), emailProven = true).fold(_ => throw new Abort(None), identity)
            // the identity in the same transaction: a refusal undoes the proof too
            link(proven, session).fold(e => throw new Abort(Some(e)), _ => (proven, lines))
          case _ => throw new Abort(None)
        }
      }
      lines.log()
      Right(proven)
    } catch {
      case a: Abort =>
        if (a.error.isEmpty) logger.info(s"account_link_by_provider_refused reason=${a.reason} accountId=$userId")
        Left(a.error.map(_.asInstanceOf[A]))
    }
  }

  /** Accepts an invitation or a password link with a Google or Wikimedia identity, whatever address
    * the identity has: `tokenHash` is [[hash]] of the link's value. In one transaction, the account's
    * row and then the link's locked: the link is checked as [[acceptPasswordLink]] checks it, what
    * accepting it proves follows ([[proveEmail]]: a mailed link proves its address, a shared one none)
    * and the account's password is cleared, the account change log gets its entry, by the account itself
    * ([[AccountChangeLog.linkUsed]]), then `link` (the identity's row, in the same transaction).
    * The link, and the account as stored now. Left(Left(_)): the link is refused, logged;
    * Left(Right(_)): `link` refused, for the caller to log. Either way nothing is changed. Run again on
    * a deadlock, `link` too ([[db.scalikejdbc.WriteTx.retry]]), as [[acceptByProvider]].
    */
  def acceptLinkByProvider[A](tokenHash: String, wikimediaSignIn: Boolean)(
      link: (User, DBSession) => Either[A, Unit]): Either[Either[Refusal, A], (AccountToken, User)] = {
    // thrown in the transaction, so that a refusal at any point rolls all of it back
    final class Abort(val why: Either[(Refusal, Option[AccountToken]), A])
        extends RuntimeException(null, null, false, false)
    def refuse(refusal: Refusal, token: Option[AccountToken]): Nothing = throw new Abort(Left(refusal -> token))
    try {
      val (used, proven, lines) = WriteTx.write { implicit session =>
        // the account's row first, then the link's (acceptPasswordLink's order)
        AccountTokenJdbc.findByHash(tokenHash).foreach(t => User.lockRow(t.userId))
        val t = AccountTokenJdbc.lockByHash(tokenHash).getOrElse(refuse(Unknown, None))
        if (!AccountTokenJdbc.SetsPassword.contains(t.purpose)) refuse(WrongPurpose, Some(t))
        val (_, user) = usable(t, wikimediaSignIn).fold(refuse(_, Some(t)), identity)
        val (proven, lines) =
          proveEmail(t, user, NoPassword(session), emailProven = !t.shared).fold(refuse(_, Some(t)), identity)
        // the account change log, in the same transaction, as acceptPasswordLink's
        AccountChangeLog.linkUsed(t, user.getId, byProvider = true)
        link(proven, session).fold(e => throw new Abort(Right(e)), identity)
        (t, proven, lines)
      }
      lines.log()
      Right(used -> proven)
    } catch {
      case a: Abort => Left(a.why.left.map { case (refusal, token) => refused(refusal, token).value })
    }
  }

  /** What accepting `link` proves, shared by [[acceptPasswordLink]], [[acceptByProvider]] and
    * [[acceptLinkByProvider]] (and its writes, [[applyProof]], by [[setPasswordByAdmin]]) so that they
    * can't drift, in the caller's transaction with the link's row locked: the email is
    * verified, the password becomes the one given, or none (a provider's identity), `auth_version` goes up (every
    * session of the account ends), every API token of the account is revoked, its Google and
    * Wikimedia identities are unlinked (B1: the account may have changed hands; a provider's
    * sign-in links its own after this), the account's pending invitations sent to this address
    * give their roles if whoever sent each may still give it in that contest ([[mayStillGrant]]),
    * and every other unused link of the account, of any purpose (an email change a former holder
    * of the password asked for included, M1), is revoked. The account, as stored now, and the
    * acceptance's log lines, for the caller to write after the commit; a refusal is the caller's to log.
    *
    * `emailProven` false (a shared link: its holder got it from the link's
    * creator, not from the address): the email and the wiki account become unverified, since
    * the link's holder proved neither (otherwise another contest's admin could add the
    * account directly, [[User.mayTakeAccessRole]], and the address's owner link a Google sign-in
    * to it): a later add from another contest mails an invitation, whose acceptance sets the
    * password again and verifies the email. (Not so once a provider's identity accepted the shared link: an
    * account without a password may take a role directly.) A pending invitation gives its role only if the
    * link's creator may give it in that contest too (the others are revoked with the rest).
    */
  private def proveEmail(link: AccountToken, user: User, tx: ProofTx, emailProven: Boolean)
      : Either[Refusal, (User, Accepted)] = {
    implicit val session: DBSession = tx.session
    val pending = AccountTokenJdbc.pendingInvitationsOf(user.getId, link.email)
    if (!AccountTokenJdbc.markUsed(link.id)) Left(NotLive)
    else {
      val proof = applyProof(user, Some(link.id), link.createdBy, pending, tx, emailProven)
      // the account change log, in the same transaction: the password a link set, by the account
      // itself (a provider's identity sets none: acceptLinkByProvider writes its own entry)
      if (tx.setsPassword) AccountChangeLog.linkUsed(link, user.getId)
      val by = if (!tx.setsPassword) "provider" else if (link.shared) "shared_link" else "link"
      val line =
        s"account_link_accepted purpose=${link.purpose} tokenId=${link.id} accountId=${user.getId} by=$by " +
          s"emailProven=$emailProven ${proof.counts}"
      Right(proof.user -> Accepted(line, proof.dropped))
    }
  }

  /** The log lines of an acceptance: its own, and the roles it dropped ([[Proof.dropped]]). */
  private final case class Accepted(line: String, dropped: Seq[String]) {
    def log(): Unit = {
      dropped.foreach(logger.warn(_))
      logger.info(line)
    }
  }

  /** The transaction a proof ([[proveEmail]], [[applyProof]]) runs in, and the password it sets if any. With one,
    * the session is the quiet one that stores the hash: every write of the proof, the hash's included, is on
    * the one connection that holds the account's row lock ([[db.scalikejdbc.TxRunner.quiet]]).
    */
  private sealed trait ProofTx {
    def session: DBSession
    def setsPassword: Boolean
  }

  /** A proof by a provider's identity, which clears the password if there is one, in `session`'s transaction. */
  private final case class NoPassword(session: DBSession) extends ProofTx {
    def setsPassword: Boolean = false
  }

  /** A proof that sets the password to `hash`, in `quiet`'s transaction. */
  private final case class NewPassword(hash: String, quiet: QuietSession) extends ProofTx {
    def session: DBSession = quiet.session
    def setsPassword: Boolean = true
  }

  /** What [[applyProof]] changed: the account as stored now, the counts for the log line, and the lines of the
    * invitations' roles not given (`dropped`). All of them are for the caller to write after the commit: what is
    * rolled back is never in the log.
    */
  private final case class Proof(user: User, apiTokensRevoked: Int, identitiesUnlinked: Int, linksRevoked: Int,
      memberships: Seq[String], dropped: Seq[String]) {

    /** The counts' part of both log lines, the same in each: counts and contest:role pairs only. */
    def counts: String =
      s"apiTokensRevoked=$apiTokensRevoked identitiesUnlinked=$identitiesUnlinked linksRevoked=$linksRevoked " +
        s"memberships=${memberships.mkString(",")}"
  }

  /** The writes of [[proveEmail]] once its link is used, shared with [[setPasswordByAdmin]] (which
    * uses no link: `usedLinkId` None, `createdBy` the admin or root who set the password), in the
    * caller's transaction with the account's row locked: `pending` are the account's pending
    * invitations, read before the link was marked used.
    */
  private def applyProof(user: User, usedLinkId: Option[Long], createdBy: Option[Long], pending: Seq[AccountToken],
      tx: ProofTx, emailProven: Boolean): Proof = {
    implicit val session: DBSession = tx.session
    tx match {
      case NewPassword(h, quiet) => storeProvenHash(user.getId, h, emailProven)(quiet)
      case NoPassword(_)         => clearPassword(user.getId, emailProven)
    }
    val revokedApiCount = ApiTokenJdbc.revokeAll(user.getId)
    val unlinked = UserIdentityJdbc.deleteByUser(user.getId)
    val dropped = Seq.newBuilder[String]
    // the invitations used, and the roles their senders may still give
    val granted = pending.flatMap { p =>
      val grantable = p.contestId.exists(c => emailProven || mayGrant(createdBy, c))
      val used = usedLinkId.contains(p.id) || grantable && AccountTokenJdbc.markUsed(p.id)
      for {
        contestId <- p.contestId
        role <- p.role
        if used && grantable
        if mayStillGrant(p, contestId) || {
          dropped +=
            s"invitation_role_dropped reason=inviter_no_longer_admin tokenId=${p.id} accountId=${user.getId} " +
              s"contestId=$contestId"
          false
        }
      } yield (p, contestId, role)
    }
    // the contest's last admin keeps the role (the remove-member plan's D2) unless root sent the invitation (root as
    // stored now, as mayGrant reads the sender): one made while another admin remained doesn't demote them once none
    // does. Every contest where a role would lower the account's Admin membership, root's invitations included (their
    // writes take Admin rows too), has its Admin memberships locked first, in contest id order, once every link is
    // marked (users → account_token → user_contest), so that two acceptances never take them in opposite orders
    // (LastAdminGuard); the check itself is for the others' invitations only
    granted.collect { case (_, c, r) if r != User.ADMIN_ROLE && LastAdminGuard.isAdmin(user.getId, c) => c }
      .distinct.sorted.foreach(UserContestJdbc.lockAdmins(_))
    val guarded = granted.filterNot { case (p, _, _) => sentByRoot(p.createdBy) }
    val roles = granted.flatMap { case (p, contestId, role) =>
      if (guarded.exists(_._1.id == p.id) && LastAdminGuard.leavesNoAdmin(user.getId, contestId, role)) {
        dropped +=
          s"invitation_role_dropped reason=last_admin tokenId=${p.id} accountId=${user.getId} contestId=$contestId"
        None
      } else {
        UserContestJdbc.setMembership(user.getId, contestId, role)
        Some(s"$contestId:$role")
      }
    }
    val revokedLinks = AccountTokenJdbc.revokeUnused(user.getId, AccountTokenJdbc.AllPurposes)
    Proof(User.findById(user.getId)(session).get, revokedApiCount, unlinked, revokedLinks, roles, dropped.result())
  }

  /** [[applyProof]]'s password: the hash stored, the email verified if `emailProven` (a proved
    * address is its owner's: no longer one an admin set, V96), else the email and the wiki account
    * unverified; every session ends. In the transaction's quiet session: the statement binds the
    * hash.
    */
  private def storeProvenHash(userId: Long, hash: String, emailProven: Boolean)(implicit q: QuietSession): Unit = {
    implicit val session: DBSession = q.session
    if (emailProven)
      sql"""UPDATE users SET password = $hash, email_verified_at = NOW(3), email_set_by_admin_at = NULL,
              auth_version = ${User.BumpAuthVersion}
            WHERE id = $userId""".update.apply()
    else
      sql"""UPDATE users SET password = $hash, email_verified_at = NULL, wiki_account_verified_at = NULL,
              auth_version = ${User.BumpAuthVersion}
            WHERE id = $userId""".update.apply()
    ()
  }

  /** [[applyProof]] without a password: the one stored is cleared (its holder may be a former one), the
    * verifications and the sessions as [[storeProvenHash]]'s.
    */
  private def clearPassword(userId: Long, emailProven: Boolean)(implicit session: DBSession): Unit = {
    if (emailProven)
      sql"""UPDATE users SET password = NULL, email_verified_at = NOW(3), email_set_by_admin_at = NULL,
              auth_version = ${User.BumpAuthVersion}
            WHERE id = $userId""".update.apply()
    else
      sql"""UPDATE users SET password = NULL, email_verified_at = NULL, wiki_account_verified_at = NULL,
              auth_version = ${User.BumpAuthVersion}
            WHERE id = $userId""".update.apply()
    ()
  }

  /** Sets another account's password from its edit page (the maintainer, 2026-11-10: while new
    * ways of signing in are tried, admins and root keep setting it, as before S2): exactly where
    * `actor` may create a shared password link for the account in `contestId`
    * ([[ShareLinkService.mayCreate]]: root for anyone; an admin only for an active juror or
    * organizer whose every tie is in their contests, never root, another admin or themselves),
    * and with what using that link does ([[applyProof]], the email unproven): the password
    * becomes `passwordHash`, the email and the wiki account become unverified, `auth_version`
    * goes up (every session ends), API tokens are revoked, Google and Wikimedia identities
    * unlinked, pending invitations `actor` may give give their roles, and every other unused link
    * is revoked. In one quiet transaction (the statements bind the hash), the account's row locked
    * and the rule checked again inside, and whether the account may use a password once more after the invitations
    * are used or revoked, as [[acceptPasswordLink]] does ([[ShareLinkService.PasswordsOff]], nothing changed); the log
    * line after the commit. The account as stored now.
    */
  def setPasswordByAdmin(actor: User, accountId: Long, contestId: Option[Long], passwordHash: String,
      wikimediaSignIn: Boolean, passwords: PasswordUse, comment: Option[String] = None,
      logContest: Option[Long] = None): Either[ShareLinkService.Refusal, User] = {
    val result = undoneIfOff[Either[ShareLinkService.Refusal, Proof]](PoolTxRunner.quiet.localTx { quiet =>
      implicit val session: DBSession = quiet.session
      User.lockRow(accountId).toRight(ShareLinkService.NotInContest).flatMap { account =>
        // an account an account join holds (J-2): its pending invitations would give roles meanwhile
        (if (AccountJoinJdbc.joining(Seq(accountId)).nonEmpty) Some(ShareLinkService.InJoin)
         else ShareLinkService.mayCreate(actor, account, AccountTokenJdbc.PasswordReset, contestId, wikimediaSignIn,
           passwords))
          .toLeft(())
          .map { _ =>
            // the invitations a shared link sent to the account's address would find
            val pending = AccountTokenJdbc.pendingInvitationsOf(accountId, account.emailLo)
            val proof =
              applyProof(account, None, actor.id, pending, NewPassword(passwordHash, quiet), emailProven = false)
            mustBeAllowed(accountId, passwords)
            // the account change log, in the same transaction (never the hash), in the account's
            // contest (`logContest`), not the request's
            AccountChangeLog.record(actor, accountId, logContest, AccountChangeJdbc.Password,
              comment = comment)
            proof
          }
      }
    })(_ => Left(ShareLinkService.PasswordsOff))
    result match {
      case Right(proof) =>
        proof.dropped.foreach(logger.warn(_))
        logger.info(
          s"password_set_by_admin accountId=$accountId byAccountId=${actor.getId}" +
            contestId.fold("")(c => s" contestId=$c") + s" emailProven=false sessionsEnded=true ${proof.counts}")
        Right(proof.user)
      case Left(refused) =>
        logger.info(s"password_set_by_admin_refused reason=${refused.reason} accountId=$accountId " +
          s"byAccountId=${actor.getId}")
        Left(refused)
    }
  }

  /** Uses a live chooser link (`oauth_choose`) of the account: its row locked, marked used; the
    * account, if the link is live, the account's and its address still the same.
    */
  def useChooseLink(token: String): Either[Refusal, User] =
    if (!Format.matches(token)) Left(Malformed)
    else
      PoolTxRunner.localTx { implicit session =>
        AccountTokenJdbc.lockByHash(hash(token)) match {
          case None                                                 => refused(Unknown, None)
          case Some(t) if t.purpose != AccountTokenJdbc.OAuthChoose => refused(WrongPurpose, Some(t))
          case Some(t)                                              =>
            checked(t).flatMap { case (link, user) =>
              if (!AccountTokenJdbc.markUsed(link.id)) refused(NotLive, Some(link)) else Right(user)
            }
        }
      }

  /** Whether the invitation's sender may still give its role in the contest (L4): root, or an
    * admin of that contest now (adding people is theirs: [[controllers.UserController]]'s add
    * row and import). An invitation is the sender's act, not the contest's: one sent by an admin
    * who has been removed since gives no role.
    */
  private def mayStillGrant(invitation: AccountToken, contestId: Long)(implicit session: DBSession): Boolean =
    mayGrant(invitation.createdBy, contestId)

  /** Whether the account `senderId` may give a role in the contest now: root, or its admin by a real
    * row or by a live series grant that reaches the contest (CA17,
    * [[db.scalikejdbc.SeriesAdminJdbc.seriesAccountContests]]: from the database, so an invitation
    * issued under a grant is refused once the grant is revoked).
    */
  private def mayGrant(senderId: Option[Long], contestId: Long)(implicit session: DBSession): Boolean =
    sentByRoot(senderId) || liveSender(senderId).exists { sender =>
      UserContestJdbc.find(sender.getId, contestId).exists(_.role == User.ADMIN_ROLE) ||
        SeriesAdminJdbc.seriesAccountContests(sender.getId).contains(contestId)
    }

  /** The sender's account as stored now, if not deleted. */
  private def liveSender(senderId: Option[Long])(implicit session: DBSession): Option[User] =
    senderId.flatMap(id => User.findById(id)(session)).filter(_.deletedAt.isEmpty)

  /** Whether the sender is root as stored now (not deleted): its invitation may change any role, the last admin's
    * included (the remove-member plan's D2).
    */
  private def sentByRoot(senderId: Option[Long])(implicit session: DBSession): Boolean =
    liveSender(senderId).exists(_.isRoot)

  /** Confirms an email change: the account's email becomes the link's address, verified, and
    * `auth_version` goes up. Refused, changing nothing, if another account has that address
    * now.
    */
  def confirmEmailChange(token: String): Either[Refusal, (String, User)] =
    if (!Format.matches(token)) Left(Malformed)
    else
      try {
        var confirmed = Option.empty[String] // logged after the commit
        val result = PoolTxRunner.localTx { implicit session =>
          // the account's row first, then the link's: every transaction's order (acceptPasswordLink),
          // so that a share or an acceptance on the same account never deadlocks with this one
          AccountTokenJdbc.findByHash(hash(token)).foreach(t => User.lockRow(t.userId))
          AccountTokenJdbc.lockByHash(hash(token)) match {
            case None                                                 => refused(Unknown, None)
            case Some(t) if t.purpose != AccountTokenJdbc.EmailChange => refused(WrongPurpose, Some(t))
            case Some(t)                                              =>
              checked(t).flatMap { case (link, user) =>
                val taken = sql"SELECT COUNT(*) FROM users WHERE email = ${link.email} AND id <> ${user.getId}"
                  .map(_.long(1)).single.apply().getOrElse(0L) > 0
                if (taken) refused(AddressTaken, Some(link))
                else if (!AccountTokenJdbc.markUsed(link.id)) refused(NotLive, Some(link))
                else {
                  // a new address: auth_version + 1, every session of the account ends
                  User.setEmail(user.getId, link.email, verified = true)
                  // a password link sent to the old address must not set the password any more
                  AccountTokenJdbc.revokeUnused(user.getId,
                    AccountTokenJdbc.SetsPassword :+ AccountTokenJdbc.EmailChange)
                  confirmed = Some(s"email_change_confirmed tokenId=${link.id} accountId=${user.getId}")
                  Right(user.email -> User.findById(user.getId)(session).get)
                }
              }
          }
        }
        confirmed.foreach(line => logger.info(line))
        result
      } catch {
        // another account took the address meanwhile (the unique key)
        case e: SQLIntegrityConstraintViolationException =>
          logger.warn(s"account_token_refused reason=${AddressTaken.reason} error=${e.getClass.getName}")
          Left(AddressTaken)
        case NonFatal(e) if Option(e.getCause).exists(_.isInstanceOf[SQLIntegrityConstraintViolationException]) =>
          logger.warn(s"account_token_refused reason=${AddressTaken.reason} error=${e.getClass.getName}")
          Left(AddressTaken)
      }
}
