package services.oauth

import db.scalikejdbc.{PasswordUse, PoolTxRunner, User, UserIdentity, UserIdentityJdbc}
import play.api.Logger
import scalikejdbc._
import services.AccountTokenService
import ua.org.wikimedia.wlx.jury.LoginText

import java.sql.SQLIntegrityConstraintViolationException

/** Why a Google or Wikimedia identity does not sign anyone in; `messageKey` is what the page
  * says, `reason` what the log line says.
  */
sealed abstract class LinkError(val messageKey: String, val reason: String)

object LinkError {

  /** No account matches it: sign-in never creates one; accounts come from invitations (S2). */
  case object NoAccount extends LinkError("oauth.no.account", "no_account")

  /** Several accounts match it (a wiki account and an email of two accounts), or its account has
    * no login name of its own.
    */
  case object Ambiguous extends LinkError("oauth.ambiguous", "ambiguous")

  /** The one account it matches may be held by someone else (S2): its email unverified while it
    * has a password, or no live invitation to prove it with, or its wiki account not a
    * placeholder's. Its holder signs in with the password (or accepts their invitation) and
    * links the identity from their profile.
    */
  case object Unverified extends LinkError("oauth.unverified", "unverified")

  /** The account with this wiki name has, or had, a Wikimedia identity: a by-name link could be a
    * renamed account's name taken by someone else (M1).
    */
  case object OtherWikimediaIdentity extends LinkError("oauth.wiki.other.identity", "other_wikimedia_identity")

  /** A Google sign-in whose address Google is not authoritative for (no Gmail address, no
    * Workspace account: M4): the person accepts the mailed invitation first, then links Google
    * from their profile.
    */
  case object EmailNotAuthoritative extends LinkError("oauth.google.email.not.proof", "email_not_authoritative")

  /** Several accounts have its Wikimedia username as their wiki account (duplicates): the user
    * chooses one ([[controllers.OAuthController]]'s chooser; root accounts are left out).
    */
  final case class Choose(accounts: Seq[User]) extends LinkError("oauth.ambiguous", "choose")

  /** It was unlinked (by its user, or as its account changed hands): a first sign-in never links
    * it again; only its holder's own profile does (review F2).
    */
  case object UnlinkedBefore extends LinkError("oauth.unlinked.before", "unlinked_before")

  /** The account changed hands, or its sessions ended, since the proof (a session, a password, a mailed link) that the
    * link rests on was checked: nothing is linked (docs/security/secure-coding.md §15).
    */
  case object AccountChanged extends LinkError("oauth.failed", "account_changed")

  /** Linking it to an account: it is linked to another one already. */
  case object LinkedToOther extends LinkError("oauth.linked.other", "linked_to_other")
}

/** Finds the account a Google or Wikimedia identity signs in to (S2's account rules and the
  * OAuth review's fixes, docs/oauth.md, docs/security/secure-coding.md §14).
  *
  * An identity signed in with before (user_identity) keeps its account, unless that is deleted.
  * On its first sign-in it is linked to the one existing account its provider names (root's too,
  * by the same rules: the user's decision on B2), and only if nobody else may hold that account:
  *
  *  - by email (provider-verified, and the provider authoritative for it: M4,
  *    [[ExternalProfile.emailAuthoritative]]): the account's email is verified; or the account has no
  *    password and a live invitation or password link to that same address, which the sign-in
  *    then accepts as following the link would, without a password
  *    ([[AccountTokenService.acceptByProvider]]: the user's decision 1, review B3);
  *  - by wiki account (the Wikimedia username): only an account nobody has ever held
  *    ([[User.unclaimed]]: no password, no email, its wiki account never verified, M1, and no identity
  *    of any provider now or before, as a shared link accepted with Google leaves).
  *
  * Otherwise a [[LinkError]]: the holder signs in with the password and links from their profile.
  * A sign-in never creates an account.
  */
object IdentityLinker {

  private val log = Logger("security.account")

  /** The accounts a first sign-in's address and name find, read together ([[resolve]]): `hadIdentity`, those of
    * `byAccount` a Wikimedia identity has or had ([[hadWikimediaIdentity]]); `unclaimed`, those nobody has ever
    * held ([[User.unclaimed]]).
    */
  private final case class Candidates(byEmail: Seq[User], byAccount: Seq[User], choosable: Seq[User],
      hadIdentity: Set[Long], unclaimed: Set[Long])

  def resolve(profile: ExternalProfile): Either[LinkError, User] = {
    // the identity, else the accounts its address and name find, in one read; the writes after it
    val (found, candidates) = PoolTxRunner.read { implicit s =>
      UserIdentityJdbc.findAny(profile.provider, profile.subject) match {
        case None =>
          val byAccount = accountUsers(profile)
          // a protected account (root, a series admin: contest series plan §3.3) is never linked here
          (None,
            Some(Candidates(emailUsers(profile), byAccount, byAccount.filterNot(User.isProtectedTarget(_)),
              byAccount.filter(hadWikimediaIdentity(_)).flatMap(_.id).toSet,
              byAccount.filter(User.unclaimed(_)).flatMap(_.id).toSet)))
        case some => (some, None)
      }
    }
    found match {
      case Some((identity, false)) => known(identity, profile)
      case Some((_, true))         => Left(LinkError.UnlinkedBefore)
      case None                    =>
        val Candidates(byEmail, byAccount, choosable, hadIdentity, unclaimed) = candidates.get
        if (byAccount.size > 1 && choosable.nonEmpty) Left(LinkError.Choose(choosable))
        else (byAccount ++ byEmail).distinctBy(_.id) match {
          case Seq() if profile.emailNotAuthoritative => Left(LinkError.EmailNotAuthoritative)
          case Seq()                                  => Left(LinkError.NoAccount)
          case Seq(user)                              =>
            val email = byEmail.exists(_.id == user.id)
            val name = byAccount.exists(_.id == user.id)
            if (email && user.emailVerified)
              linkByEmail(user, profile)
            else if (email && user.password.isEmpty) byInvitation(user, profile)
            else if (name && user.id.exists(hadIdentity)) Left(LinkError.OtherWikimediaIdentity)
            else if (name && user.id.exists(unclaimed)) linkByName(user, profile)
            else Left(LinkError.Unverified)
          case _ => Left(LinkError.Ambiguous)
        }
    }
  }

  /** A first sign-in by the verified address of `user` as [[resolve]] read it: only while the address is still the
    * account's and verified, checked again under its lock ([[linkLocked]]).
    */
  private[oauth] def linkByEmail(user: User, profile: ExternalProfile): Either[LinkError, User] =
    linkLocked(user, profile)(_ =>
      locked =>
        Either.cond(locked.emailVerified && profile.verifiedEmail.contains(locked.emailLo), (), LinkError.Unverified))

  /** An identity signed in with before, as [[resolve]] read it: [[knownLocked]], then [[invitationAccepted]]. */
  private[oauth] def known(identity: UserIdentity, profile: ExternalProfile): Either[LinkError, User] =
    knownLocked(identity, profile).flatMap(invitationAccepted(_, identity, profile))

  /** The account of an identity signed in with before. Decided in one transaction on the account's row,
    * locked, and the identity read again under that lock (whoever unlinks it holds the row): one unlinked or moved
    * since signs in to nothing. The account returned is as that transaction read it, its session version too, so that
    * a handover after it ends this sign-in as any other session.
    */
  private[oauth] def knownLocked(identity: UserIdentity, profile: ExternalProfile): Either[LinkError, User] =
    PoolTxRunner.write { implicit s =>
      User.lockRow(identity.userId).filter(_.deletedAt.isEmpty).toRight(LinkError.NoAccount).flatMap { user =>
        UserIdentityJdbc.find(profile.provider, profile.subject).filter(_.userId == user.getId)
          .toRight(LinkError.UnlinkedBefore).map { linked =>
            val renamed = renamedAway(user, linked, profile)
            if (renamed) User.unverifyWikiAccount(user.getId)
            UserIdentityJdbc.touch(identityOf(profile, user.getId))
            verifyWikiAccount(user, profile)
            User.findById(user.getId).getOrElse(user) -> renamed
          }
      }
    }.map { case (user, renamed) =>
      if (renamed) log.warn(s"wiki_account_unverified reason=wikimedia_renamed accountId=${user.getId}")
      user
    }

  /** `user`, as [[knownLocked]] left it, signing in by the invitee's own address, proven by the provider, with a live
    * link: accepted as the link would be (B3); the identity, which that unlinks, is linked again in its transaction.
    * Refused (no live link, or another sign-in accepted it since), the account may have changed since `user` was read:
    * decided once more by the identity, under the lock ([[knownLocked]]), never by reading the account again alone.
    */
  private[oauth] def invitationAccepted(user: User, identity: UserIdentity,
      profile: ExternalProfile): Either[LinkError, User] =
    if (!user.emailVerified && user.password.isEmpty && profile.verifiedEmail.contains(user.emailLo))
      AccountTokenService.acceptByProvider[LinkError](user.getId, user.emailLo) { (_, s) =>
        link(user.getId, profile, relink = true)(s)
      }.left.flatMap(_ => knownLocked(identity, profile))
    else Right(user)

  /** A first sign-in by an invitee's own address (B3): only with a live invitation or password
    * link to it, which it accepts; the identity is linked in that transaction.
    */
  private def byInvitation(user: User, profile: ExternalProfile): Either[LinkError, User] =
    AccountTokenService.acceptByProvider[LinkError](user.getId, profile.verifiedEmail.getOrElse("")) { (_, s) =>
      link(user.getId, profile)(s)
    }.left.map(_.getOrElse(LinkError.Unverified))

  /** A first sign-in by the wiki name alone, of `user` as [[resolve]] read it: only while nobody has ever held the
    * account, checked again under its lock ([[linkLocked]]).
    */
  private[oauth] def linkByName(user: User, profile: ExternalProfile): Either[LinkError, User] =
    linkLocked(user, profile) { implicit s => locked =>
      if (sameWikiAccount(locked, profile)) unheldOrOwn(locked, profile) else Left(LinkError.NoAccount)
    }

  /** Those of the accounts without an email or a password they may use ([[PasswordUse.usable]]) that a Wikimedia
    * sign-in by their wiki account signs in to, as [[resolve]] decides: by a linked Wikimedia identity of that name,
    * or, for an account nobody has ever held ([[User.unclaimed]]), by the name alone. Not one that has, or had, other
    * identities only, one linked to a Wikimedia account of another name, nor one whose wiki account is verified though
    * no identity is left. In two queries at most. What the users page and the edit page tell of the account. A wiki
    * name that more than one account has isn't covered: a first sign-in by it offers the choice of an account
    * ([[LinkError.Choose]]) or is refused, and a linked identity's sign-in is refused as [[LinkError.Ambiguous]], as
    * the name is no login of one account ([[controllers.OAuthController.loginName]]).
    */
  def signInWithWikimedia(accounts: Seq[User], passwords: PasswordUse)(implicit session: DBSession): Set[Long] = {
    val wikiOnly = accounts.filter(u => u.emailLo.isEmpty && u.wikiAccount.exists(_.trim.nonEmpty))
    val usable = passwords.usableAmong(wikiOnly)
    val asked = wikiOnly.filterNot(u => usable.contains(u.getId))
    val identities = UserIdentityJdbc.findAnyOf(asked.map(_.getId))
    asked.filter { u =>
      identities.getOrElse(u.getId, Nil) match {
        case Nil => User.nothingHeld(u)
        case ids => ids.exists { case (identity, unlinked) => !unlinked && sameWikiAccount(u, profileOf(identity)) }
      }
    }.map(_.getId).toSet
  }

  /** The wiki account of the account `u` if nobody has ever held it, else NULL: [[User.unclaimed]] in SQL, for a list or
    * a count of many accounts ([[services.SignInWays]]). Whether a first Wikimedia sign-in by the name is then linked
    * to it: [[soleByName]].
    */
  val unclaimedWikiAccount: SQLSyntax =
    sqls"""IF(u.password IS NULL AND COALESCE(u.email, '') = '' AND u.wiki_account_verified_at IS NULL
              AND NOT EXISTS (SELECT 1 FROM user_identity held WHERE held.user_id = u.id), u.wiki_account, NULL)"""

  /** Those of the accounts, each with its wiki account, whose name no other live account has, as [[wikiAccountUsers]]
    * reads one name; in one query. A first sign-in by a name that several have offers a choice, or is refused.
    */
  def soleByName(accounts: Seq[(Long, String)])(implicit session: DBSession): Set[Long] = {
    val named = accounts.flatMap { case (id, account) => normalized(account).map(id -> _) }
    if (named.isEmpty) Set.empty
    else {
      val holders = accountsNamed(named.map(_._2).distinct).flatMap(u => u.wikiAccount.flatMap(normalized))
        .groupBy(identity).view.mapValues(_.size).toMap
      named.collect { case (id, name) if holders.get(name).contains(1) => id }.toSet
    }
  }

  /** Whether the chooser may link the account without a proof: the same rule as a by-name first
    * sign-in ([[User.unclaimed]]), never root.
    */
  def choosableDirectly(user: User)(implicit session: DBSession): Boolean =
    !User.isProtectedTarget(user) && User.unclaimed(user)

  /** Links the identity to the account chosen and marks its wiki account, the identity's username,
    * verified. `proven`: after a proof of control, only while the account is as `user`, read with the
    * proof ([[User.unchangedSince]]); else directly, only while nobody has ever held the account.
    * Root or a series admin is never linked so ([[LinkError.NoAccount]]), also one made so since the choice was
    * offered. Checked under the account's lock ([[linkLocked]]).
    */
  def linkChosen(user: User, profile: ExternalProfile, proven: Boolean): Either[LinkError, User] =
    linkLocked(user, profile) { implicit s => locked =>
      if (!sameWikiAccount(locked, profile) || User.isProtectedTarget(locked)) Left(LinkError.NoAccount)
      else if (proven) unchanged(user, locked)
      else unheldOrOwn(locked, profile)
    }

  /** Links the identity to the account of `user`, the session's as read when it was checked: only while the account is
    * unchanged since ([[User.unchangedSince]]). One unlinked before is linked again (F2). A Wikimedia identity by the
    * account's own wiki account verifies that. The account as stored now.
    */
  def linkOwn(user: User, profile: ExternalProfile): Either[LinkError, User] =
    linkLocked(user, profile, relink = true)(_ => unchanged(user, _))

  /** Whether the locked account is still as `proven`, read with the proof the link rests on. */
  private def unchanged(proven: User, locked: User): Either[LinkError, Unit] =
    Either.cond(locked.unchangedSince(proven), (), LinkError.AccountChanged)

  /** Links the identity to the account, and marks its wiki account verified if that is the identity's username, if
    * `allowed` says so of the account's row read again under its lock, in the link's transaction (users for update,
    * then the grants and the identity: db §7.1): the account may have been claimed (a link's acceptance takes the same
    * lock), changed or deleted since `user` was read. The account as that transaction leaves it: a session of it made
    * from what is returned ends with any handover after.
    */
  private def linkLocked(user: User, profile: ExternalProfile, relink: Boolean = false)(
      allowed: DBSession => User => Either[LinkError, Unit]): Either[LinkError, User] =
    PoolTxRunner.write { implicit s =>
      for {
        locked <- User.lockRow(user.getId).filter(_.deletedAt.isEmpty).toRight(LinkError.NoAccount)
        _ <- allowed(s)(locked)
        _ <- link(locked.getId, profile, relink)
      } yield {
        verifyWikiAccount(locked, profile)
        User.findById(locked.getId).getOrElse(locked)
      }
    }

  /** Whether the identity may be linked to the locked account without a proof: nobody has ever held it
    * ([[User.unclaimed]]), or this very identity is linked to it since, by the person's other sign-in at once.
    */
  private def unheldOrOwn(locked: User, profile: ExternalProfile)(implicit
      session: DBSession): Either[LinkError, Unit] =
    Either.cond(
      User.unclaimed(locked) ||
        UserIdentityJdbc.find(profile.provider, profile.subject).exists(_.userId == locked.getId),
      (), LinkError.Unverified)

  /** Whether a Wikimedia identity has (one linked) or had (its wiki account verified: only a
    * Wikimedia identity verifies one) this account's wiki account (M1).
    */
  private[oauth] def hadWikimediaIdentity(user: User)(implicit session: DBSession): Boolean =
    user.wikiAccountVerified || UserIdentityJdbc.hasProvider(user.getId, OAuthProviders.Wikimedia)

  /** M1: whether the linked Wikimedia account was renamed away from the verified wiki account: the name
    * is no longer proven (someone else may register it).
    */
  private def renamedAway(user: User, identity: UserIdentity, profile: ExternalProfile): Boolean =
    profile.provider == OAuthProviders.Wikimedia && user.wikiAccountVerified && {
      def norm(n: Option[String]) = n.flatMap(User.normalizeWikiAccount(_).toOption.flatten)
      val account = norm(user.wikiAccount)
      account.nonEmpty && norm(identity.username) == account && wikiName(profile) != account
    }

  /** Links the identity to the user (who signed in and asked to, or [[resolve]]'s match), or
    * records a sign-in if it is theirs already. An unlinked one (a tombstone) is linked again only
    * if `relink`: from the user's own profile, or the identity signing in itself (F2). The caller holds
    * the account's row lock and has decided under it that the link may be made.
    */
  def link(userId: Long, profile: ExternalProfile, relink: Boolean = false)(implicit
      session: DBSession
  ): Either[LinkError, Unit] =
    UserIdentityJdbc.findAny(profile.provider, profile.subject) match {
      case Some((identity, false)) if identity.userId == userId =>
        Right(UserIdentityJdbc.touch(identityOf(profile, userId)))
      case Some((_, false)) =>
        Left(LinkError.LinkedToOther)
      case Some((_, true)) =>
        if (relink && UserIdentityJdbc.relink(identityOf(profile, userId))) Right(()) else Left(LinkError.UnlinkedBefore)
      case None =>
        try Right(UserIdentityJdbc.create(identityOf(profile, userId)))
        catch {
          // linked meanwhile, by a concurrent sign-in (perhaps to this very user), or the
          // user is gone (the foreign key)
          case _: SQLIntegrityConstraintViolationException =>
            UserIdentityJdbc.find(profile.provider, profile.subject) match {
              case Some(identity) if identity.userId == userId => Right(())
              case Some(_)                                     => Left(LinkError.LinkedToOther)
              case None                                        => Left(LinkError.NoAccount)
            }
        }
    }

  /** Links the identity that accepts a link ([[services.AccountTokenService.acceptLinkByProvider]]), in its
    * transaction: one the account had before too, since accepting unlinks them all. One of another account,
    * an unlinked one included, is [[LinkError.LinkedToOther]] and never moved, also if the other account got
    * it since this read: [[UserIdentityJdbc.relinkOwn]] and [[link]] without `relink` write only this account's.
    */
  def linkAccepted(userId: Long, profile: ExternalProfile)(implicit session: DBSession): Either[LinkError, Unit] =
    UserIdentityJdbc.findAny(profile.provider, profile.subject) match {
      case Some((identity, _)) if identity.userId != userId => Left(LinkError.LinkedToOther)
      case Some((_, true))                                  =>
        if (UserIdentityJdbc.relinkOwn(identityOf(profile, userId))) Right(()) else Left(LinkError.LinkedToOther)
      case _ =>
        // a tombstone now, none when read above: another account's
        link(userId, profile).left.map(e => if (e == LinkError.UnlinkedBefore) LinkError.LinkedToOther else e)
    }

  /** A Wikimedia identity's username, as MediaWiki writes it ([[User.normalizeWikiAccount]]). */
  def wikiName(profile: ExternalProfile): Option[String] =
    profile.username.filter(_ => profile.provider == OAuthProviders.Wikimedia)
      .flatMap(User.normalizeWikiAccount(_).toOption.flatten)

  /** Whether the account's wiki account is the Wikimedia identity's username, exactly after the
    * first letter, as MediaWiki tells "FooBar" from "Foobar" and "José" from "Jose".
    */
  def sameWikiAccount(user: User, profile: ExternalProfile): Boolean =
    wikiName(profile).exists(name =>
      user.wikiAccount.flatMap(User.normalizeWikiAccount(_).toOption.flatten).contains(name))

  /** A Wikimedia sign-in by the account's own wiki account proves it: `user`, its row locked by the caller. */
  def verifyWikiAccount(user: User, profile: ExternalProfile)(implicit session: DBSession): Unit =
    if (!user.wikiAccountVerified && sameWikiAccount(user, profile))
      user.wikiAccount.foreach(User.verifyWikiAccount(user.getId, _))

  /** Accounts with the provider-verified email, not deleted. */
  private def emailUsers(profile: ExternalProfile)(implicit session: DBSession): Seq[User] =
    profile.verifiedEmail.toSeq.flatMap(User.findByEmail(_)).filter(_.deletedAt.isEmpty)

  /** For a Wikimedia identity, the accounts whose wiki account is its username
    * ([[wikiAccountUsers]]).
    */
  private def accountUsers(profile: ExternalProfile)(implicit session: DBSession): Seq[User] =
    wikiName(profile).map(wikiAccountUsers(_)).getOrElse(Nil)

  /** Non-deleted accounts whose wiki account is the username, as organizers may have typed it
    * before S2 normalised names: with underscores, a "User:" prefix or a lower-case first letter.
    * The rest must match exactly ([[sameWikiAccount]]); the column's collation does not, so it
    * only narrows the rows down.
    */
  def wikiAccountUsers(username: String)(implicit session: DBSession): Seq[User] =
    normalized(username).fold(Seq.empty[User])(name =>
      accountsNamed(Seq(name)).filter(_.wikiAccount.flatMap(normalized).contains(name)))

  private def normalized(name: String): Option[String] = User.normalizeWikiAccount(name).toOption.flatten

  /** The rows [[wikiAccountUsers]] narrows down to for these normalized names: a name must still be compared. */
  private def accountsNamed(names: Seq[String])(implicit session: DBSession): Seq[User] = {
    val u = User.u
    User.findAllBy(
      sqls"REPLACE(TRIM(${u.wikiAccount}), '_', ' ') IN (${names ++ names.map("User:" + _)})".and(User.isNotDeleted))
  }

  /** The identity as a sign-in last had it. */
  private def profileOf(identity: UserIdentity): ExternalProfile =
    ExternalProfile(identity.provider, identity.subject, username = identity.username)

  private def identityOf(profile: ExternalProfile, userId: Long): UserIdentity =
    UserIdentity(
      provider = profile.provider,
      subject = profile.subject,
      userId = userId,
      email = profile.email.map(LoginText.email).filter(_.nonEmpty),
      username = profile.username
    )
}
