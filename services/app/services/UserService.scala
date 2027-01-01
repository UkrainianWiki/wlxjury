package services

import controllers.Greeting
import db.scalikejdbc.AccountJoinJdbc
import db.scalikejdbc.{
  AccountChangeJdbc,
  AccountTokenJdbc,
  ContestJuryJdbc,
  PasswordUse,
  TxRunner,
  User,
  UserContestJdbc,
  UserIdentityJdbc
}
import play.api.data.validation.{Constraints, Valid}
import play.api.i18n.Messages
import play.api.{Configuration, Logger}
import scalikejdbc.DBSession
import services.oauth.OAuthSettings
import ua.org.wikimedia.wlx.jury.{ContestJury, LoginText}

import java.net.URI
import java.util.Locale
import javax.inject.Inject
import scala.collection.immutable.ListMap
import scala.concurrent.{ExecutionContext, Future, blocking}
import scala.util.Try
import scala.util.control.NonFatal

class UserService @Inject() (val sendMail: SendMail,
    configuration: Configuration,
    passwords: PasswordUse,
    tx: TxRunner,
    links: AccountLinks) {

  import UserService._

  private val accountLogger = Logger("security.account")

  /** Whether the installation sends mail (`wlxjury.auth.mail`, [[SendMail]]). Off, a mail asked for is treated as one
    * not asked for, whatever a form says; what is nothing without its mail (sending an invitation again, a password
    * link by mail, one's own new address) is refused before anything is written.
    */
  def mailOn: Boolean = !sendMail.switchedOff

  /** The setup token (P20, `wlxjury.setup.token`), if one of at least 32 characters is set. */
  def setupToken: Option[String] =
    configuration.getOptional[String]("wlxjury.setup.token").map(_.trim).filter(_.length >= 32)

  /** Adds the person in the edit form to its contest; see [[addToContest]]. A form naming a
    * contest that does not exist is refused ([[UserService.ContestNotFound]]), never added to the
    * creator's current contest instead.
    */
  def createNewUser(user: User, formUser: User, sendInvitation: Boolean = false)(
      implicit messages: Messages, linkHost: LinkHost = LinkHost.None): UserService.Added = {
    val contest: Option[ContestJury] = formUser.currentContest.map { id =>
      ContestJuryJdbc.findById(id).getOrElse(throw new ContestNotFound)
    }
    addToContest(user, formUser, contest, sendInvitation)
  }

  def createUser(
      creator: User,
      formUser: User,
      contestOpt: Option[ContestJury],
      sendInvitation: Boolean = false)(implicit messages: Messages, linkHost: LinkHost = LinkHost.None): User =
    addToContest(creator, formUser, contestOpt, sendInvitation).user

  /** Adds the person to the contest (`contestOpt`, else the creator's). One account per person,
    * in as many contests as needed:
    *
    *  - nobody has the email (without an email: the wiki account): a new account, a member,
    *    without a password; for an access role and an email, an invitation sets it
    *    ([[NewAccount]]), mailed only if `sendInvitation` (the add form's "Send an invitation
    *    email", unticked by default: the admin may share a link instead);
    *  - an account has it and is a member already: nothing changes ([[AlreadyMember]]);
    *  - an account has it that may take the role ([[User.mayTakeAccessRole]], or a role without
    *    access): it joins, its password stays, and gets the contest's greeting if it sends one
    *    and `sendInvitation` (not for a role without access, nor "No role") ([[JoinedContest]]);
    *    for an access role, an account with an email but no password it may use ([[PasswordUse.usable]], the
    *    contest joined counted) and no Google or Wikimedia identity joins too, and an invitation only lets its
    *    owner in (`JoinedContest`'s `invitation`); with an identity it needs none, and gets the greeting;
    *  - an unverified account with a password has the email: its owner gets an invitation (not
    *    mailed unless `sendInvitation`: it waits on the users page, to be sent or shared), and
    *    the account joins once they accept it, with a new password (O2: whoever registered an
    *    email without owning it gets nothing) ([[Invited]]);
    *  - an account has the wiki account (no email given), unverified, for an access role: not
    *    added yet ([[WikiAccountUnverified]], with every account the admin may confirm, `matches`):
    *    the add row asks the admin to pick and confirm the account they mean
    *    ([[addConfirmedWikiAccount]], accounts plan A-3), a placeholder (no password, no email)
    *    included; an import only counts it.
    *
    * Throws [[UserService.RoleNotAssignable]] (an `IllegalArgumentException`), changing
    * nothing, if `formUser`'s roles are not each a contest role ([[User.ContestRoles]]; root
    * is none); [[UserService.InvalidWikiAccount]] for a wiki account MediaWiki would refuse.
    * It never changes root: a new account is never root ([[createAccount]]), an existing one's
    * root is left as it is (the edit form's save refuses the Root field for a new user).
    * Each membership given, account created and invitation is in the account change log
    * ([[AccountChangeLog]]).
    */
  def addToContest(
      creator: User,
      formUser: User,
      contestOpt: Option[ContestJury],
      sendInvitation: Boolean =
        false)(implicit messages: Messages, linkHost: LinkHost = LinkHost.None): UserService.Added = {
    if (!User.mayAssignRoles(creator, formUser.roles)) throw new RoleNotAssignable
    val wikiAccount = formUser.wikiAccount.fold[Option[String]](None) { name =>
      User.normalizeWikiAccount(name).fold(_ => throw new InvalidWikiAccount, identity)
    }
    val person = formUser.copy(wikiAccount = wikiAccount)
    // resolved once: the membership, the invitations, the greeting and a new account all name it
    // (root's add without a contest field goes to root's current contest, R225-2); read with the
    // account the form names
    val (contest, matched, member) = tx.read { implicit s =>
      val contest = contestOpt.orElse(creator.contestId.flatMap(ContestJuryJdbc.findById))
      val matched = matchAccount(person)
      // the matched account's membership of the contest
      val member = for ((account, _) <- matched; cId <- contest.flatMap(_.id).orElse(creator.contestId);
        m <- User.findInContest(account.getId, cId)) yield m
      (contest, matched, member)
    }
    val contestId = contest.flatMap(_.id).orElse(creator.contestId)
    val role = person.contestRole.getOrElse(User.JURY_ROLE)

    def create(): Added = {
      // root may give no contest role; anyone else's new user gets one
      val roles = if (creator.hasRole(User.ROOT_ROLE)) person.roles else Set(role)
      createAccount(creator, person.copy(contestId = contestId, roles = roles), contest, sendInvitation)
    }
    matched match {
      case Some((account, byEmail)) =>
        // an account retired between the match and its row lock (A-4) is none: a new account
        // (the retirement cleared its address, so the email no longer matches it)
        addExisting(creator, account, member, byEmail, contest, contestId, role, sendInvitation) match {
          // nothing added yet (A-3): the accounts the admin may pick from and confirm
          case Some(WikiAccountUnverified(a, _)) =>
            // a read of its own: after addExisting's transaction, which found the match unverified
            WikiAccountUnverified(a,
              tx.read(implicit s => person.wikiAccount.fold(Seq.empty[User])(wikiMatches(creator, _))))
          case Some(other) => other
          case None        => create()
        }

      case None => create()
    }
  }

  /** Adds the account picked by id from the users page's search (accounts plan A-1) to the
    * contest with the role: [[addToContest]]'s cases for an account matched by its email (the
    * actor picked this account, as when they type its address): it joins if it may take the role
    * ([[User.mayTakeAccessRole]]), otherwise the role waits for an invitation to its address
    * ([[Invited]]; [[Mail.NotPossible]] where this creator may send none), mailed only if
    * `sendInvitation`, from the tool's own sender ([[systemSender]]), never the admin's address.
    * The account change log records the role or the invitation with the comment
    * [[UserService.SearchComment]] (`comment`: [[UserService.WikiConfirmedComment]] for an add
    * confirmed by wiki account, [[addConfirmedWikiAccount]]); either makes the owner's notice.
    *
    * Never silent, and never a mail nobody chose (the maintainer, 2026-11-16: "please do not send
    * emails without approval"): an add that gives a membership or an invitation is a notice in
    * the app for the account's owner ([[AccountNotices]], read from the change log row), and a
    * mail to them from [[systemSender]] only if `tellOwner` (the add form's "Tell its owner by
    * email", unticked by default); none without an email ([[SearchNotice.NoEmail]]). Neither for
    * the role "No role", which gives its owner nothing to open or do ([[SearchNotice.NoRole]]).
    * Logged on `security.account` (`account_added_notice accountId= byAccountId= contestId=
    * outcome=sent|failed|not_sent|no_email|no_role inApp=true|false`).
    *
    * `fromSource`: the add is "Add people from another of your contests" ([[AddFromContest]]) from
    * that contest: a member of it with an access role joins directly, email verified or not, if
    * [[addExisting]] finds the rule's conditions true under the account's row lock
    * ([[memberOfSource]]); otherwise the email rule above decides.
    *
    * Throws [[UserService.AccountNotFound]], changing nothing, for an id no account has, a
    * deleted account, or a root account when `creator` isn't root (only root finds root, L1):
    * looked up once before the row lock, checked again under it;
    * [[UserService.RoleNotAssignable]] for a role that is not a contest role.
    */
  def addAccountToContest(creator: User, accountId: Long, contest: ContestJury, role: String,
      sendInvitation: Boolean = false, tellOwner: Boolean = false, comment: String = SearchComment,
      keepLiveInvitation: Boolean = false, fromSource: Option[Long] = None)(
      implicit
      messages: Messages,
      linkHost: LinkHost = LinkHost.None): SearchAdded = {
    if (!User.mayAssignRoles(creator, Set(role))) throw new RoleNotAssignable
    val creatorRoot = creator.isRoot || creator.hasRole(User.ROOT_ROLE)
    // a protected account (root, a series admin: contest series plan §3.3) is root's only
    def gone(a: User)(implicit session: DBSession) =
      a.deletedAt.nonEmpty || (!creatorRoot && User.isProtectedTarget(a))
    val cId = contest.getId
    // the account and its membership of the contest in one read; checked again under its row lock
    val (account, member) = tx.read { implicit s =>
      val account = User.findById(accountId).filterNot(gone).getOrElse(throw new AccountNotFound)
      (account, User.findInContest(account.getId, cId))
    }
    val added = addExisting(creator, account, member, byEmail = true, Some(contest), contest.id, role, sendInvitation,
      comment = Some(comment), mailFrom = Some(systemSender), goneIf = Some((a, s) => gone(a)(s)),
      keepLiveInvitation = keepLiveInvitation,
      fromSource = fromSource)
      .getOrElse(throw new AccountNotFound)
    // what the add gave, as the owner's mail says it: a membership (one that waits for a way to
    // sign in, or not), or an invitation that waits to give the role; nothing where none may be sent
    val gave = added match {
      case JoinedContest(_, Mail.NotNeeded)   => Some(AccountNotices.outcomeKey(role, invited = false))
      case JoinedContest(_, Mail.Retired)     => None
      case JoinedContest(_, Mail.NotPossible) => Some(AccountNotices.NeedsPasswordFromRootKey)
      case JoinedContest(_, _)                => Some(AccountNotices.NeedsPasswordKey)
      case Invited(_, Mail.NotPossible)       => None
      case Invited(_, Mail.Retired)           => None
      case Invited(_, _)                      => Some(AccountNotices.outcomeKey(role, invited = true))
      case _                                  => None
    }
    val notice = gave.fold[SearchNotice](SearchNotice.NotNeeded) { outcomeKey =>
      // "No role": nothing for its owner to open or do, so no notice in the app (AccountNotices
      // leaves the row out) and no mail
      val outcome =
        if (role == User.NO_ROLE) SearchNotice.NoRole
        else if (!tellOwner || !mailOn) SearchNotice.NotSent
        else addedNotice(creator, account, contest, role, outcomeKey)
      accountLogger.info(s"account_added_notice accountId=${account.getId} byAccountId=${creator.getId} " +
        s"contestId=$cId outcome=${outcome.key} inApp=${role != User.NO_ROLE}")
      outcome
    }
    SearchAdded(added, notice)
  }

  /** The accounts an add by the wiki account `name` (normalised) may confirm (accounts plan A-3,
    * decision A2: any account, wherever it is): every non-deleted account with that wiki account,
    * by id; a root account only for root (L1, as the search).
    */
  def wikiMatches(creator: User, name: String)(implicit session: DBSession): Seq[User] = {
    val creatorRoot = creator.isRoot || creator.hasRole(User.ROOT_ROLE)
    User.findByAccount(name).filter(a => a.deletedAt.isEmpty && (creatorRoot || !User.isProtectedTarget(a)))
  }

  /** The add row's add by a wiki account that names accounts whose wiki account is unverified
    * ([[WikiAccountUnverified]]), once the admin picked one of them and confirmed it is the person
    * they mean (accounts plan A-3, decision A2, superseding S2's refusal for this path): the
    * account must still be one of [[wikiMatches]] for the wiki account typed, else
    * [[UserService.AccountNotFound]], nothing written. Then [[addAccountToContest]], the email
    * path's rule (it joins if it may take the role, a placeholder included; otherwise the role
    * waits for an invitation), recorded with the comment [[WikiConfirmedComment]], which makes the
    * owner's notice in the app. Logged at INFO on `security.account` by ids only
    * (`add_confirmed_unverified_wiki accountId= byAccountId= contestId= role= matches= placeholder=
    * outcome= verified=`: what the add did, [[confirmedOutcome]], and whether the account's wiki
    * account was verified when it was picked).
    * Throws [[UserService.InvalidWikiAccount]] for a wiki account MediaWiki would refuse,
    * [[UserService.RoleNotAssignable]] for a role that is not a contest role.
    */
  def addConfirmedWikiAccount(creator: User, accountId: Long, wikiAccount: String, contest: ContestJury,
      role: String, sendInvitation: Boolean = false, tellOwner: Boolean = false)(
      implicit
      messages: Messages,
      linkHost: LinkHost = LinkHost.None): WikiConfirmed = {
    if (!User.mayAssignRoles(creator, Set(role))) throw new RoleNotAssignable
    val name = User.normalizeWikiAccount(wikiAccount).fold(_ => throw new InvalidWikiAccount, identity)
      .getOrElse(throw new AccountNotFound)
    // the matches and whether the account is a placeholder in one read, before the add's transactions
    val (matches, account, placeholder) = tx.read { implicit s =>
      val matches = wikiMatches(creator, name)
      val account = matches.find(_.id.contains(accountId)).getOrElse(throw new AccountNotFound)
      (matches, account, isPlaceholder(account))
    }
    val added = addAccountToContest(creator, accountId, contest, role, sendInvitation, tellOwner,
      comment = WikiConfirmedComment)
    // a read of its own: the membership after the add's transactions, for the log line
    val member = tx.read(implicit s => UserContestJdbc.find(accountId, contest.getId)).nonEmpty
    accountLogger.info(s"add_confirmed_unverified_wiki accountId=$accountId byAccountId=${creator.getId} " +
      s"contestId=${contest.getId} role=$role matches=${matches.size} placeholder=$placeholder " +
      s"outcome=${confirmedOutcome(added.added, member)} " +
      s"verified=${account.wikiAccountVerified}")
    WikiConfirmed(added, account, placeholder)
  }

  /** The mail telling an added account's owner (the add form's "Tell its owner by email"): from
    * [[systemSender]], to its address; none without one. `outcomeKey`: the message key of what
    * the add gave ([[AccountNotices.outcomeKey]], [[AccountNotices.NeedsPasswordKey]]).
    */
  private def addedNotice(creator: User, account: User, contest: ContestJury, role: String, outcomeKey: String)(
      implicit
      messages: Messages,
      linkHost: LinkHost): SearchNotice =
    if (account.emailLo.isEmpty) SearchNotice.NoEmail
    else {
      val subject = messages("account.added.notice.subject", contest.name)
      val body = messages("account.added.notice.body", contest.fullName, messages("role." + role),
        messages(outcomeKey), AccountNotices.byText(creator.fullname),
        linkUrl(links.signIn))
      try {
        sendMail.sendMail(systemSender, account, subject, body)
        SearchNotice.Sent
      } catch {
        case NonFatal(e) =>
          accountLogger.warn(s"account_added_notice_failed accountId=${account.getId} contestId=${contest.getId} " +
            s"error=${e.getClass.getName}")
          SearchNotice.Failed
      }
    }

  /** [[addToContest]]'s cases once the account is found: `byEmail`, it was matched by its email
    * (or picked by id, [[addAccountToContest]]), else by its wiki account. `comment`: the account
    * change log's, for the role or the invitation; `mailFrom`: the sender of a mail it sends, if
    * not `creator`; `goneIf`: an account that it holds for gone under its row lock (deleted, say)
    * is refused ([[UserService.AccountNotFound]]), nothing written. None, nothing written: the
    * account was deleted (retired, A-4) before its row lock; the caller treats it as no account.
    * `fromSource` (only [[addAccountToContest]]'s, picked by id): the source contest of an add from
    * another contest; an access role then needs no proven email if [[memberOfSource]] holds under
    * the row lock (the maintainer's decision of 2026-12-10, secure-coding §14).
    */
  private def addExisting(
      creator: User,
      account: User,
      member: Option[User],
      byEmail: Boolean,
      contest: Option[ContestJury],
      contestId: Option[Long],
      role: String,
      sendInvitation: Boolean,
      comment: Option[String] = None,
      mailFrom: Option[User] = None,
      goneIf: Option[(User, DBSession) => Boolean] = None,
      keepLiveInvitation: Boolean = false,
      fromSource: Option[Long] = None)(implicit messages: Messages, linkHost: LinkHost): Option[Added] = {
    val access = User.ACCESS_ROLES.contains(role)
    val sends = sendInvitation && mailOn
    contestId.fold[Option[Added]](Some(AlreadyMember(account))) { cId =>
      // matched by email: whoever can sign in owns the address (or nobody can); matched by
      // wiki account only: only a verified wiki account says who holds it (H1), whatever
      // the account's email or password: a legacy self-set name, or an admin's typo
      def mayJoin(a: User) = !access || (if (byEmail) a.mayTakeAccessRole else a.wikiAccountVerified)
      member match {
        case Some(member) => Some(AlreadyMember(member))
        case None         =>
          // the providers its owner may sign in with on the add's host: a linked identity of
          // another (not configured, or not for this host) signs nobody in
          val offered = offeredProviders
          // decided and joined under the account's row lock, read again inside: a shared
          // link's acceptance, which takes the same lock before checking the account's
          // contests, either committed (this reads its password and unverified email) or
          // waits for this membership and then refuses its link (ShareLinkService). The lock
          // order is the acceptance's: the account's row, then its memberships and links
          val joinedTx = try Right(tx.localTx { implicit session =>
              // an account picked by id and deleted meanwhile is none (checked here, not in
              // lockRow's SQL, which other callers share); so is any account deleted (retired,
              // A-4) meanwhile: None, nothing written
              val row =
                User.lockRow(account.getId).filterNot(l => l.deletedAt.nonEmpty || goneIf.exists(_(l, session)))
              if (goneIf.nonEmpty && row.isEmpty) throw new AccountNotFound
              // an account an account join holds (J-2, kept or retiring) joins no contest meanwhile:
              // read under its row lock, which the join's start takes too
              if (row.nonEmpty && AccountJoinJdbc.joining(Seq(account.getId)).nonEmpty)
                throw new InJoinRefused
              // a series admin of the contest's series is made a Juror there by root only (contest
              // series plan §3.3, the role writes): read under the account's row lock
              if (row.nonEmpty && role == User.JURY_ROLE && !creator.hasRole(User.ROOT_ROLE) &&
                  User.seriesProtected(account.getId, cId)) throw new RoleNotAssignable
              // an add from another contest: a member of the source with an access role, picked by the
              // actor who administers both, joins whatever its email (read here, under the row lock)
              val vouched = byEmail && access && row.nonEmpty &&
                fromSource.exists(src => memberOfSource(creator, account.getId, src, cId))
              if (row.isEmpty) None
              else Some(row.filter(a => vouched || mayJoin(a)).map { locked =>
                val added = UserContestJdbc.createMembership(locked.getId, cId, role)
                if (added) AccountChangeLog.record(creator, locked.getId, Some(cId), AccountChangeJdbc.Role,
                  newValue = Some(role), comment = comment)
                // an add from another contest: a live invitation into the contest (another add's, made
                // after AddFromContest's check) would set its own role on acceptance; the role is this one
                if (added && fromSource.nonEmpty) AccountTokenJdbc.revokePendingRoles(locked.getId, cId)
                if (added && vouched && !locked.mayTakeAccessRole)
                  accountLogger.info(s"account_joined_unverified via=add_from_contest accountId=${locked.getId} " +
                    s"byAccountId=${creator.getId} contestId=$cId sourceContestId=${fromSource.getOrElse(0L)} role=$role")
                // a password it may use, asked once the membership is written: the contest joined counts
                val password = passwords.usable(locked)
                // without one: whether it signs in with Google or Wikimedia (a linked
                // identity of a provider offered on the add's host, read under the row lock that an
                // unlinking acceptance takes too)
                val provider = added && !password &&
                  UserIdentityJdbc.findByUser(locked.getId).exists(i => offered.contains(i.provider))
                (added, locked, password, provider)
              })
            })
          catch { case _: InJoinRefused => Left(()) }
          joinedTx.fold[Option[Added]](_ => Some(InJoin(account)),
            joined =>
              joined.map {
                case Some((added, locked, usable, provider)) =>
                  // the member and whether this creator may invite it in one read, after the join's
                  // transaction has committed
                  val (member, refused) = tx.read { implicit s =>
                    val member = User.findInContest(account.getId, cId).getOrElse(account)
                    (member, invitationRefused(creator, member))
                  }
                  // no password, a retired legacy one (P8) or one switched off, and no Google or Wikimedia
                  // sign-in: only an invitation lets its owner in
                  val needsInvitation = added && access && byEmail && !usable && !provider &&
                    !locked.isRoot && locked.emailLo.nonEmpty
                  if (needsInvitation)
                    // it joined: the role is given now; the invitation only lets it in (none mailed
                    // unless asked: the member's row offers to send it, or a link to share)
                    JoinedContest(member,
                      if (refused) Mail.NotPossible
                      else if (sends)
                        retiredMeanwhile(
                          Mail.of(invite(creator, member, contest, None, comment = comment, from = mailFrom)))
                      else Mail.NotAsked)
                  else {
                    // a password to use as before, or a Google or Wikimedia sign-in (no password needed)
                    val password = if (provider) "password.provider" else "password.existing"
                    for (c <- contest if sends && added && c.greeting.use && mayBeGreeted(role))
                      sendMail(creator, member, c, messages(password), from = mailFrom)
                    if (added) JoinedContest(member) else AlreadyMember(member)
                  }
                case None if byEmail && account.emailLo.isEmpty =>
                  // picked by id, an account with a password and no address: no invitation can reach it
                  NoEmailToInvite(account)
                // read after the join's transaction has committed
                case None if byEmail && tx.read(implicit s => invitationRefused(creator, account)) =>
                  // an address an admin set, of an account this creator may not hand a password to
                  Invited(account, Mail.NotPossible)
                case None if byEmail =>
                  // the role waits for an invitation: kept unsent if no mail was asked for; with
                  // keepLiveInvitation, a live one into the contest found under the row lock stays as
                  // it is (another add of the same person got there first)
                  try Invited(account,
                      retiredMeanwhile {
                        val sent =
                          invite(creator, account, contest, Some(role), mail = sends, comment = comment,
                            from = mailFrom, keepLiveInvitation = keepLiveInvitation)
                        if (sends) Mail.of(sent) else Mail.NotAsked
                      })
                  catch { case _: LiveInvitationKept => AlreadyInvited(account) }
                case None =>
                  accountLogger.info(
                    s"add_refused reason=wiki_account_unverified accountId=${account.getId} byAccountId=${creator.getId} contestId=$cId")
                  WikiAccountUnverified(account)
              })
      }
    }
  }

  /** The sign-in providers offered on the add's host (the request's, else `wlxjury.host`'s):
    * [[services.oauth.OAuthSettings.providersFor]].
    */
  private def offeredProviders(implicit linkHost: LinkHost): Set[String] =
    linkHost.host.orElse(authority(configuration.get[String]("wlxjury.host")))
      .fold(Set.empty[String])(h => oauthSettings.providersFor(h).toSet)

  private def authority(url: => String): Option[String] =
    Try(new URI(url).getAuthority).toOption.flatMap(Option(_))

  /** [[UserService.linkWording]] of a link of the account now: the providers are those of the host the link
    * points at ([[linkUrl]]), where its page is opened.
    */
  def linkWordingOf(account: User)(implicit session: DBSession, linkHost: LinkHost): LinkWording =
    linkWording(account, passwords, authority(linkUrl("/")).fold(Seq.empty[String])(oauthSettings.providersFor),
      oauthSettings.configured)

  private lazy val oauthSettings = new OAuthSettings(configuration)

  /** `invited`, or [[Mail.Retired]] if [[invite]] found the account retired (A-4) under its row
    * lock, after the join's transaction committed: nothing was created, and the page says so
    * rather than a 404 or a 500.
    */
  private def retiredMeanwhile(invited: => Mail): Mail =
    try invited
    catch { case _: AccountNotFound => Mail.Retired }

  /** Whether an add from the contest `sourceId` into `contestId` by `creator` lets the account
    * `accountId` take an access role without a proven email (the maintainer's decision of
    * 2026-12-10, secure-coding §14): `creator` administers both contests (root, or an active Admin
    * membership or a live series grant of each, [[AccountSearch.administered]], read again here),
    * neither retired, and the account is a member of the source with an access role (jury,
    * organizer, admin: a role given by the email rule, an accepted invitation, or such an add; a
    * role without access joins by email unproven, so it vouches for nothing). The memberships and
    * contests are read in the caller's transaction, under the account's row lock (the actor's
    * series grants by [[AccountSearch.administered]]'s own connection); the caller has refused a deleted,
    * protected (root's only) or joining account already.
    */
  private def memberOfSource(creator: User, accountId: Long, sourceId: Long, contestId: Long)(implicit
      session: DBSession): Boolean =
    sourceId != contestId &&
      // the actor as stored now (root, retired), with their memberships now
      User.findById(creator.getId).filter(_.deletedAt.isEmpty).exists { stored =>
        val actor = stored.copy(userContests = UserContestJdbc.findByUser(creator.getId))
        AccountSearch.administered(actor).forall(ids => ids.contains(sourceId) && ids.contains(contestId))
      } &&
      Seq(sourceId, contestId).forall(id => ContestJuryJdbc.findById(id).exists(!_.retired)) &&
      UserContestJdbc.find(accountId, sourceId).exists(m => m.active && m.roles.exists(User.ACCESS_ROLES.contains))

  /** Creates the account, without a password, with a membership in [[User.contestId]] if
    * set; for an access role and an email, an invitation sets the password: mailed if
    * `sendInvitation`, else none (the member's row offers to send one, or a link to share).
    * Fails on an email that already has an account. Never a root account, whoever creates it:
    * root is given on Edit user once its owner has proven the email (L2).
    */
  def createAccount(
      creator: User,
      formUser: User,
      contestOpt: Option[ContestJury],
      sendInvitation: Boolean = false)(implicit messages: Messages, linkHost: LinkHost = LinkHost.None): NewAccount = {
    val allowed = formUser.copy(roles = formUser.roles - User.ROOT_ROLE, isRoot = false)
    // no password: nobody signs in until the invitation is accepted (a password an organizer
    // chose, or one in a mail, would let someone else than the email's owner in)
    // a random, non-zero auth version: a session from before S2 (version 0, no account id) that
    // names this address or wiki account never resolves to the new account (H2)
    val createdUser = tx.localTx { implicit session =>
      // no colour set: only its owner chooses one (their profile, POST /style), never the form that creates it
      val created = User.create(allowed.copy(password = None, emailVerifiedAt = None,
        authVersion = User.newAuthVersion(), style = None))
      AccountChangeLog.record(creator, created.getId, created.contestId, AccountChangeJdbc.AccountCreated,
        newValue = Some(created.emailLo).filter(_.nonEmpty).orElse(created.wikiAccount))
      for (contestId <- created.contestId; role <- created.contestRole)
        AccountChangeLog.record(creator, created.getId, Some(contestId), AccountChangeJdbc.Role, newValue = Some(role))
      created
    }
    val needsInvitation: Boolean = createdUser.emailLo.nonEmpty &&
      createdUser.contestRole.exists(User.ACCESS_ROLES.contains)
    val mail =
      if (!needsInvitation) Mail.NotNeeded
      else if (sendInvitation && mailOn) retiredMeanwhile(Mail.of(invite(creator, createdUser, contestOpt, None)))
      else Mail.NotAsked
    NewAccount(createdUser, mail)
  }

  /** Whether a new member with the role gets the contest's greeting: not the board, auditors,
    * staff or "No role", who have nothing to open ([[User.INACTIVE_ROLES]]).
    */
  private def mayBeGreeted(role: String): Boolean = !User.INACTIVE_ROLES.contains(role)

  /** The account a new user's email (or, without an email, wiki account) already has. */
  def existingAccount(formUser: User)(implicit session: DBSession): Option[User] =
    matchAccount(formUser).map(_._1)

  /** The account the email names (true), or, without an email, an account the wiki account
    * names (false).
    */
  private def matchAccount(formUser: User)(implicit session: DBSession): Option[(User, Boolean)] = {
    val email = LoginText.email(formUser.email)
    // a deleted (retired, A-4) row is none: the retirement clears its address, so none is found
    // anyway; kept for a row deleted otherwise (addExisting checks it again under the row lock)
    if (email.nonEmpty) User.findByEmail(email).find(_.deletedAt.isEmpty).map(_ -> true)
    else
      formUser.wikiAccount.map(LoginText.clean).filter(_.nonEmpty)
        .flatMap(User.findByAccount(_).filter(_.deletedAt.isEmpty).headOption)
        .map(_ -> false)
  }

  /** Mails the account an invitation into the contest (if any), giving `role` once accepted
    * (None: the account is a member already); a newer invitation into the contest revokes the
    * older ones. Never to a root account, nor without an email. Whether the mail went out.
    * `mail` false: the invitation is kept unsent (`account_token.unsent`, V96), only for its
    * role to wait until the admin sends it or shares a link; its token is never shown. Logged in
    * the account change log, in the invitation's transaction, and whether it was mailed once the
    * mail is out: the mail is the last step that can fail the call, so an add or an import line
    * shown as failed sent none. Throws [[UserService.AccountNotFound]], nothing written, if the
    * account is deleted (retired) when its row is locked.
    */
  def invite(creator: User, account: User, contestOpt: Option[ContestJury], role: Option[String],
      mail: Boolean = true, comment: Option[String] = None, from: Option[User] = None,
      keepLiveInvitation: Boolean = false)(
      implicit
      messages: Messages,
      linkHost: LinkHost = LinkHost.None
  ): Boolean = {
    require(!account.isRoot, "a root account is never invited")
    require(account.emailLo.nonEmpty, "an invitation needs an email")
    require(mailOn || !mail, "an invitation is mailed only while mail is on")
    val contestId = contestOpt.flatMap(_.id)
    // the invitation and its log entry together (#294): the entry is never missing; mailed or
    // not is set once the mail is out (until then NULL, shown as "not known").
    // Locks: the account's users row first, then its links, the order of a link's acceptance
    // (ShareLinkService) and of addToContest's join: in one transaction, the links' rows first
    // (revokeUnused) and the row after (the inserts' foreign keys) could deadlock with an
    // acceptance. No caller holds that row in another open transaction while it calls this
    // (addToContest's join commits first), or this would wait on it until
    // innodb_lock_wait_timeout; keep it so.
    val (tokenId, token, changeId, wording) = tx.localTx { implicit session =>
      // a deleted (retired, A-4) account is never invited: retired after the caller read it (an
      // add's join committed first, then this), refused with nothing written
      val locked = User.lockRow(account.getId).filter(_.deletedAt.isEmpty).getOrElse(throw new AccountNotFound)
      // callers check it first and say so; a missed one fails rather than hand the account over
      // (read in this transaction, on the row as locked: no read of its own)
      require(!invitationRefused(creator, locked), "an invitation this creator may not send")
      // keepLiveInvitation (an add from another contest, AddFromContest): a live invitation into
      // the contest, made after the caller's check, stays as it is; nothing written, no mail
      if (keepLiveInvitation && AccountTokenJdbc.liveInvitationsOf(Seq(account.getId)).getOrElse(account.getId, Nil)
          .exists(t => t.contestId == contestId)) throw new LiveInvitationKept
      AccountTokenJdbc.revokeUnused(account.getId, Seq(AccountTokenJdbc.Invitation), contestId)
      val (tokenId, token) = AccountTokenService.create(account.getId, AccountTokenJdbc.Invitation, account.emailLo,
        contestId, role, creator.id, unsent = !mail, logCreated = false)
      val changeId = AccountChangeLog.record(creator, account.getId, contestId, AccountChangeJdbc.Invitation,
        newValue = role, mailSent = if (mail) None else Some(false), comment = comment)
      // once the invitation is there: it counts for the account's password as its link's page will find it
      (tokenId, token, changeId, Option.when(mail)(linkWordingOf(account)))
    }
    // logged once it is committed: a rolled back link is never in the log
    AccountTokenService.logCreated(tokenId, account.getId, AccountTokenJdbc.Invitation, contestId, role, creator.id,
      unsent = !mail)
    val sent = wording.exists { wording =>
      val link = linkUrl(links.invitation(token))
      val (subject, body) = invitationText(creator, account, contestOpt, link, wording)
      mailLink(from.getOrElse(creator), account, subject, body, AccountTokenJdbc.Invitation, tokenId)
    }
    // once the mail is out (a working link) the invitation stands: a flag that can't be written
    // doesn't fail the add or an import line (shown as failed, it would be imported again: a
    // second mail); the entry stays, without it, and the server log says so
    if (mail) changeId.foreach { id =>
      try recordMailSent(id, sent)
      catch {
        case NonFatal(e) =>
          accountLogger.error(
            s"account_change_mail_flag_not_recorded changeId=$id field=${AccountChangeJdbc.Invitation} " +
              s"accountId=${account.getId} byAccountId=${creator.getId} tokenId=$tokenId mailSent=$sent " +
              s"error=${e.getClass.getName}" + LogSafe.causesField(e),
            LogSafe.withoutMessages(e))
      }
    }
    sent
  }

  /** Sets whether the change log entry's mail went out (a separate step: tests make it fail). */
  protected def recordMailSent(changeId: Long, sent: Boolean): Unit =
    tx.autoCommit(implicit s => AccountChangeJdbc.setMailSent(changeId, sent))

  /** Whether `creator` may not send `account` an invitation (reviews of 2026-11-12): accepting one
    * sets the password, so an account that could sign in (a password, or a Google or Wikimedia
    * identity, linked or unlinked since) whose address a non-root admin set
    * (`users.email_set_by_admin_at`, [[User.emailSetByAdmin]]) gets one only from who may hand it
    * a set-password link anyway ([[ShareLinkService.handOverRefusal]]: root; an admin, for a
    * juror or organizer whose every tie is in their contests). Otherwise an admin could change a
    * co-admin's address to their own and invite it. An address its owner gave or proved, or root
    * set, is the owner's: the invitation reaches them. An invitee who never signed in is not
    * concerned: nobody's account is taken.
    */
  def invitationRefused(creator: User, account: User)(implicit session: DBSession): Boolean =
    !(creator.isRoot || creator.hasRole(User.ROOT_ROLE)) && (
      // a protected account (a series admin: contest series plan §3.3) is invited by root only
      User.isProtectedTarget(account) ||
        User.emailSetByAdmin(account.getId) &&
        (account.password.nonEmpty || UserIdentityJdbc.everLinked(account.getId)) &&
        ShareLinkService.handOverRefusal(creator, account).nonEmpty)

  /** Sends the member (or a pending invitee) of the contest a new invitation: the role of a
    * pending one carried over. Whether the mail went out.
    */
  def reinvite(creator: User, account: User, contest: ContestJury)(implicit messages: Messages,
      linkHost: LinkHost = LinkHost.None): Boolean = {
    val pendingRole = contest.id.flatMap { cId =>
      tx.read(implicit s => AccountTokenJdbc.findByUser(account.getId))
        .find(t => t.live && t.purpose == AccountTokenJdbc.Invitation && t.contestId.contains(cId) && t.role.isDefined)
        .flatMap(_.role)
    }
    invite(creator, account, Some(contest), pendingRole)
  }

  /** Root's "reset password" (P7): mails the account a link that sets a new password; the old
    * one works until the link is used, and nobody but the email's owner sees the new one.
    * Whether the mail went out; refused, nothing written or sent, for an account that may use no password
    * ([[ShareLinkService.PasswordsOff]]).
    */
  def sendPasswordLink(root: User, account: User)(implicit messages: Messages, linkHost: LinkHost = LinkHost.None)
      : Either[ShareLinkService.Refusal, Boolean] = {
    require(account.emailLo.nonEmpty, "a password link needs an email")
    require(mailOn, "a password link is mailed only while mail is on")
    val made = tx.localTx { implicit s =>
      // the account's row, then its links' (secure-coding §14's order)
      User.lockRow(account.getId)
      Option.when(passwords.allowed(account.getId)) {
        AccountTokenJdbc.revokeUnused(account.getId, Seq(AccountTokenJdbc.PasswordReset))
        AccountTokenService.create(account.getId, AccountTokenJdbc.PasswordReset, account.emailLo, createdBy = root.id,
          logCreated = false)
      }
    }
    made.fold[Either[ShareLinkService.Refusal, Boolean]] {
      accountLogger.info(s"password_link_refused reason=${ShareLinkService.PasswordsOff.reason} " +
        s"accountId=${account.getId} byAccountId=${root.getId}")
      Left(ShareLinkService.PasswordsOff)
    } { case (tokenId, token) =>
      AccountTokenService.logCreated(tokenId, account.getId, AccountTokenJdbc.PasswordReset, None, None, root.id)
      val link = linkUrl(links.invitation(token))
      val days = AccountTokenService.PasswordResetValidSeconds / 86400
      val sent = mailLink(root, account, messages("password.link.subject"), messages("password.link.body", link, days),
        AccountTokenJdbc.PasswordReset, tokenId)
      tx.autoCommit(implicit s =>
        AccountChangeLog.record(root, account.getId, None, AccountChangeJdbc.PasswordLink, mailSent = Some(sent)))
      Right(sent)
    }
  }

  /** Mails the account's verified address a short, single-use link that proves its holder is the
    * one choosing it in the OAuth account chooser ([[controllers.OAuthChooserController]]) for the
    * Wikimedia account `wikimediaName`; `path` makes the link's path of its token. False, sending
    * nothing, while mail is off, without a verified address, within a minute of the previous one, or after
    * [[ChooseLinksPerDay]] in a day: checked and created under the account's row lock (F5), the account
    * still as `account` was read, its address verified ([[User.lockUnchanged]]).
    */
  def sendChooseLink(account: User, wikimediaName: String, path: String => String)(implicit messages: Messages,
      linkHost: LinkHost = LinkHost.None): Boolean =
    if (!mailOn || !account.emailVerified || account.emailLo.isEmpty) false
    else {
      val created = tx.localTx { implicit session =>
        if (User.lockUnchanged(account).isEmpty ||
            AccountTokenJdbc.createdSince(account.getId, AccountTokenJdbc.OAuthChoose, 60) ||
            AccountTokenJdbc.countSince(account.getId, AccountTokenJdbc.OAuthChoose, 86400) >= ChooseLinksPerDay) None
        else {
          AccountTokenJdbc.revokeUnused(account.getId, Seq(AccountTokenJdbc.OAuthChoose))
          Some(AccountTokenService.create(account.getId, AccountTokenJdbc.OAuthChoose, account.emailLo,
            createdBy = account.id))
        }
      }
      created.fold(false) { case (tokenId, token) =>
        val minutes = AccountTokenService.OAuthChooseValidSeconds / 60
        mailLink(systemSender, account, messages("oauth.choose.mail.subject"),
          messages("oauth.choose.mail.body", linkUrl(path(token)), minutes, wikimediaName), AccountTokenJdbc.OAuthChoose,
          tokenId)
      }
    }

  /** Mails `newEmail` a link that makes it the email of `owner`'s own account once followed. If another
    * account has that address, nothing is sent; the caller answers the same either way (N7). `owner`, as read
    * with the session and the current password checked: false, no link made, if the account changed hands
    * since ([[User.lockUnchanged]]).
    */
  def requestEmailChange(owner: User, newEmail: String)(implicit messages: Messages,
      linkHost: LinkHost = LinkHost.None): Boolean = {
    require(mailOn, "a new address is confirmed only while mail is on")
    val email = LoginText.email(newEmail)
    val requested = s"email_change_requested accountId=${owner.getId} byAccountId=${owner.getId}"
    // None: the account changed hands; Some(None): throttled
    val made = tx.localTx { implicit session =>
      // the account's row, then its links' (secure-coding §14's order)
      User.lockUnchanged(owner).map { _ =>
        // one live link at a time, and a new one at most every EmailChangeInterval (L5)
        if (AccountTokenJdbc.createdSince(owner.getId, AccountTokenJdbc.EmailChange, EmailChangeIntervalSeconds)) None
        else {
          // the same work whether the address is free or not; the mail goes out after the answer
          // (N7: neither the answer nor its timing tells whether another account has the address).
          // A link to a taken address is created but never sent, and could not be confirmed.
          val taken = User.countByEmail(owner.getId, email) > 0
          AccountTokenJdbc.revokeUnused(owner.getId, Seq(AccountTokenJdbc.EmailChange))
          val (tokenId, token) = AccountTokenService.create(owner.getId, AccountTokenJdbc.EmailChange, email,
            createdBy = owner.id, logCreated = false)
          Some((tokenId, token, taken))
        }
      }
    }
    made match {
      case None                                => () // the caller logs the save's refusal
      case Some(None)                          => accountLogger.info(s"$requested throttled=true")
      case Some(Some((tokenId, token, taken))) =>
        AccountTokenService.logCreated(tokenId, owner.getId, AccountTokenJdbc.EmailChange, None, None, owner.id)
        val link = linkUrl(links.emailConfirm(token))
        val hours = AccountTokenService.EmailChangeValidSeconds / 3600
        val subject = messages("email.change.subject")
        // what it is about (the maintainer, 2026-11-12): the account, the site, asked from its profile
        val body = messages("email.change.body", link, hours, siteName)
        accountLogger.info(s"$requested tokenId=$tokenId")
        mailInBackground {
          if (!taken) mailLink(owner, owner.copy(email = email), subject, body, AccountTokenJdbc.EmailChange, tokenId)
        }
    }
    made.nonEmpty
  }

  /** Tells the account's former address that its email was changed (user decision): no link,
    * the new address masked, and whom to contact. Sent after the request's answer.
    */
  def notifyEmailChanged(account: User, oldEmail: String)(implicit messages: Messages): Unit =
    if (mailOn && LoginText.clean(oldEmail).nonEmpty && LoginText.email(oldEmail) != account.emailLo) {
      val subject = messages("email.changed.subject")
      val body = messages("email.changed.body", UserService.maskEmail(account.emailLo))
      mailInBackground {
        // from the tool's own sender: the account's From would carry the new address
        try sendMail.sendMail(systemSender, account.copy(email = LoginText.email(oldEmail)), subject, body)
        catch {
          case NonFatal(e) =>
            accountLogger.warn(
              s"account_mail_failed purpose=email_changed accountId=${account.getId} error=${e.getClass.getName}")
        }
      }
    }

  /** Tells the account's former, verified address that `actor`, an admin or root, changed it
    * (the maintainer's decision of 2026-11-12): the new address masked, who changed it, and to
    * contact them if it is wrong; no link. Sent after the request's answer.
    */
  def notifyEmailChangedByAdmin(account: User, oldEmail: String, actor: User)(implicit messages: Messages): Unit =
    if (mailOn && LoginText.clean(oldEmail).nonEmpty && LoginText.email(oldEmail) != account.emailLo) {
      val subject = messages("email.changed.subject")
      val newAddress = if (account.emailLo.isEmpty) messages("email.none") else UserService.maskEmail(account.emailLo)
      val body = messages("email.changed.by.admin.body", newAddress, actor.fullname, siteName)
      mailInBackground {
        try sendMail.sendMail(systemSender, account.copy(email = LoginText.email(oldEmail)), subject, body)
        catch {
          case NonFatal(e) =>
            accountLogger.warn(s"account_mail_failed purpose=email_changed_by_admin accountId=${account.getId} " +
              s"error=${e.getClass.getName}")
        }
      }
    }

  /** An admin's or root's change of another account's email (the maintainer's decision of
    * 2026-11-12), directly, without a confirmation link, in the caller's transaction (the
    * account's row locked first, decided inside): the new address (blank: none) is unverified,
    * the password stays (the person signs in with the new address and the same password),
    * every session ends (auth_version + 1, [[User.setEmail]]), the account's unused set-password
    * and email-change links go (they were bound to the old address), and its Google and Wikimedia
    * identities are unlinked (they may have been linked by the old address), as an invitee's
    * fixed address did before. Logged in the account change log, with whether the former address
    * gets a notice (only a verified one, while mail is on: [[notifyEmailChangedByAdmin]], sent by the
    * caller after the commit). Refused, a message key, writing nothing, if another account has the address.
    */
  def changeEmailByAdmin(actor: User, accountId: Long, newEmail: String, contestId: Option[Long],
      comment: Option[String], expectedOld: Option[String] = None)(
      implicit session: DBSession): Either[String, EmailChanged] = {
    val email = LoginText.email(newEmail)
    User.lockRow(accountId) match {
      case None => Left("error.user.not.found")
      // changed by someone else since the form was checked: not overwritten
      case Some(account) if expectedOld.exists(_ != account.emailLo)            => Left("user.email.changed.meanwhile")
      case Some(_) if email.nonEmpty && User.countByEmail(accountId, email) > 0 => Left("error.email.already.exist")
      case Some(account)                                                        =>
        val old = account.emailLo
        val notifyFormer = mailOn && old.nonEmpty && old != email && account.emailVerified
        val unlinked =
          if (old == email) 0
          else {
            // marked as set by an admin unless root set it (V96, [[invitationRefused]])
            User.setEmail(accountId, email, verified = false,
              byAdmin = !(actor.isRoot || actor.hasRole(User.ROOT_ROLE)))
            AccountTokenJdbc.revokeUnused(accountId, AccountTokenJdbc.SetsPassword :+ AccountTokenJdbc.EmailChange)
            AccountChangeLog.record(actor, accountId, contestId, AccountChangeJdbc.Email, Some(old), Some(email),
              mailSent = Some(notifyFormer), comment = comment)
            UserIdentityJdbc.deleteByUser(accountId, None)
          }
        Right(EmailChanged(old, old != email, notifyFormer, unlinked))
    }
  }

  /** The site's name in mails: the host of `wlxjury.host`. */
  def siteName: String = {
    val configured = configuration.get[String]("wlxjury.host")
    Try(new URI(configured).getHost).toOption.flatMap(Option(_)).getOrElse(configured)
  }

  /** The tool's own sender, for mail no person sends (the old address's notice):
    * `wlxjury.mail.from`, else the SMTP user if it is an address, else `no-reply@` the host of
    * `wlxjury.host`.
    */
  def systemSender: User = {
    def address(v: String) = Some(v.trim).filter(a =>
      Constraints.emailAddress()(a) ==
        Valid)
    val email = configuration.getOptional[String]("wlxjury.mail.from").flatMap(address)
      .orElse(configuration.getOptional[String]("play.mailer.user").flatMap(address))
      .getOrElse {
        val host = Try(new URI(configuration.get[String]("wlxjury.host")).getHost).toOption
          .flatMap(Option(_)).getOrElse("localhost")
        s"no-reply@$host"
      }
    User(fullname = "Jury tool", email = email)
  }

  /** Runs `send` after the request's answer (the mail server's time not in it). */
  protected def mailInBackground(send: => Unit): Unit =
    Future(blocking(send))(ExecutionContext.global)

  /** The invitation's subject and text: the contest's greeting, if it uses one, with a fixed
    * text in place of `{{Password}}` and the link in a paragraph of the app's own after it; else
    * a standard text. Each as `wording` says the link is used.
    */
  private def invitationText(creator: User, recipient: User, contestOpt: Option[ContestJury], link: String,
      wording: LinkWording)(implicit messages: Messages): (String, String) = {
    val days = AccountTokenService.InvitationValidSeconds / 86400
    contestOpt match {
      // the tool's own greeting names a login and a password: not for an account that may use none, which gets the
      // standard text; an admin's own text is sent as written
      case Some(contest) if contest.greeting.use && (wording.password || hasOwnGreeting(contest)) =>
        // the link only in the app's own paragraph, never inside the admin's text (M2):
        // {{Password}} there says where the password comes from
        val template = getGreeting(contest).text.getOrElse("")
        val filled = fillGreeting(template, contest, creator,
          recipient.copy(password = Some(wording.text("invitation.password.placeholder"))))
        (messages("welcome.subject", contest.name), filled + "\n\n" + wording.text("invitation.link", link, days))
      case Some(contest) =>
        (messages("invitation.subject", contest.name),
          wording.text("invitation.body", contest.name, creator.fullname, link, days))
      case None =>
        (messages("invitation.subject.tool"), wording.text("invitation.body.tool", link, days, creator.fullname))
    }
  }

  /** Whether the contest's greeting is a text of its own, not the tool's, which the greeting page fills in and its
    * Save then stores as the browser sends it: with CRLF line ends.
    */
  private def hasOwnGreeting(contest: ContestJury): Boolean = {
    def plain(text: String) = text.replace("\r\n", "\n").replace('\r', '\n').trim
    contest.greeting.text.exists(plain(_) != plain(configuration.get[String]("wlxjury.greeting")))
  }

  /** The full URL of an invitation's or a password link's page for `token` ([[linkUrl]]), as a
    * mail has it: a shared link's ([[ShareLinkService]]), shown once to its creator.
    */
  def invitationUrl(token: String)(implicit linkHost: LinkHost): String =
    linkUrl(links.invitation(token))

  /** The link's full URL (user decision): on the host the request came to, so that a juror of
    * jury.wlm.org.ua gets a link there, but only if that host is one of the configured
    * `wlxjury.allowedHosts`, named exactly (no suffix pattern, no port): a forged `Host` header
    * never chooses where a password link points. Otherwise, and without a request (a background
    * job), the configured `wlxjury.host`. The scheme is always `wlxjury.host`'s.
    */
  private[services] def linkUrl(path: String)(implicit linkHost: LinkHost): String = {
    val configured = configuration.get[String]("wlxjury.host").stripSuffix("/")
    val scheme = Try(new URI(configured).getScheme).toOption.flatMap(Option(_)).getOrElse("https")
    val named = configuration.getOptional[String](AllowedHostNames.Key)
      .flatMap(v => Try(AllowedHostNames.parse(v)).toOption).getOrElse(Nil)
      .filter(h => !h.startsWith(".") && !h.contains(":")).map(_.toLowerCase(Locale.ROOT))
    linkHost.host.map(_.toLowerCase(Locale.ROOT)).filter(named.contains)
      .fold(configured)(host => s"$scheme://$host") + path
  }

  /** Sends the mail with a link; a failure is logged (ids and the error's class only) and
    * answered with false: the link can be sent again.
    */
  private def mailLink(from: User, to: User, subject: String, body: String, purpose: String, tokenId: Long): Boolean =
    try {
      sendMail.sendMail(from, to, subject, body)
      true
    } catch {
      case NonFatal(e) =>
        accountLogger.warn(
          s"account_mail_failed purpose=$purpose tokenId=$tokenId accountId=${to.getId} error=${e.getClass.getName}")
        false
    }

  def sendMail(creator: User,
      recipient: User,
      contest: ContestJury,
      password: String,
      from: Option[User] = None)(implicit messages: Messages): Unit = {
    val greeting = getGreeting(contest)
    val subject = messages("welcome.subject", contest.name)
    val message = fillGreeting(greeting.text.get,
      contest,
      creator,
      recipient.copy(password = Some(password)))
    sendMail.sendMail(from.getOrElse(creator), recipient, subject, message)
  }

  def getGreeting(contest: ContestJury): Greeting = {
    val defaultGreeting = configuration.get[String]("wlxjury.greeting")

    contest.greeting.text
      .fold(contest.greeting.copy(text = Some(defaultGreeting)))(_ =>
        contest.greeting)
  }

  def fillGreeting(template: String,
      contest: ContestJury,
      sender: User,
      user: User): String = {
    variables(contest, sender, user).foldLeft(template) {
      case (s, (k, v)) =>
        s.replace(k, v)
    }
  }

  def variables(contest: ContestJury,
      sender: User,
      recipient: User): Map[String, String] = {
    val host = configuration.get[String]("wlxjury.host")

    ListMap(
      "{{ContestType}}" -> contest.name,
      "{{ContestYear}}" -> contest.year.toString,
      "{{ContestCountry}}" -> contest.country,
      "{{ContestCountry}}" -> contest.country,
      "{{JuryToolLink}}" -> host,
      "{{AdminName}}" -> sender.fullname,
      "{{RecipientName}}" -> recipient.fullname,
      "{{Login}}" -> recipient.email,
      "{{Password}}" -> recipient.password.getOrElse("")
    )
  }

}

/** The host a request came to, for the links mailed while serving it ([[UserService.linkUrl]]);
  * [[LinkHost.None]] without a request.
  */
final case class LinkHost(host: Option[String])

object LinkHost {
  val None: LinkHost = LinkHost(_root_.scala.None)
}

object UserService {

  /** How the texts about a link say it is used ([[linkWording]]): the person sets a password, signs in with one of
    * `providers`, or either. Each text has a message key for each, the providers' names its last argument.
    */
  final case class LinkWording(password: Boolean, providers: Seq[String]) {

    /** The message key of `base` in this wording. */
    def key(base: String): String =
      if (!password) s"$base.provider" else if (providers.nonEmpty) s"$base.or.provider" else base

    def text(base: String, args: Any*)(implicit messages: Messages): String =
      messages(key(base), args :+ providerNames(providers): _*)
  }

  /** The wording for a link of the account on a host that offers `providers`: a password only where the account
    * may use one now. Where it may not and the host offers none, those offered on some host (`configured`) are named:
    * the text asks for no password that would be refused, and names no provider that can't be used. With none on any
    * host a password is the only way to sign in there can be: the text says so, for once it is switched on.
    */
  def linkWording(account: User, passwords: PasswordUse, providers: Seq[String], configured: Seq[String])(implicit
      session: DBSession): LinkWording =
    if (passwords.allowed(account.getId)) LinkWording(password = true, providers)
    else {
      val offered = if (providers.nonEmpty) providers else configured
      LinkWording(password = offered.isEmpty, offered)
    }

  /** "Google or Wikimedia": the providers' names in a text, by name. */
  def providerNames(providers: Seq[String])(implicit messages: Messages): String =
    providers.sorted.map(p => messages(s"oauth.provider.$p"))
      .reduceOption((a, b) => messages("oauth.provider.or", a, b)).getOrElse("")

  /** What [[UserService.addToContest]] did. */
  sealed trait Added { def user: User }

  /** What became of an invitation an add needed. */
  sealed abstract class Mail
  object Mail {

    /** None was needed: a role without access, root, or no email. */
    case object NotNeeded extends Mail

    /** One was needed, but no mail was asked for ("Send an invitation email" unticked), or mail is off. */
    case object NotAsked extends Mail
    case object Sent extends Mail

    /** The mail failed: it can be sent again. */
    case object Failed extends Mail

    /** None may be sent by this creator ([[UserService.invitationRefused]]): nothing created. */
    case object NotPossible extends Mail

    /** The account was retired (A-4) between the add's decision and the invitation: none created. */
    case object Retired extends Mail
    def of(sent: Boolean): Mail = if (sent) Sent else Failed
  }

  /** A new account, a member; `invitation`: whether its invitation was needed and went out. */
  case class NewAccount(user: User, invitation: Mail = Mail.NotNeeded) extends Added

  /** Joined the contest with the role. `invitation`: [[Mail.NotNeeded]] where its owner signs in
    * as before (a password, Google or Wikimedia, or no email to sign in with); otherwise the
    * account has no password it may use, and the invitation only lets its owner in (mailed,
    * failed, not asked for, or not possible from this creator): the role is given already.
    */
  case class JoinedContest(user: User, invitation: Mail = Mail.NotNeeded) extends Added
  case class AlreadyMember(user: User) extends Added

  /** An unverified account with a password had the email: invited, the role given once its owner
    * accepts (`invitation`: mailed, failed, not asked for, or not possible from this creator).
    */
  case class Invited(user: User, invitation: Mail) extends Added

  /** An admin's or root's change of another account's email ([[UserService.changeEmailByAdmin]]):
    * its former address, whether it changed, whether the former address gets a notice, and how
    * many identities were unlinked.
    */
  final case class EmailChanged(oldEmail: String, changed: Boolean, notifyFormer: Boolean, unlinked: Int)

  /** An add from the users page's search ([[UserService.addAccountToContest]]): what became of the
    * account, and of the mail to its owner.
    */
  final case class SearchAdded(added: Added, notice: SearchNotice)

  /** The mail to an added account's owner ([[UserService.addAccountToContest]]); the notice in the
    * app is there whenever the add gave something, but for the role "No role" ([[NoRole]]).
    */
  sealed abstract class SearchNotice(val key: String)
  object SearchNotice {

    /** Nothing given: no notice. */
    case object NotNeeded extends SearchNotice("not_needed")

    /** "Tell its owner by email" unticked, or mail is off: the notice in the app only. */
    case object NotSent extends SearchNotice("not_sent")
    case object Sent extends SearchNotice("sent")
    case object Failed extends SearchNotice("failed")

    /** Ticked, but the account has no email. */
    case object NoEmail extends SearchNotice("no_email")

    /** The role "No role": nothing for its owner to open or do, so no notice in the app and no
      * mail, ticked or not.
      */
    case object NoRole extends SearchNotice("no_role")
  }

  /** Not added: the account picked by id ([[UserService.addAccountToContest]]) may not take the
    * role directly and has no email for an invitation.
    */
  case class NoEmailToInvite(user: User) extends Added

  /** Not added (yet): the wiki account given names an account whose wiki account is unverified,
    * for an access role. `matches`: the accounts the admin may pick from and confirm
    * ([[UserService.wikiMatches]], accounts plan A-3); none (a root account's, for an admin): add
    * the person by email.
    */
  case class WikiAccountUnverified(user: User, matches: Seq[User] = Nil) extends Added

  /** An add by an unverified wiki account the admin confirmed ([[UserService.addConfirmedWikiAccount]]):
    * what the add did, the account as it was picked, and whether it was a placeholder.
    */
  final case class WikiConfirmed(result: SearchAdded, account: User, placeholder: Boolean)

  /** What a confirmed add did, for its log line: `added` (the add gave a membership, `member`, read
    * after it: an account with an email but no usable password joins and its invitation only sets
    * the password, whatever became of that invitation), `invited` (the role waits for an
    * invitation), `already_member`, `in_join` (a join holds the account), `no_email` (no address
    * for the invitation it needs), `not_possible` (no invitation this admin may send), `retired`
    * (retired before its invitation, or after joining and before the one that sets its password),
    * `already_invited` (a live invitation kept, nothing written).
    */
  def confirmedOutcome(added: Added, member: Boolean): String = added match {
    case _: AlreadyMember  => "already_member"
    case _: InJoin         => "in_join"
    case _: AlreadyInvited => "already_invited"
    // joined, then retired before the invitation that sets its password (A-4)
    case JoinedContest(_, Mail.Retired) => "retired"
    case _ if member                    => "added"
    case _: JoinedContest               => "added"
    case Invited(_, Mail.NotPossible)   => "not_possible"
    case Invited(_, Mail.Retired)       => "retired"
    case _: Invited                     => "invited"
    case _: NoEmailToInvite             => "no_email"
    case _: NewAccount                  => "new_account"
    case _: WikiAccountUnverified       => "unverified"
  }

  /** A placeholder (accounts plan A-3): an account nobody has ever held ([[User.unclaimed]]: no
    * password, no email, no Google or Wikimedia identity now or before, its wiki account never
    * verified), not root. Nobody can sign in to it until root (or an admin who may) shares a link,
    * or Wikimedia sign-in is on.
    */
  def isPlaceholder(account: User)(implicit session: DBSession): Boolean =
    !account.isRoot && User.unclaimed(account)

  /** An account an account join holds (J-2): no membership or invitation meanwhile. */
  case class InJoin(user: User) extends Added

  /** Not added: the account already had a live invitation into the contest, found under its row
    * lock ([[UserService.invite]]'s `keepLiveInvitation`); it stays as it was, nothing mailed.
    */
  case class AlreadyInvited(user: User) extends Added

  /** Thrown inside an invitation's transaction that keeps a live one: rolled back, nothing written. */
  private[services] final class LiveInvitationKept extends RuntimeException(null, null, false, false)

  /** Thrown inside an add's transaction for an account a join holds: rolled back, nothing written. */
  private[services] final class InJoinRefused extends RuntimeException(null, null, false, false)

  /** A role [[UserService.addToContest]] refuses ([[User.mayAssignRoles]]); the edit form's
    * save maps it, and only it, to a 400.
    */
  class RoleNotAssignable extends IllegalArgumentException("not a contest role")

  /** The form names a contest that does not exist ([[UserService.createNewUser]]). */
  class ContestNotFound extends IllegalArgumentException("no such contest")

  /** A wiki account name MediaWiki would refuse ([[User.normalizeWikiAccount]]). */
  class InvalidWikiAccount extends IllegalArgumentException("not a valid wiki account")

  /** An account id that no account has, or a deleted account's ([[UserService.addAccountToContest]]):
    * the 404 of a missing resource.
    */
  class AccountNotFound extends NoSuchElementException("no such account")

  /** The account change log's comment on a role or an invitation given from the users page's
    * search ([[UserService.addAccountToContest]], accounts plan A-1).
    */
  val SearchComment = "from search"

  /** The account change log's comment on a role or an invitation given by an add by wiki account
    * the admin confirmed ([[UserService.addConfirmedWikiAccount]], accounts plan A-3). Like
    * [[SearchComment]], it makes the owner's notice ([[AccountNotices]]).
    */
  val WikiConfirmedComment = "wiki account unverified, confirmed by the admin"

  /** The comments only the tool writes, each of which makes a notice for the owner. */
  val NoticeComments: Seq[String] = Seq(SearchComment, WikiConfirmedComment)

  /** The account change log's comment on a role or an invitation given by "Add people from another
    * of your contests" ([[AddFromContest]]): the contest the person was picked from. Like
    * [[SearchComment]], it makes the owner's notice ([[AccountNotices]], by
    * [[FromContestCommentPattern]]).
    */
  def fromContestComment(sourceContestId: Long): String = s"from contest #$sourceContestId"

  /** [[fromContestComment]]'s rows, as a MariaDB regular expression matched case-sensitively: to
    * the very end (`\z`; `$` would also match before a final newline).
    */
  val FromContestCommentPattern = "^from contest #[0-9]+\\z"

  private val FromContestStored = """from contest #(\d{1,18})""".r

  /** The source contest's id of a [[fromContestComment]], exactly as the tool writes it. */
  def fromContestId(comment: String): Option[Long] = comment match {
    case FromContestStored(id) => id.toLongOption
    case _                     => None
  }

  private val FromContestTyped = """(?i)from contest #\d+""".r

  /** Whether a comment typed in the edit form would read as one of [[NoticeComments]] or a
    * [[fromContestComment]], which only the tool writes: the column compares case- and
    * trailing-space-insensitively, so any case and spacing.
    */
  def isReservedComment(comment: String): Boolean = {
    val typed = comment.trim.replaceAll("\\s+", " ")
    NoticeComments.exists(typed.equalsIgnoreCase) || FromContestTyped.matches(typed)
  }

  /** An address with all but its first character before the `@` hidden: `a***@example.org`. */
  def maskEmail(email: String): String = email.indexOf('@') match {
    case at if at > 0 => email.take(1) + "***" + email.substring(at)
    case _            => "***"
  }

  /** The most account chooser links an account gets in a day (F5). */
  val ChooseLinksPerDay = 5

  /** The shortest time between two email-change links of an account. */
  val EmailChangeIntervalSeconds: Long = 60
}
