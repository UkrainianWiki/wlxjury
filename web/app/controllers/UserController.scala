package controllers

import db.scalikejdbc.{
  AccountChangeJdbc,
  AccountToken,
  AccountTokenJdbc,
  ApiTokenJdbc,
  ContestJuryJdbc,
  PasswordUse,
  SeriesAdminJdbc,
  TxRunner,
  User,
  UserContestJdbc,
  UserIdentityJdbc
}
import db.scalikejdbc.{AccountJoinJdbc, ApiTokenScope}
import modules.BlockingExecutionContext
import org.scalawiki.dto.cmd.query.Query
import org.scalawiki.dto.cmd.query.list._
import org.scalawiki.dto.cmd.{Action => MwAction}
import org.scalawiki.dto.{User => MwUser}
import play.api.Configuration
import play.api.Logger
import play.api.data.Form
import play.api.data.Forms._
import play.api.data.validation.{Constraint, Constraints, Valid}
import play.api.i18n.{I18nSupport, Lang, Messages}
import play.api.libs.json.Json
import play.api.mvc.RequestHeader
import play.api.mvc.{Action, AnyContent, ControllerComponents, EssentialAction, Request, Result}
import scalikejdbc.DBSession
import services.oauth.{IdentityLinker, OAuthProviders, OAuthSettings}
import services.series.SeriesAdmins
import services.{
  AccountChangeLog,
  AccountNotices,
  AccountRetirement,
  AccountSearch,
  AccountTokenService,
  AddFromContest,
  ApiTokenService,
  LastAdminGuard,
  MembershipRemoval,
  Passwords,
  ShareLinkService,
  UserService,
  WikiTakenPanel
}
import services.{AccountEditing, CommonsLinks, LinkHost, LogSafe}
import spray.util.pimpFuture
import ua.org.wikimedia.wlx.jury._

import java.net.URI
import java.sql.SQLException
import javax.inject.Inject
import javax.mail.internet.InternetAddress
import scala.util.{Failure, Success, Try}

/** Controller for admin views
  */
class UserController @Inject() (cc: ControllerComponents,
    userService: UserService,
    blocking: BlockingExecutionContext,
    themeCookies: ThemeCookies = ThemeCookies.default,
    oauthSettings: OAuthSettings = OAuthSettings.disabled,
    commonsLinks: CommonsLinks = CommonsLinks.default,
    passwords: PasswordUse,
    tx: TxRunner,
    hasher: Passwords)
    extends SecuredController(cc)
    with I18nSupport {

  /** Whether the installation sends mail: what the pages offer, and what a refused step says instead. */
  private def mailOn: Boolean = userService.mailOn

  /** Links mailed while serving a request point at its host, if it is a configured one
    * ([[UserService.linkUrl]]).
    */
  private implicit def linkHostOf(implicit request: RequestHeader): LinkHost =
    LinkHosts.of(request)

  /** A refused role value: the editor's and the target's account ids, never the value. */
  private val rolesLogger = Logger("security.roles")

  /** @param contestIdParam optional contest Id. If not set, contest of the admin user is used
    * @return List of users in admin view
    */
  def users(contestIdParam: Option[Long] = None): EssentialAction =
    withAuth(accountAdminPermission(contestIdParam)) {
      user => implicit request =>
        // the page's reads in one session, then the wiki accounts' check on Commons and the render
        tx.read { implicit s =>
          for (contestId <- contestIdParam.orElse(user.currentContest);
            contest <- ContestJuryJdbc.findById(contestId)) yield {
            val users = User.findByContest(contestId).sorted
            val invitations = AccountTokenJdbc.latestInvitations(contestId, UserController.InvitationsShownDays)
            val members = users.flatMap(u => u.id.map(_ -> u)).toMap
            val accounts = members ++ invitations.map(_.userId).distinct.filterNot(members.contains)
              .flatMap(id => User.findById(id).map(id -> _))
            // a link to share only where this admin may create one (checked again on the POST), in a
            // few queries for the whole list
            // the members with a password they may use: one switched off needs an invitation, as none does
            val usable = passwords.usableAmong(members.values)
            val candidates =
              (members.values.filter(u => !u.isRoot && !(u.emailVerified && usable(u.getId))).map(_.getId) ++
                invitations.filter(_.live).map(_.userId)).toSeq.distinct.flatMap(accounts.get)
            val shareable = ShareLinkService.mayCreateFor(user, candidates, AccountTokenJdbc.Invitation,
              Some(contestId), oauthSettings.wikimediaConfigured, passwords)
            val passwordLinks = passwordLinksListed(user, contestId, members.keySet, accounts.keySet)
            // a new password link to share on a live one's row, where the edit page offers it
            val passwordShareable = ShareLinkService.mayCreateFor(user,
              passwordLinks.filter(_.live).map(_.userId).distinct.flatMap(accounts.get),
              AccountTokenJdbc.PasswordReset, Some(contestId), oauthSettings.wikimediaConfigured, passwords)
            // the series grants and their holders' names
            val grants = SeriesAdminJdbc.liveForContest(contestId)
            val names = SeriesAdmins.names(grants.map(_.userId))
            val seriesAdmins = grants.map(g => names.getOrElse(g.userId, s"#${g.userId}"))
            // only where the admin has another contest to add people from (root: any)
            val addFromSources = AddFromContest.hasSources(user, contestId)
            // said of them in place of a link to share
            val signInWithWikimedia =
              if (oauthSettings.wikimediaConfigured) IdentityLinker.signInWithWikimedia(users, passwords)
              else Set.empty[Long]
            val passwordOff = members.values.filter(u => u.hasUsablePassword && !usable(u.getId)).map(_.getId).toSet
            // without mail: who may need a link that this admin may not create, so their row says to ask root
            val askRoot =
              if (mailOn || AccountSearch.isRoot(user)) Set.empty[Long]
              else candidates.map(_.getId).toSet -- shareable -- signInWithWikimedia -- user.id
            (contest, users, (invitations ++ passwordLinks).sortBy(-_.id), accounts, shareable, passwordShareable,
              seriesAdmins, addFromSources, signInWithWikimedia, passwordOff, askRoot)
          }
        }.fold(Redirect(routes.LoginController.index)) { // TODO message
          case (contest, users, pending, accounts, shareable, passwordShareable, seriesAdmins, addFromSources,
                signInWithWikimedia, passwordOff, askRoot) =>
            Ok(
              views.html.users(user,
                wikiAccountInfo(users),
                editUserForm.copy(data = Map("roles" -> "jury")),
                Some(contest),
                pending = pending,
                accounts = accounts,
                shareable = shareable,
                passwordShareable = passwordShareable,
                signInWithWikimedia = signInWithWikimedia,
                passwordOff = passwordOff,
                askRoot = askRoot,
                mailOn = mailOn,
                commonsLinks = commonsLinks,
                seriesAdmins = seriesAdmins,
                addFromSources = addFromSources))
        }
    }

  /** The users page's "Find an existing account" (accounts plan A-1): root and the contest's
    * admins find every non-deleted account ([[services.AccountSearch]]). A script's POST with the
    * CSRF token (the `Csrf-Token` header), the text in its body (`q`), so that a searched name or
    * address never lands in an access log, a proxy's log or the browser's history. Signed out: a
    * JSON 401; anyone else, an organizer, a juror or an inactive member included, the JSON denial.
    */
  def searchAccounts(contestIdParam: Option[Long] = None): EssentialAction =
    withAuthJsonOn(blocking)(accountAdminPermission(contestIdParam)) { user => implicit request =>
      val noStore = CACHE_CONTROL -> "no-store"
      val text = request.body.asFormUrlEncoded.flatMap(_.get("q")).flatMap(_.headOption).getOrElse("")
      // the contest and the search in one read
      tx.read { implicit s =>
        contestIdParam.orElse(user.contestId).flatMap(ContestJuryJdbc.findById).flatMap(c => c.id.map(c -> _))
          .map { case (contest, contestId) => contest -> AccountSearch.search(user, contestId, text) }
      } match {
        case None => Secured.jsonError(NOT_FOUND, "contest_not_found", Some(user)).withHeaders(noStore)
        case Some((contest, searched)) =>
          import play.api.libs.json.Json
          def rolesText(roles: Set[String]) = roles.toSeq.sorted.map(r => Messages("role." + r)).mkString(", ")
          val body = searched match {
            case AccountSearch.Unsearchable =>
              Json.obj("results" -> Json.arr(), "more" -> false, "unsearchable" -> true)
            case AccountSearch.Results(found, more) =>
              Json.obj(
                "results" -> found.map { f =>
                  Json.obj(
                    "id" -> f.account.getId,
                    "name" -> f.name,
                    "email" -> f.email,
                    "emailFull" -> f.emailFull,
                    "wikiAccount" -> f.wikiAccount,
                    "wikiVerified" -> f.account.wikiAccountVerified,
                    "contests" -> f.contests.map { case (id, c, roles) =>
                      Json.obj("name" -> c.fold(id.toString)(_.fullName), "role" -> rolesText(roles))
                    },
                    "member" -> f.member.map(rolesText),
                    "editUrl" -> Option.when(f.editable)(routes.UserController.editUser(f.account.getId, contest.id).url)
                  )
                },
                "more" -> more,
                "unsearchable" -> false)
          }
          Ok(body).withHeaders(noStore)
      }
    }

  /** "Add to this contest" on a result of the users page's search (accounts plan A-1): the
    * account by its id, with the role and the "Send an invitation email" choice
    * ([[UserService.addAccountToContest]]: the email path's rule, under the account's row lock).
    * A form POST with the CSRF token; an id no account has, a deleted account's, or a root
    * account's for anyone but root, is a 404. Its owner gets a notice in the app; a mail only if
    * "Tell its owner by email" is ticked (unticked by default); the page says which.
    */
  def addExistingAccount(contestIdParam: Option[Long] = None): EssentialAction =
    withAuthOn(blocking)(accountAdminPermission(contestIdParam)) { user => implicit request =>
      contestIdParam.orElse(user.contestId).flatMap(ContestJuryJdbc.findById) match {
        case None          => NotFound(views.html.errorPage(Some(user), "error.title", "error.contest.not.found"))
        case Some(contest) =>
          UserController.addExistingForm.bindFromRequest().fold(
            _ => BadRequest(views.html.errorPage(Some(user), "error.title", "error.bad.request")),
            { case (accountId, role, sendInvitation, tellOwner, retireId) =>
              try {
                val result = userService.addAccountToContest(user, accountId, contest, role, sendInvitation, tellOwner)
                // what its owner learns: the notice in the app, and the mail only if ticked
                val notice = noticeText(result.notice)
                // the edited account retired (A-4), only with an add that gave the account instead
                // a membership or an invitation, never the account added itself
                val gave = result.notice != UserService.SearchNotice.NotNeeded ||
                  result.added.isInstanceOf[UserService.AlreadyMember]
                val retired = retireId.filter(_ != accountId).map { id =>
                  // its name only where the actor may see that it could be retired; else its id
                  def name(shown: Boolean) =
                    User.findById(id).filter(_ => shown).map(_.fullname).filter(_.trim.nonEmpty).getOrElse("#" + id)
                  if (!gave)
                    Messages("account.retire.not.done", name(false), Messages("account.retire.refused.not.added"))
                  else AccountRetirement.retire(user, id, contest.id, Some(accountId)) match {
                    case Right(_)      => Messages("account.retired", name(true))
                    case Left(refusal) =>
                      Messages("account.retire.not.done", name(refusal.offered), Messages(refusal.key))
                  }
                }
                Redirect(routes.UserController.users(contest.id))
                  .flashing("users-added" -> ((addedMessage(Seq(result.added)) +: notice.toSeq) ++ retired).mkString(" "))
              } catch {
                case _: UserService.AccountNotFound =>
                  NotFound(views.html.errorPage(Some(user), "error.title", "error.user.not.found"))
                case _: UserService.RoleNotAssignable =>
                  rolesLogger.warn(s"refused a role that is not assignable accountId=${user.getId} targetId=$accountId")
                  BadRequest(views.html.errorPage(Some(user), "error.title", "error.bad.request"))
              }
            }
          )
      }
    }

  /** What an added account's owner learns ([[UserService.addAccountToContest]]): the notice in the
    * app, and the mail only if ticked; None where the add gave nothing.
    */
  private def noticeText(notice: UserService.SearchNotice)(implicit messages: Messages): Option[String] =
    notice match {
      case UserService.SearchNotice.NotNeeded => None
      case UserService.SearchNotice.NotSent   => Some(messages("account.added.notice.in.app"))
      case UserService.SearchNotice.Sent      => Some(messages("account.added.notice.sent"))
      case UserService.SearchNotice.Failed    => Some(messages("account.added.notice.failed"))
      case UserService.SearchNotice.NoEmail   => Some(messages("account.added.notice.no.email"))
      case UserService.SearchNotice.NoRole    => Some(messages("account.added.notice.none.no.role"))
    }

  /** The page that asks the admin to pick and confirm the account an unverified wiki account names
    * (accounts plan A-3): the accounts by name only ([[services.AccountSearch.describe]]: an address
    * typed into a name masked outside the admin's contests; root accounts to root only), none
    * preselected (`picked`: the one picked on a POST shown again), with the add row's role, the
    * name the admin typed there (`typedName`), and both mails unticked at first ("Send an
    * invitation email" too: the add row's choice was made for a person, not for one of these
    * accounts). Logged at INFO on `security.account` by ids and counts only (`wiki_confirm_page
    * byAccountId= contestId= matches=`), from the add row and from a POST shown again.
    */
  private def wikiConfirmPage(status: Status, user: User, contest: ContestJury, wikiAccount: String,
      shown: Seq[AccountSearch.Found], role: String, typedName: Option[String], sendInvitation: Boolean = false,
      tellOwner: Boolean = false, picked: Option[Long] = None, missing: Boolean = false)(implicit
      request: Request[_]): Result = {
    Logger("security.account").info(
      s"wiki_confirm_page byAccountId=${user.getId} contestId=${contest.getId} " +
        s"matches=${shown.size}")
    status(views.html.wikiConfirm(user, contest, wikiAccount, shown, role,
      typedName.map(n => ColumnLength.cut(n.trim, User.FullnameMaxLength)).filter(_.nonEmpty),
      sendInvitation, tellOwner, picked, missing, mailOn))
  }

  /** The confirmation of an add by an unverified wiki account (accounts plan A-3, decision A2: any
    * account, wherever it is): a form POST with the CSRF token carrying the wiki account typed in
    * the add row, the account picked, its role, the name typed there (shown again only), the two
    * mail choices and "This is the person I mean". Without an account picked or that box ticked, nothing is added and the page is shown
    * again (400). The account must still be one the wiki account names, not deleted, not root for
    * anyone but root; otherwise a 404. Then [[UserService.addConfirmedWikiAccount]]: the search's
    * add by id (the email path's rule), logged on `security.account`. The page shows the account's
    * name and its address as the search shows it (masked outside the admin's contests, as read
    * before the add), what its owner learns, and, for a placeholder whose sign-in link this admin
    * may not create, that it signs in with a link from root.
    */
  def confirmWikiAccount(contestIdParam: Option[Long] = None): EssentialAction =
    withAuthOn(blocking)(accountAdminPermission(contestIdParam)) { user => implicit request =>
      def notFound = NotFound(views.html.errorPage(Some(user), "error.title", "error.user.not.found"))
      def badRequest = BadRequest(views.html.errorPage(Some(user), "error.title", "error.bad.request"))
      val form = UserController.wikiConfirmForm.bindFromRequest().value
      val wikiName = form.flatMap(c => User.normalizeWikiAccount(c.wikiAccount).toOption.flatten)
      // the contest and, for a form that binds, the accounts the wiki account names, as the page
      // shows them, in one read
      tx.read { implicit s =>
        contestIdParam.orElse(user.contestId).flatMap(ContestJuryJdbc.findById).map { contest =>
          contest -> wikiName.map { wiki =>
            val matches = userService.wikiMatches(user, wiki)
            (matches, AccountSearch.describe(user, contest.id, matches))
          }
        }
      } match {
        case None => NotFound(views.html.errorPage(Some(user), "error.title", "error.contest.not.found"))
        case Some((contest, read)) =>
          (form, wikiName, read) match {
            case (Some(c), Some(wiki), Some((matches, described))) =>
              val picked = c.accountId.flatMap(id => matches.find(_.id.contains(id)))
              if (matches.isEmpty || (c.accountId.nonEmpty && picked.isEmpty)) notFound
              else if (picked.isEmpty || !c.confirmed)
                // nothing added: the page again, with what is missing
                wikiConfirmPage(BadRequest, user, contest, wiki, described, c.role, c.typedName, c.sendInvitation,
                  c.tellOwner, c.accountId, missing = true)
              else try {
                // its address as the search shows it, read before the add
                val shown = described.find(_.account.id == picked.get.id)
                val done = userService.addConfirmedWikiAccount(user, picked.get.getId, wiki, contest, c.role,
                  c.sendInvitation, c.tellOwner)
                val who = Messages("wiki.confirm.done", wiki,
                  shown.map(_.name).filter(_.trim.nonEmpty).getOrElse(Messages("wiki.confirm.no.name")),
                  shown.flatMap(_.email).getOrElse(Messages("account.search.no.email")))
                // a placeholder: nobody signs in to it until someone shares a link (or Wikimedia
                // sign-in is on); said where this admin may not create that link
                val signIn = Option.when(done.placeholder && !oauthSettings.wikimediaConfigured &&
                  done.result.added.isInstanceOf[UserService.JoinedContest] &&
                  // a read of its own: after the add's transaction has committed
                  tx.read(implicit s =>
                    ShareLinkService.refusal(user, done.account, AccountTokenJdbc.Invitation, contest.id)).nonEmpty)(
                  Messages("wiki.confirm.placeholder.root"))
                Redirect(routes.UserController.users(contest.id)).flashing("users-added" ->
                  ((addedMessage(Seq(done.result.added)) +: who +: noticeText(done.result.notice).toSeq) ++
                    signIn).mkString(" "))
              } catch {
                case _: UserService.AccountNotFound    => notFound
                case _: UserService.InvalidWikiAccount => badRequest
                case _: UserService.RoleNotAssignable  =>
                  rolesLogger.warn(s"refused a role that is not assignable accountId=${user.getId} " +
                    s"targetId=${picked.get.getId}")
                  badRequest
              }
            case _ => badRequest
          }
      }
    }

  /** Root's list of every account, filtered by the Type, Country, Year and Role menus (the
    * maintainer's decision of 2026-11-19, [[UsersFilter]]): by default every account. The menus'
    * counts are computed from the accounts' memberships loaded here, in no further query.
    */
  def allUsers(contestType: Option[String] = None, year: Option[String] = None, country: Option[String] = None,
      role: Option[String] = None): EssentialAction =
    withAuth(rolePermission(Set(User.ROOT_ROLE))) { user => implicit request =>
      // retired accounts (A-4) are not listed: no memberships, no address, never signed in to
      val (users, contests) = tx.read(implicit s => (User.withMemberships(User.findAllLive()), ContestJuryJdbc.findAll()))
      val bar = UsersFilterBar(UsersFilter.of(contestType, year, country, role),
        f => f.addTo(routes.UserController.allUsers().url),
        users, contests, request2Messages(request).lang.locale)
      Ok(
        views.html.users(user,
          bar.shown,
          editUserForm.copy(data = Map("roles" -> "jury")),
          None,
          contests,
          mailOn = mailOn,
          usersBar = Some(bar)))
    }

  /** Checks if wiki accounts are valid and can be emailed via wiki acount
    *
    * @param users list of users to fetch wiki project account information
    * @return users with hasWikiEmail and accountValid flags set
    */
  def wikiAccountInfo(users: Seq[User]): Seq[User] = {
    val names = users.flatMap(_.wikiAccount)
    if (names.nonEmpty) {

      val accounts = Global.commons
        .run(
          MwAction(
            Query(
              ListParam(
                Users(
                  UsUsers(names),
                  UsProp(UsEmailable, UsGender)
                ))
            ))
        )
        .await
        .flatMap(_.lastRevisionUser)
        .collect {
          case u: MwUser if u.id.isDefined => u
        }

      users.map { u =>
        val account = accounts.find(a => a.login == u.wikiAccount)

        u.copy(
          hasWikiEmail = account.flatMap(_.emailable).getOrElse(false),
          accountValid = account.isDefined
        )
      }
    } else {
      users
    }
  }

  /** The user `currentUser` may edit, in the contest whose role the edit form shows:
    * themselves; for root, anyone (in `contestId` if a member of it, else in their latest
    * contest); for an admin, members of the admin's current contest.
    */
  def editableUser(currentUser: User, userId: Long, contestId: Option[Long] = None)(implicit
      session: DBSession): Option[User] =
    if (currentUser.id.contains(userId)) Some(currentUser)
    else if (currentUser.hasRole(User.ROOT_ROLE))
      contestId
        .flatMap(User.findInContest(userId, _))
        .orElse(User.findById(userId).map(Secured.inCurrentContest(_, None)))
    else if (currentUser.hasRole(User.ADMIN_ROLE))
      currentUser.contestId.flatMap(User.findInContest(userId, _))
    else None

  /** Whether `currentUser` may change `other`'s account (name, email, wiki account,
    * password), shared by all of other's contests: as root, as themselves, or as an
    * admin of each contest other is in or worked in ([[User.contestsWorkedIn]]).
    * Otherwise only other's role in the admin's contest can change: an admin of one
    * contest must not take over an account that is, say, an admin of another, nor an
    * account with a past elsewhere that they have just added to their contest by its
    * email.
    */
  def canEditAccount(currentUser: User, other: User)(implicit session: DBSession): Boolean =
    currentUser.hasRole(User.ROOT_ROLE) || currentUser.id == other.id || !User.isProtectedTarget(other) && {
      // the actor's real Admin rows, and the contests their live series grants reach (CA17)
      val adminOf = currentUser.userContests.filter(_.roles.contains(User.ADMIN_ROLE)).map(_.contestId).toSet ++
        SeriesAdminJdbc.seriesAccountContests(currentUser.getId)
      val contests = UserContestJdbc.findByUser(other.getId).map(_.contestId) ++
        User.contestsWorkedIn(other.getId)
      contests.forall(adminOf.contains)
    }

  /** Shows edit user form
    *
    * @param userId userId of the user to edit
    * @param contestId the contest whose role the form shows (root: if the account is in it, else its latest);
    *   none, the session's. An admin opens it as an admin of that contest, which becomes the session's
    *   ([[SecuredController.withAuth]]), never with another contest's role shown instead; one's own page opens in it too,
    *   else (not in that contest) in the session's
    * @return edit user form view
    */
  def editUser(userId: Long, contestId: Option[Long] = None, returnTo: Option[String] = None): EssentialAction =
    withAuth(Secured.AnyOf(rolePermission(Set(User.ROOT_ROLE, s"USER_ID_$userId")),
      accountAdminPermission(contestId))) {
      user => implicit request =>
        // returnTo: the page the profile was opened from (the navbar's link), read again by
        // ownProfile from the request
        if (user.id.contains(userId)) {
          // the permission lets one's own page in whatever the contest: the link's, if one is in it
          val actor = contestId.fold(user)(Secured.inContest(user, _))
          Secured.switchingContest(user, actor)(ownProfile(Ok, actor))
        } else tx.read { implicit s =>
          // the account and what its page shows, in one read
          editableUser(user, userId, contestId).map { editedUser =>
            val pageContest = editedUser.contestId.orElse(user.currentContest)
            val refusal = ShareLinkService.mayCreate(user, editedUser, AccountTokenJdbc.PasswordReset, pageContest,
              oauthSettings.wikimediaConfigured, passwords)
            // an account without an email signs in with Wikimedia where it is offered: said instead, if it does
            val wikimedia = editedUser.wikiAccount.filter(_ =>
              refusal.contains(ShareLinkService.SignsInWithWikimedia) &&
                IdentityLinker.signInWithWikimedia(Seq(editedUser), passwords).nonEmpty)
            (editedUser, pageContest, refusal, wikimedia, passwordLinksShown(user, userId),
              changesShown(user, userId, pageContest))
          }
        }.fold(Redirect(routes.LoginController.index)) {
          case (editedUser, pageContest, refusal, wikimedia, links, changes) =>
            // "Set password" where a link to share would be allowed: the same rule (updateUser)
            Ok(views.html.editUser(user, editUserForm.fill(editedUser), pageContest,
              passwordLinks = links, mayShareLink = refusal.isEmpty,
              signsInWithWikimedia = wikimedia, maySetPassword = refusal.isEmpty,
              passwordOff = refusal.contains(ShareLinkService.PasswordsOff), mailOn = mailOn,
              changes = changes,
              removeFrom = editedUser.contestId.filter(_ => editedUser.contestRole.nonEmpty)))
        }
    }

  /** The contest an edit page of another account acts in: the account's as the page shows it,
    * else the user's current one.
    */
  private def pageContestOf(user: User, editedUser: User): Option[Long] =
    editedUser.contestId.orElse(user.currentContest)

  /** Why `user` may not set `editedUser`'s password on its edit page, None if they may: exactly
    * where they may create a password link to share for it ([[ShareLinkService.mayCreate]]).
    * [[AccountTokenService.setPasswordByAdmin]] checks it again, the account's row locked.
    */
  private def setPasswordRefusal(user: User, editedUser: User)(implicit
      session: DBSession): Option[ShareLinkService.Refusal] =
    ShareLinkService.mayCreate(user, editedUser, AccountTokenJdbc.PasswordReset, pageContestOf(user, editedUser),
      oauthSettings.wikimediaConfigured, passwords)

  /** The account's latest links that set the password, with their status, for its edit page:
    * root sees them all; an admin, password links and invitations into contests they are an
    * admin of.
    */
  private def passwordLinksShown(user: User, accountId: Long)(implicit session: DBSession): Seq[AccountToken] = {
    val adminOf = user.userContests.filter(_.role == User.ADMIN_ROLE).map(_.contestId).toSet ++
      SeriesAdminJdbc.seriesAccountContests(user.getId)
    AccountTokenJdbc.findByUser(accountId)
      .filter(t => AccountTokenJdbc.SetsPassword.contains(t.purpose))
      .filter(t =>
        user.hasRole(User.ROOT_ROLE) || t.purpose == AccountTokenJdbc.PasswordReset ||
          t.contestId.exists(adminOf.contains))
      .take(UserController.LinksShown)
  }

  /** The password links the users page of `contestId` lists next to its invitations (the
    * maintainer, 2026-12-05): each account's latest one, live or of the last 30 days, only where
    * `user` sees that link on the account's edit page ([[passwordLinksShown]], whose page
    * [[editableUser]] opens), and nothing of another contest. Root: any account of the contest,
    * a member or invited (`listed`), and its links of any contest, as root's edit page. An admin:
    * the contest's members only (an admin's edit page opens a member of their contest, and the
    * page switched the session to this one), and only the links created in this contest or in
    * none (root's mailed reset): a link created in another contest, which the edit page shows,
    * is that contest's. Never the viewer's own account: their own profile shows no links.
    */
  private def passwordLinksListed(user: User, contestId: Long, members: Set[Long], listed: Set[Long])(implicit
      session: DBSession): Seq[AccountToken] = {
    val root = user.hasRole(User.ROOT_ROLE)
    val accounts = (if (root) listed else members).filterNot(user.id.contains)
    AccountTokenJdbc.latestPasswordLinks(accounts.toSeq, if (root) None else Some(contestId),
      UserController.InvitationsShownDays)
  }

  /** The account change log's entries for another account's edit page (V96): root sees all of
    * them; an admin, those made in the page's contest, which [[editableUser]] has checked they
    * are an admin of. Nobody else gets the edit page of another account.
    */
  private def changesShown(user: User, accountId: Long, pageContest: Option[Long])(implicit
      session: DBSession): Seq[AccountChangeLog.Row] =
    if (user.hasRole(User.ROOT_ROLE))
      AccountChangeLog.rows(AccountChangeJdbc.findByUser(accountId, None, AccountChangeLog.ShownOnEditPage))
    else if (pageContest.exists(c => user.isAdmin(Some(c))))
      AccountChangeLog.rows(AccountChangeJdbc.findByUser(accountId, pageContest, AccountChangeLog.ShownOnEditPage))
    else Nil

  /** The own profile with `status`: the form (`userForm`, else the user's, its theme the stored
    * one, else the one this browser shows, and the request's returnTo,
    * [[UserController.requestReturnTo]], to go back to after a save) and the API tokens card
    * ([[ApiTokensCard]]) with
    * `tokenForm`, a `notice` (a message key) and, right after creating one, `newToken`. Each
    * rendering puts a new nonce in the session and the create form, so that a create is taken
    * once: reloading its response re-posts a used nonce.
    */
  private def ownProfile(
      status: Status,
      user: User,
      userForm: Option[Form[User]] = None,
      tokenForm: Form[(String, Option[Int], ApiTokenScope)] = ApiTokensCard.form,
      newToken: Option[String] = None,
      notice: Option[String] = None
  )(implicit request: Request[_]): Result = {
    val withTheme =
      if (user.theme.flatMap(Theme.find).isEmpty) user.copy(theme = Some(ThemeCookies.of(request).value)) else user
    val nonce = ApiTokensCard.newNonce()
    // root only for now (the user, 2026-11-05): almost nothing can be done through the API yet,
    // and only by root, so nobody else gets the card ([[createApiToken]] refuses them too)
    // the cards' tokens and identities, the notices and whether the account has a password to use, in one read
    val (tokens, identities, notices, usablePassword, passwordsAllowed) = tx.read { implicit s =>
      val (hash, allowed) = ownPassword(user)
      (Option.when(user.hasRole(User.ROOT_ROLE))(ApiTokenJdbc.findByUser(user.getId)),
        UserIdentityJdbc.findByUser(user.getId), NoticeCookies.pendingFor(request, user), hash.nonEmpty, allowed)
    }
    val card = tokens.map(ApiTokensCard(_, tokenForm, newToken, nonce, notice))
    val linkNonce = ApiTokensCard.newNonce()
    val offered = oauthSettings.providersFor(request.host)
    val linked = LinkedAccountsCard(identities, offered, linkNonce, usablePassword, user.isRoot)
    val confirmWith = offered.filter(p => identities.exists(_.provider == p))
    val confirm = Option.unless(usablePassword)(ConfirmIdentity(confirmWith,
      linkFirst = Option.when(confirmWith.isEmpty && offered.nonEmpty)(ConfirmIdentity.linkFirst(user, mailOn)),
      linkNonce,
      ProviderProof.valid(request.session, user)))
    // the session's changes on one session: the nonces, and the bar's flag gone once nothing is
    // left to see (dismissed in another tab, or past ShownDays)
    val withNonces = request.session + (ApiTokensCard.NonceKey -> nonce) + (OAuthController.LinkNonceKey -> linkNonce)
    status(views.html.editUser(user, userForm.getOrElse(editUserForm.fill(withTheme)), user.currentContest, card,
      Some(linked), passwordOff = !passwordsAllowed, mailOn = mailOn, confirm = confirm,
      returnTo = UserController.requestReturnTo(request), accountNotices = notices))
      .withSession(if (notices.isEmpty) withNonces - NoticeCookies.SessionKey else withNonces)
  }

  /** The hash one's own current password is checked against, if the account has a password to use ([[User.usableHash]]),
    * and whether it may use one at all.
    */
  private def ownPassword(user: User)(implicit session: DBSession): (Option[String], Boolean) = {
    val hash = User.usableHash(user, passwords)
    (hash, hash.nonEmpty || passwords.allowed(user.getId))
  }

  /** Creates a personal API token of the signed-in user (a POST of their profile's form, with
    * the CSRF token and the page's nonce) and shows it on the profile, in this response only
    * (`no-store`), never in the flash or a URL. The session only: page routes take no token,
    * so a token can't make or revoke tokens. A used or missing nonce (the response reloaded),
    * or [[ApiTokenService.MaxActive]] usable tokens already create nothing. A double click
    * (both requests with the page's nonce) leaves one usable token, the last response's
    * ([[ApiTokenService.createOnce]]). Root only, for now (see [[ownProfile]]): anyone else is
    * refused.
    */
  def createApiToken(): EssentialAction = withAuth(rolePermission(Set(User.ROOT_ROLE))) { user => implicit request =>
    val nonce = request.body.asFormUrlEncoded.flatMap(_.get(ApiTokensCard.NonceKey)).flatMap(_.headOption)
    if (nonce.isEmpty || nonce != request.session.get(ApiTokensCard.NonceKey))
      ownProfile(Conflict, user, notice = Some("error.api.token.already.submitted"))
    else
      ApiTokensCard.form
        .bindFromRequest()
        .fold(
          formWithErrors => ownProfile(BadRequest, user, tokenForm = formWithErrors),
          { case (name, expiresInDays, scope) =>
            ApiTokenService.createOnce(user, name, expiresInDays, nonce.get, scope) match {
              case ApiTokenService.CreateOutcome.Created(token) =>
                ownProfile(Ok, user, newToken = Some(token)).withHeaders(CACHE_CONTROL -> "no-store")
              case ApiTokenService.CreateOutcome.LimitReached =>
                ownProfile(Conflict, user, notice = Some("error.api.token.limit"))
              // the account's sessions ended meanwhile (an accepted link): no token
              case ApiTokenService.CreateOutcome.SessionEnded =>
                Redirect(routes.LoginController.login(None)).withNewSession
            }
          }
        )
  }

  /** Revokes every token of the signed-in user (a POST with the CSRF token, from their profile):
    * a password change leaves them (the user's decision), this ends them.
    */
  def revokeAllApiTokens(): EssentialAction = withAuth(_ => true) { user => implicit request =>
    val revoked = ApiTokenService.revokeAllOwn(user.getId)
    Redirect(routes.UserController.editUser(user.getId)).flashing("api-tokens-revoked-all" -> revoked.toString)
  }

  /** Revokes one of the signed-in user's own tokens; another user's, or none, is not found. */
  def revokeApiToken(id: Long): EssentialAction = withAuth(_ => true) { user => implicit request =>
    tx.read(implicit s => ApiTokenJdbc.find(id)).filter(_.userId == user.getId).fold[Result](
      NotFound(views.html.errorPage(Some(user), "error.title", "error.api.token.not.found"))
    ) { token =>
      tx.autoCommit(implicit s => ApiTokenJdbc.revoke(token.id, user.getId))
      Redirect(routes.UserController.editUser(user.getId)).flashing("api-token-revoked" -> "1")
    }
  }

  /** Saves user on user editing form submitting. It acts in the contest the page was opened in (the form's
    * `contest` field), not in the session's, which another tab may have switched since: the user's role there and
    * the account's are what counts ([[Secured.inContest]]), and the session's contest stays. Checked before the form
    * is shown again with its errors, which shows the account: who doesn't administer the page's contest is denied
    * (403), and an account not in it (any more) is not found (404). One's own profile is saved also after leaving
    * the page's contest, its role only in that contest. Without the field, which every page sends, the session's
    * contest counts as the page's.
    *
    * @return list of users
    */
  // the merged role of a series admin (contest series plan §3.3): the body runs the account rules
  // (canEditAccount, mayEditAccountNow: real rows plus seriesAccountContests) and the role writes'
  // series rule, so derived Admin there is account reach (CA17)
  def saveUser(): EssentialAction = withAuthOn(blocking)(rolePermission(Secured.ViewerRoles, derived = true)) {
    sessionUser => implicit request => // may hash a password
      val bound = editUserForm.bindFromRequest()
      // the contest the page showed: None without the field, Some(None) for an account shown in no contest
      val shownContest = bound.data.get("contest").map(_.trim.toLongOption)
      val pageContest = shownContest.flatten
      val user = pageContest.fold(sessionUser)(Secured.inContest(sessionUser, _))
      val targetId = bound.data.get("id").flatMap(_.trim.toLongOption)
      val own = targetId.exists(user.id.contains)
      // root anywhere; an admin in the page's contest
      val administers = user.hasRole(User.ROOT_ROLE) ||
        user.hasRole(User.ADMIN_ROLE) && pageContest.forall(user.contestId.contains)
      // "Send an invitation email" and the comment for the account change log: not the account's
      val boundExtras = UserController.editExtrasForm.bindFromRequest()
      val extras = boundExtras.value.getOrElse(UserController.EditExtras(sendInvitation = false, comment = None))
      // the account edited, what a save that goes on needs (updateUser's checks), and whether the form shown again
      // has the "Set password" field (with its error, a password too long) or says that the account's passwords are
      // off: one read, after the check above
      val (edited, edit, maySetPassword, passwordOff) =
        if (!own && !administers || !targetId.exists(_ != 0)) (None, None, false, false)
        else tx.read { implicit s =>
          // root's lookup falls back to the account's latest contest: not the page's, so not found; a retired
          // account is in none, and root is told so (updateAccount)
          val edited = targetId.flatMap(editableUser(user, _, pageContest))
            .filter(u => own || u.deletedAt.nonEmpty || pageContest.forall(u.contestId.contains))
          val edit = for {
            account <- edited
            formUser <- bound.value
            if !bound.hasErrors && !boundExtras.hasErrors && User.mayAssignRoles(user, formUser.roles)
          } yield editSave(user, account, formUser, bound, shownContest)
          val refusal = edit.flatMap(_.outcome.toOption).map(_.passwordRefusal)
            .orElse(edited.filter(_ => !own).map(setPasswordRefusal(user, _)))
          (edited, edit, refusal.exists(_.isEmpty), refusal.flatten.contains(ShareLinkService.PasswordsOff))
        }

      def formErrors(formWithErrors: Form[User]): Result =
        if (formWithErrors("id").value.contains(user.getId.toString))
          ownProfile(BadRequest, user, userForm = Some(formWithErrors))
        else {
          val contestId = Try(formWithErrors.data("contest").toLong).toOption
          BadRequest(views.html.editUser(user, formWithErrors, contestId = contestId, maySetPassword = maySetPassword,
            passwordOff = passwordOff, mailOn = mailOn))
        }

      /** A role that is not a contest role (root included: it is no role): refused before
        * anything is written ([[User.mayAssignRoles]]).
        */
      def roleRefused(formUser: User): Result = {
        rolesLogger.warn(s"refused a role that is not assignable accountId=${user.getId} targetId=${formUser.getId}")
        formErrors(editUserForm.bindFromRequest().withError("roles", "error.invalid"))
      }
      def accountNotFound = NotFound(views.html.errorPage(Some(user), "error.title", "error.user.not.found"))
      if (!own && !administers)
        onUnAuthorized(user, request,
          Secured.Denial(pageContest.orElse(user.contestId), targetId.filter(_ != 0).map(id => s"account:$id"),
            Set(User.ADMIN_ROLE)))
      else if (targetId.exists(_ != 0) && edited.isEmpty) accountNotFound
      else bound
        .fold(
          formWithErrors => formErrors(formWithErrors), // binding failure
          formUser => {
            val userId = formUser.getId
            if (boundExtras.hasErrors) {
              // a comment longer than the log keeps: the form again, nothing written
              formErrors(boundExtras.errors.foldLeft(bound)((f, e) => f.withError(e)))
            } else if (!User.mayAssignRoles(user, formUser.roles)) {
              roleRefused(formUser)
            } else if (userId == 0 && formUser.isRoot) {
              // no new account is made root, by anyone: root is given on Edit user, once its owner
              // has accepted the invitation (L2)
              rolesLogger.warn(s"refused root for a new account accountId=${user.getId}")
              formErrors(bound.withGlobalError(if (mailOn) "root.new.account" else "root.new.account.mail.off"))
            } else if (userId == 0) {
              if (user.isAdmin(formUser.contestId)) {
                // an existing email joins the contest with its account, or is invited
                try {
                  userService.createNewUser(user, formUser, extras.sendInvitation) match {
                    // A-3: an unverified wiki account adds nothing yet; the admin picks the account
                    // they mean and confirms it (confirmWikiAccount)
                    case UserService.WikiAccountUnverified(_, matches) if matches.nonEmpty =>
                      val wiki = formUser.wikiAccount.flatMap(User.normalizeWikiAccount(_).toOption.flatten)
                      // the contest and the accounts as the page shows them, in one read after the
                      // service's
                      val contest = tx.read { implicit s =>
                        formUser.contestId.orElse(user.contestId).flatMap(ContestJuryJdbc.findById)
                          .map(c => c -> AccountSearch.describe(user, c.id, matches))
                      }
                      (for ((c, shown) <- contest; w <- wiki)
                        yield wikiConfirmPage(Ok, user, c, w, shown, formUser.contestRole.getOrElse(User.JURY_ROLE),
                          Option(formUser.fullname))).getOrElse(
                        Redirect(routes.UserController.users(formUser.contestId))
                          .flashing("users-added" -> addedMessage(Seq(UserService.WikiAccountUnverified(matches.head)))))
                    case added =>
                      Redirect(routes.UserController.users(formUser.contestId))
                        .flashing("users-added" -> addedMessage(Seq(added)))
                  }
                } catch {
                  // a role the service refuses ([[UserService.addToContest]]): nothing created
                  case _: UserService.RoleNotAssignable => roleRefused(formUser)
                  case _: UserService.ContestNotFound   =>
                    NotFound(views.html.errorPage(Some(user), "error.title", "error.contest.not.found"))
                  case _: UserService.InvalidWikiAccount =>
                    formErrors(editUserForm.bindFromRequest().withError("wikiAccount", "wiki.account.invalid"))
                }
              } else {
                Redirect(routes.LoginController.index) // TODO message
              }
            } else {
              edit.fold[Result](accountNotFound) {
                case UserController.EditSave(editedUser, saved, rootChange, outcome) =>
                  outcome match {
                    case Right(checks) => updateUser(user, editedUser, saved, rootChange, extras, checks)
                    case Left(refusal @ UserController.EditRefusal.RootChange) =>
                      onUnAuthorized(user, request,
                        Secured.Denial(pageContestOf(user, editedUser), Some(s"account:$userId"),
                          Set(User.ROOT_ROLE), Some(refusal.key)))
                    case Left(refusal @ UserController.EditRefusal.RootOwnUnchanged) =>
                      formErrors(bound.withError("root", refusal.key))
                    case Left(refusal @ UserController.EditRefusal.EmailChangedMeanwhile) =>
                      // shown again with the stored address as the one the page showed: a resubmit is current; in
                      // the field too unless it was edited, so that it doesn't change the address back
                      val untouched = bound.data.get("emailWas").map(LoginText.email).contains(formUser.emailLo)
                      val shown = Seq("emailWas" -> editedUser.emailLo) ++
                        Option.when(untouched)("email" -> editedUser.emailLo)
                      formErrors(bound.copy(data = bound.data ++ shown).withError("email", refusal.key))
                  }
              }
            }
          }
        )
  }

  /** What saving the edit form of `editedUser` does, decided before anything is written: why it is refused, or the
    * account as saved, root's change of it and [[updateUser]]'s checks. `shownContest`: the contest the page
    * showed ([[saveUser]]).
    */
  private def editSave(user: User, editedUser: User, formUser: User, bound: Form[User],
      shownContest: Option[Option[Long]])(implicit session: DBSession): UserController.EditSave = {
    val own = user.id == editedUser.id
    // the Root field as bound (formUser.isRoot), if the form has it ([[rootFields]])
    val (rootGiven, rootWas) = rootFields(bound, formUser)
    val editedRoot = editedUser.isRoot || editedUser.hasRole(User.ROOT_ROLE)
    // root changes only with the Root field, only by root, never for themselves; a
    // contest role never changes it. A toggle of the state the page showed (rootWas;
    // without it, the account's now): a page loaded before another root's change of it
    // doesn't undo that change
    val toggle = rootGiven.filter(_ != rootWas.getOrElse(editedRoot))
    // another account's address as the page showed it (`emailWas`): changed meanwhile by
    // someone else, an untouched field keeps the stored one (no revert), an edited one is
    // refused (reload the page), and so is a Root change: root chose the account by that address
    val emailWas = if (own) None else bound.data.get("emailWas").map(LoginText.email)
    val staleEmail = emailWas.exists(_ != editedUser.emailLo)
    val emailEdited = !emailWas.contains(LoginText.email(formUser.email))
    val refusal =
      if (staleEmail && emailEdited) Some(UserController.EditRefusal.EmailChangedMeanwhile)
      // only a crafted request: nobody else's page has the field
      else if (toggle.nonEmpty && !user.hasRole(User.ROOT_ROLE)) Some(UserController.EditRefusal.RootChange)
      else if (toggle.nonEmpty && own) Some(UserController.EditRefusal.RootOwnUnchanged)
      else if (toggle.nonEmpty && staleEmail) Some(UserController.EditRefusal.EmailChangedMeanwhile)
      else None
    // the role is of the contest the page showed: none is written if that isn't the account's here
    // (one's own profile after leaving the contest; an account shown in none that has joined one)
    val roles = if (shownContest.forall(_ == editedUser.contestId)) formUser.roles else Set.empty[String]
    val saved = formUser.copy(roles = roles, isRoot = rootGiven.getOrElse(editedRoot),
      email = if (staleEmail) Option(editedUser.email).getOrElse("") else formUser.email)
    val rootChange = toggle.filter(_ != editedRoot)
    UserController.EditSave(editedUser, saved, rootChange,
      refusal.toLeft(saveReads(user, editedUser, saved, rootChange)))
  }

  /** What [[updateUser]]'s checks read, before anything is written: another account's password
    * rule, the other accounts with the new wiki account, the role written (an access role the
    * account can't take directly becomes an invitation), the account's contest, whether the
    * editor may change the account ([[canEditAccount]]), whether the new address is taken
    * (checked again as it is written, [[UserService.changeEmailByAdmin]]) and, for a form that makes
    * it root, whether that is refused ([[User.rootUnproven]]).
    */
  private def saveReads(user: User, editedUser: User, formUser: User, rootChange: Option[Boolean])(implicit
      session: DBSession): UserController.SaveReads = {
    val UserController.SaveChanges(own, userId, wikiChanged, newWiki, emailChanged, _) =
      UserController.changesOf(user, editedUser, formUser)
    val passwordRefusal = if (own) None else setPasswordRefusal(user, editedUser)
    val wikiTakenBy = newWiki.toOption.flatten.filter(_ => wikiChanged)
      .map(name => name -> User.otherAccountsWithWikiAccount(userId, name)).filter(_._2.nonEmpty)
    val newRole = formUser.roles.headOption
      .filter(r => User.isContestRole(r) && user.hasAnyRole(User.ADMIN_ROLES))
      .filter(_ => user.hasRole(User.ROOT_ROLE) || !editedUser.hasRole(User.ROOT_ROLE))
      .filterNot(r => editedUser.contestRole.contains(r))
      .filter(r => UserController.seriesRoleWriteAllowed(user, editedUser, r))
    val emailTaken = !own && emailChanged && formUser.email.trim.nonEmpty &&
      User.countByEmail(userId, LoginText.email(formUser.email)) > 0
    val (currentHash, ownAllowed) = if (own) ownPassword(user) else (None, true)
    UserController.SaveReads(passwordRefusal, wikiTakenBy, newRole,
      editedUser.contestId.flatMap(ContestJuryJdbc.findById), canEditAccount(user, editedUser), emailTaken,
      currentHash, ownAllowed, rootUnproven = rootChange.contains(true) && User.rootUnproven(editedUser))
  }

  /** The form shown again with the submitted `rootWas` (the account's root as the page first
    * showed it), so that its Root checkbox, as submitted, is still saved only as a toggle of
    * that state: another root's change of it meanwhile isn't undone by a resubmit; and with the
    * fields that are not the account's ("Send an invitation email", the log's comment) as sent.
    */
  private def keepRootWas(form: Form[User])(implicit request: Request[_]): Form[User] = {
    val sent = editUserForm.bindFromRequest().data
    form.copy(data = form.data ++ Seq("rootWas", "emailWas", "sendInvitation", "comment").flatMap(k =>
      sent.get(k).map(k -> _)))
  }

  /** The edit page's Root field, from the bound form (whatever the body's encoding): the value
    * bound to `formUser.isRoot` (the first one: the checkbox's `true` if ticked, else the hidden
    * `false` after it), None if the form has no such field (not root's page, or a client that
    * leaves it out), which changes nothing; and `rootWas`, the account's root as the page showed
    * it, if sent.
    */
  private def rootFields(bound: Form[User], formUser: User): (Option[Boolean], Option[Boolean]) =
    (bound.data.get("root").filter(_.nonEmpty).map(_ => formUser.isRoot),
      bound.data.get("rootWas").flatMap(_.toBooleanOption))

  /** The current password the own profile's form sends with a new password or email (N2). */
  private def currentPassword(implicit request: Request[_]): Option[String] =
    request.body match {
      case body: AnyContent => body.asFormUrlEncoded.flatMap(_.get("currentPassword")).flatMap(_.headOption)
      case _                => None
    }

  /** Saves the edit form of `editedUser`, `user`'s own or another's. Everything is checked before
    * anything is written:
    *
    *  - one's own new password or email needs the current password (N2), or, where the account has
    *    none to use, a sign-in at a provider a short time ago ([[ProviderProof]]); no new password
    *    where it may use none; a new email of one's
    *    own is not written but confirmed by a link mailed to it; one's own wiki account can't
    *    change (until the Commons OAuth login verifies it);
    *  - another account's password is set only where a password link to share for it would be
    *    allowed ([[setPasswordRefusal]]: root for anyone, an admin for an account that is theirs
    *    alone; otherwise 403), never with an email change in the same save, and with what using
    *    such a link does ([[AccountTokenService.setPasswordByAdmin]]); its email changes at once
    *    (the maintainer's decision of 2026-11-12: root, or an admin who may edit the account),
    *    password or not ([[UserService.changeEmailByAdmin]]: unverified, the password kept, a
    *    notice to a verified former address), never to another account's, nor to none for an
    *    account with a password; its wiki account must be valid and no other account's, and is
    *    unverified;
    *  - `extras`: an invitation is mailed only if "Send an invitation email" was ticked; the
    *    comment goes with the save's entries in the account change log;
    *  - an access role for an account that may not take one directly
    *    ([[User.mayTakeAccessRole]]) becomes an invitation, unless it holds one in the contest
    *    already ([[UserController.roleNeedsInvitation]]);
    *  - `rootChange`: root's change of another account's users.is_root with the Root field
    *    (checked in [[saveUser]]), only for an account whose holder proved its email (L2). A
    *    contest role never changes it.
    */
  private def updateUser(user: User, editedUser: User, formUser: User, rootChange: Option[Boolean],
      extras: UserController.EditExtras, reads: UserController.SaveReads)(
      implicit request: Request[AnyContent]): Result = {
    val UserController.SaveChanges(own, userId, wikiChanged, newWiki, emailChanged, accountChanged) =
      UserController.changesOf(user, editedUser, formUser)
    // what the checks below read ([[saveReads]]), read by saveUser with the account
    val UserController.SaveReads(passwordRefusal, wikiTakenBy, newRole, contest, mayEdit, emailTaken,
      currentHash, ownAllowed, rootUnproven) = reads
    // the "Set password" field on a page shown again: where the rule passed (false once it was
    // refused under the account's lock)
    // `emailWas`: the address the page shows again as the one it showed (an address changed
    // meanwhile: the stored one), else as sent
    // `passwordOff`: the page says that the account may use no password, as when it was opened
    val passwordsOff = passwordRefusal.contains(ShareLinkService.PasswordsOff)
    def badRequest(form: Form[User], maySetPassword: => Boolean = passwordRefusal.isEmpty,
        notice: Option[String] = None, emailWas: Option[String] = None,
        wikiTaken: Option[WikiTakenPanel.Panel] = None, passwordOff: Boolean = passwordsOff) =
      if (own) ownProfile(BadRequest, user, userForm = Some(form))
      else {
        val kept = keepRootWas(form)
        BadRequest(views.html.editUser(user, emailWas.fold(kept)(was => kept.copy(data = kept.data + ("emailWas" -> was))),
          contestId = editedUser.contestId, maySetPassword = maySetPassword, passwordOff = passwordOff, mailOn = mailOn,
          notice = notice, wikiTaken = wikiTaken))
      }
    def refused(field: Option[String], key: String, maySetPassword: => Boolean = passwordRefusal.isEmpty,
        notice: Option[String] = None, emailWas: Option[String] = None,
        wikiTaken: Option[WikiTakenPanel.Panel] = None, passwordOff: Boolean = passwordsOff) = {
      val form = editUserForm.fill(formUser.copy(password = None))
      badRequest(field.fold(form.withGlobalError(key))(form.withError(_, key)), maySetPassword, notice, emailWas,
        wikiTaken, passwordOff)
    }

    val setsOthersPassword = !own && formUser.password.nonEmpty

    /** Another account's password refused by the rule: a denial (403, logged on `security.authz`)
      * for who may not, else the form with the reason, without the field (the page shows no field
      * to put it on): an account without an email where Wikimedia sign-in is offered, or without a
      * name to sign in with, gets no password from anyone, root included. `notice`: refused under
      * the account's lock after the form's other fields were saved, it says so.
      */
    def passwordRefused(refusal: ShareLinkService.Refusal, notice: Option[String] = None): Result = refusal match {
      case r if r.forbidden =>
        onUnAuthorized(user, request,
          Secured.Denial(pageContestOf(user, editedUser), Some(s"account:$userId"),
            Set(User.ADMIN_ROLE), Some(r.reason)),
          notice)
      case ShareLinkService.SignsInWithWikimedia | ShareLinkService.NoLogin =>
        refused(None, "password.set.no.login", maySetPassword = false, notice)
      case ShareLinkService.PasswordsOff =>
        // also where they went off since the form was read
        refused(None, UserController.switchedOffKey(editedUser, mailOn), maySetPassword = false, notice,
          passwordOff = true)
      case ShareLinkService.InJoin => refused(None, "account.join.in.progress", maySetPassword = false, notice)
      case _                       => refused(None, "password.others.not.allowed", maySetPassword = false, notice)
    }
    val roleNeedsInvitation = editedUser.contestId.isDefined &&
      newRole.exists(UserController.roleNeedsInvitation(editedUser, editedUser.contestRole, _))
    // a role change, root's made or taken included: decided on the account before the save, so
    // never in the same save as a password set (which unverifies the email it was decided on)
    // (a contest role only for an account shown in a contest: updateAccount ignores it otherwise)
    val roleChanged = newRole.nonEmpty && editedUser.contestId.isDefined || rootChange.nonEmpty

    if (accountChanged && !mayEdit) {
      badRequest(editUserForm.fill(formUser).withGlobalError("user.in.other.contests"))
    } else if (rootChange.nonEmpty && emailChanged) {
      // an invitee's new email mails an invitation, never one to a root account: separate saves
      refused(Some("root"), "root.set.email.separately")
    } else if (own && formUser.password.nonEmpty && !ownAllowed) {
      // only a form sent by hand, or opened before they went off
      refused(Some("password"), UserController.OwnPasswordOff)
    } else if (own && wikiChanged) {
      refused(Some("wikiAccount"), "wiki.account.own.readonly")
    } else if (setsOthersPassword && passwordRefusal.nonEmpty) {
      passwordRefused(passwordRefusal.get)
    } else if (setsOthersPassword && emailChanged) {
      // the new password unverifies the email and revokes links; an email change mails one
      refused(Some("password"), "password.set.email.separately")
    } else if (setsOthersPassword && roleChanged) {
      // the role would be given as to a verified account: an admin whose password the setter chose
      refused(Some("password"), "password.set.role.separately")
    } else if (own && emailChanged && !mailOn) {
      // the page shows it read-only: only a form sent by hand, or opened before mail went off. No link could
      // confirm the new address (it is an admin's or root's to change), so the stored one is shown again
      badRequest(editUserForm.fill(formUser.copy(password = None, email = editedUser.emailLo))
        .withError("email", "email.own.not.changed"))
    } else if (own && emailChanged && formUser.email.trim.isEmpty) {
      refused(Some("email"), "error.required")
    } else if (wikiChanged && newWiki.isLeft) {
      refused(Some("wikiAccount"), "wiki.account.invalid")
    } else if (wikiTakenBy.nonEmpty) {
      // the other account(s), as far as this editor may see them, and what they may do instead
      // (accounts plan A-2): one's own wiki account never gets here (refused above). A read of its
      // own: the panel is logged as it is built, so only for the refusal that shows it
      val (name, others) = wikiTakenBy.get
      refused(Some("wikiAccount"), "wiki.account.taken",
        wikiTaken = Option.when(!own)(tx.read(implicit s =>
          WikiTakenPanel.build(user, editedUser, name, others, formUser.roles.headOption,
            AccountJoinController.previewUrl))))
    } else if (!own && emailChanged && editedUser.password.nonEmpty && formUser.email.trim.isEmpty) {
      // an account with a password keeps an address to sign in with
      refused(Some("email"), "error.required")
    } else if (rootUnproven) {
      // L2: root only for an account whose holder proved its email (an invitation, a password link), or
      // its wiki account if it has no email, or that nobody has ever signed in to ([[User.rootUnproven]]);
      // checked again as root is written ([[User.setRootLocked]])
      refused(Some("root"), UserController.rootUnprovenKey(editedUser, mailOn))
    } else if (emailTaken) {
      refused(Some("email"), "error.email.already.exist")
    } else if (roleNeedsInvitation && (editedUser.emailLo.isEmpty || editedUser.isRoot)) {
      refused(Some("roles"), "role.needs.invitation.email")
    } else {
      // one's own new password or email: the current password first (N2), else the provider's proof;
      // then the new hash, before anything is written: no turn to hash it changes nothing
      val needsProof = own && (formUser.password.nonEmpty || emailChanged)
      val checked: Either[Result, Option[String]] =
        try {
          if (needsProof && currentHash.isEmpty && !ProviderProof.valid(request.session, user))
            Left(refused(Some("currentPassword"), "profile.confirm.needed"))
          else if (needsProof && currentHash.nonEmpty && !currentPassword.exists(p =>
              hasher.check(currentHash, p) != Passwords.Rejected))
            Left(refused(Some("currentPassword"), "password.current.wrong"))
          // one's own, or another account's where the rule passed (checked again when it is stored)
          else Right(formUser.password.map(hasher.hash(_)))
        } catch {
          case _: Passwords.Busy =>
            Left(passwordBusy(user, editUserForm.fill(formUser), own, editedUser.contestId,
              !own && passwordRefusal.isEmpty, passwordsOff))
        }
      // root first, decided again under the rows' locks ([[User.setRootLocked]]): refused, nothing
      // of the form is written
      def writeRoot(): Option[Result] = rootChange.flatMap { root =>
        User.setRootLocked(user, userId, root,
          onChanged = s =>
            // logged in the account's contest only (None: root's log), never the page's fallback
            AccountChangeLog.record(user, userId, editedUser.contestId, AccountChangeJdbc.Root,
              Some((!root).toString), Some(root.toString), comment = extras.comment)(s),
          // the address the page showed (editSave refuses another one), read again under the lock
          shownEmail = Some(editedUser.emailLo)) match {
          case Left(key) if key == UserController.EditRefusal.EmailChangedMeanwhile.key =>
            rolesLogger.warn(s"refused a root change accountId=${user.getId} targetId=$userId reason=$key")
            val stored = tx.read(implicit s => User.findById(userId)).map(_.emailLo).getOrElse("")
            Some(badRequest(editUserForm.fill(formUser.copy(password = None, email = stored)).withError("email", key),
              emailWas = Some(stored)))
          case Left(key) =>
            rolesLogger.warn(s"refused a root change accountId=${user.getId} targetId=$userId reason=$key")
            Some(refused(Some("root"),
              if (key == "root.needs.verified.email") UserController.rootUnprovenKey(editedUser, mailOn) else key))
          case Right(changed) =>
            if (changed) rolesLogger.info(s"root_changed accountId=$userId root=$root byAccountId=${user.getId}")
            None
        }
      }
      // a save refused inside its transaction: the address's, or the account no longer the editor's
      def refusedInside(key: String): Result =
        if (key == UserController.SessionEnded) ownSessionEnded(user)
        else if (key == UserController.OwnPasswordOff) {
          // switched off since the check above: the profile's other fields are saved already
          val othersSaved = formUser.fullname != editedUser.fullname || formUser.lang != editedUser.lang
          // the page shows a save's global error, which is its form's first
          val form = editUserForm.fill(formUser.copy(password = None))
          val said = (if (othersSaved) form.withGlobalError("password.set.others.saved") else form)
            .withError("password", key)
          // a new address is asked for after the password: not reached, so no mail went out
          badRequest(
            if (formUser.email != editedUser.emailLo) said.withError("email", "email.own.not.changed") else said)
        } else refused(
          if (key == "user.in.other.contests" || key == "account.retired.meanwhile" ||
              key == "series.admin.protected.role") None
          else if (key == LastAdminGuard.RefusedKey || key == "role.changed.meanwhile") Some("roles")
          else Some("email"),
          key,
          emailWas = Option.when(key == "user.email.changed.meanwhile")(
            User.findById(userId).map(_.emailLo).getOrElse("")))
      val save: Option[String] => Result = {
        case Some(hash) if !own =>
          // another account's: last, after the rest of the form is saved (a failure there leaves
          // the password as it was), in its own transaction with the rule checked again under the
          // account's row lock; refused meanwhile, the password stays and the refusal is shown
          val setPassword = (othersSaved: Boolean) =>
            AccountTokenService.setPasswordByAdmin(user, userId, pageContestOf(user, editedUser), hash,
              oauthSettings.wikimediaConfigured, passwords, extras.comment, logContest = editedUser.contestId).left.map(
              passwordRefused(_,
                Option.when(othersSaved)(Messages("password.set.others.saved"))))
              .map(_ => ())
          updateAccount(user, editedUser, formUser, None, newWiki.toOption.flatten, roleNeedsInvitation,
            emailChanged, extras, refusedInside, Some(setPassword), contest, mayEdit, newRole)
        case newHash =>
          updateAccount(user, editedUser, formUser, newHash, newWiki.toOption.flatten, roleNeedsInvitation,
            emailChanged, extras, refusedInside, None, contest, mayEdit, newRole)
      }
      checked.fold(identity, newHash => writeRoot().getOrElse(save(newHash)))
    }
  }

  /** The answer to a save of one's own profile whose session ended meanwhile (the account may have changed hands):
    * the step that found it out, and those after it, write nothing. The save's steps before it, committed while the
    * session was still good, stay: none, the profile's fields, or those and the password. Nothing of the account is
    * shown and the session is left as it was. Back to the profile, which an ended session leaves for the sign-in
    * page; one still live (the form sent twice) sees why.
    */
  private def ownSessionEnded(user: User)(implicit request: RequestHeader): Result = {
    Logger("security.account").info(s"own_save_refused accountId=${user.getId} reason=account_changed")
    Redirect(routes.UserController.editUser(user.getId))
      .flashing("account-notice" -> Messages("own.account.changed.meanwhile"))
  }

  /** Unlinks the account's Google and Wikimedia identities, which may have been linked by a former
    * holder ([[resetPassword]]), and ends its sessions in the same transaction if any was unlinked.
    * The new session version for `actor`'s own session, if it is their account: only while the
    * account is as that session found it ([[User.unchangedSince]]), else nothing is done to it.
    */
  private def unlinkIdentities(actor: User, userId: Long): Option[Int] = {
    val own = actor.id.contains(userId)
    val (stale, unlinked, version) = tx.localTx { implicit s =>
      // the account's row first, as every writer of users and user_identity (db §7.1)
      val locked = User.lockRow(userId)
      val stale = own && !locked.exists(_.unchangedSince(actor))
      val unlinked = if (stale) 0 else UserIdentityJdbc.deleteByUser(userId)
      (stale, unlinked, if (unlinked > 0) User.endSessionsIn(userId) else None)
    }
    if (stale)
      Logger("security.account").info(s"oauth_unlink_refused accountId=$userId reason=account_changed")
    if (unlinked > 0)
      Logger("security.account").info(
        s"oauth_unlinked_by_admin accountId=$userId count=$unlinked sessionsEnded=${version.isDefined}")
    version.filter(_ => own)
  }

  /** 503 with the form: no turn to hash the password came in time. One's own profile (`own`) is
    * shown as its other refusals are, with its cards ([[ownProfile]]); another account's edit
    * form in `contestId`.
    */
  private def passwordBusy(user: User, form: Form[User], own: Boolean, contestId: Option[Long],
      maySetPassword: Boolean, passwordOff: Boolean)(implicit request: Request[_]): Result = {
    val busy = form.withGlobalError("password.busy")
    val page =
      if (own) ownProfile(ServiceUnavailable, user, userForm = Some(busy))
      else ServiceUnavailable(views.html.editUser(user, keepRootWas(busy), contestId = contestId,
        maySetPassword = maySetPassword, passwordOff = passwordOff, mailOn = mailOn))
    page.withHeaders(RETRY_AFTER -> "5")
  }

  /** Saves the checked form (root is written before, [[updateUser]]). The account's fields,
    * another account's email ([[UserService.changeEmailByAdmin]]) and a role set directly are
    * written in one transaction, the account's row locked first, with their account change log
    * entries; refused inside (the new address taken meanwhile: `refusedEmail`), nothing is
    * written. Mails (the former address's notice, an invitation if asked for) go after the
    * commit. `setOthersPassword`: another account's password, set after
    * everything else is saved ([[AccountTokenService.setPasswordByAdmin]]), given whether that
    * changed anything; its refusal (the account changed meanwhile) is the response. `contest`
    * (the account's), `mayEdit` ([[canEditAccount]]) and `roleChosen`: read by [[updateUser]]
    * before anything is written.
    */
  private def updateAccount(user: User, editedUser: User, formUser: User, newHash: Option[String],
      newWiki: Option[String], roleNeedsInvitation: Boolean, emailChanged: Boolean,
      extras: UserController.EditExtras, refusedEmail: String => Result,
      setOthersPassword: Option[Boolean => Either[Result, Unit]], contest: Option[ContestJury], mayEdit: Boolean,
      roleChosen: Option[String])(implicit request: Request[_]): Result = {
    val userId = editedUser.getId
    val own = formUser.id == user.id
    // the contest the change is logged in: the account's own, as the page shows it (None, root's
    // edit of an account in no contest: only root reads it), never the editor's session contest
    val inContest = editedUser.contestId
    val comment = extras.comment.filter(_ => !own)
    val notices = Seq.newBuilder[String]
    var newVersion: Option[Int] = None
    // root is the Root field's, written before (updateUser), never a contest role's: a role
    // change leaves it as it is. Only admins change roles (`roleChosen`, read by updateUser), and
    // only in editedUser's contest; an admin leaves a root user's role alone.
    val newRole = for (role <- roleChosen; contestId <- editedUser.contestId) yield (role, contestId)
    // what the save writes that differs from the account's values (the fields left with a password
    // set: a role or email change is refused with it)
    def trimmed(wiki: Option[String]) = wiki.map(LoginText.clean).filter(_.nonEmpty)
    val wikiChanged = !own && trimmed(formUser.wikiAccount) != trimmed(editedUser.wikiAccount)
    val otherFieldsChanged = mayEdit && (formUser.fullname != editedUser.fullname ||
      formUser.lang != editedUser.lang || wikiChanged)

    val written: Either[String, (Option[UserService.EmailChanged], Int)] =
      try tx.localTx { implicit session =>
          val locked = User.lockRow(userId)
          // one's own, by a session (and a current password) checked before: ended meanwhile, nothing is written
          if (own && !locked.exists(_.unchangedSince(user)))
            throw new UserController.Refused(UserController.SessionEnded)
          // retired (A-4) since the page was read: nothing of the form is written
          if (locked.exists(_.deletedAt.nonEmpty)) throw new UserController.Refused("account.retired.meanwhile")
          // the account may have joined another contest since the checks: decided again under its lock
          if (mayEdit && !locked.exists(AccountEditing.mayEditAccountNow(user, _)))
            throw new UserController.Refused("user.in.other.contests")
          // an account an account join holds (J-2): no role change meanwhile (read under its row lock,
          // which the join's start takes too)
          if (newRole.nonEmpty && AccountJoinJdbc.joining(Seq(userId)).nonEmpty)
            throw new UserController.Refused("account.join.in.progress")
          // the series rule again, under the account's row lock (a grant committed meanwhile)
          if (newRole.exists { case (role, _) => !UserController.seriesRoleWriteAllowed(user, editedUser, role) })
            throw new UserController.Refused("series.admin.protected.role")
          // a role to be given at once, decided again on the account and membership as they are now: the
          // access role the member held may have been taken away since (or the email unverified)
          if (!roleNeedsInvitation && newRole.exists { case (role, contestId) =>
              locked.exists(UserController.roleNeedsInvitation(_,
                UserContestJdbc.find(userId, contestId).map(_.role), role))
            })
            throw new UserController.Refused("role.changed.meanwhile")
          // the contest's last admin keeps the role, unless root changes it (the remove-member plan's D2), an
          // invitation's role included: read under the account's row lock and the contest's Admin memberships'
          // (LastAdminGuard), so of two admins demoting each other at once the second is refused
          if (newRole.exists { case (role, contestId) => LastAdminGuard.refuses(user, userId, contestId, role) })
            throw new UserController.Refused(LastAdminGuard.RefusedKey)
          var emailChange = Option.empty[UserService.EmailChanged]
          var wikiUnlinked = 0
          if (mayEdit) {
            User.updateUser(userId, formUser.fullname, formUser.lang)
            if (formUser.fullname.trim != editedUser.fullname.trim)
              AccountChangeLog.record(user, userId, inContest, AccountChangeJdbc.Name, Some(editedUser.fullname),
                Some(formUser.fullname), comment = comment)
            if (wikiChanged) {
              // checked before the transaction (otherAccountsWithWikiAccount); a concurrent save of the
              // same name elsewhere hits the unique key here: a 500 with a reference, not mapped by
              // isDuplicateKey (users.email's key only), and nothing of this save is written
              User.setWikiAccount(userId, newWiki)
              // the name may now be someone else's: a Wikimedia account linked to the old one goes
              wikiUnlinked = UserIdentityJdbc.deleteByUser(userId, Some(OAuthProviders.Wikimedia))
              AccountChangeLog.record(user, userId, inContest, AccountChangeJdbc.WikiAccount, editedUser.wikiAccount,
                newWiki, comment = comment)
            }
            if (!own && emailChanged)
              userService.changeEmailByAdmin(user, userId, formUser.email, inContest, comment,
                expectedOld = Some(editedUser.emailLo)) match {
                case Left(key)     => throw new UserController.Refused(key)
                case Right(change) => emailChange = Some(change)
              }
          }
          for ((role, contestId) <- newRole if !roleNeedsInvitation) {
            UserContestJdbc.updateRole(userId, contestId, role)
            // a pending invitation's role must not come back when it is accepted
            AccountTokenJdbc.revokePendingRoles(userId, contestId)
            AccountChangeLog.record(user, userId, Some(contestId), AccountChangeJdbc.Role, editedUser.contestRole,
              Some(role), comment = comment)
          }
          Right(emailChange -> wikiUnlinked)
        }
      catch {
        case e: UserController.Refused => Left(e.key)
        // another account took the address meanwhile (the unique key)
        case e: Exception if UserController.isDuplicateKey(e) => Left("error.email.already.exist")
      }
    val (emailChange, wikiUnlinked) = written match {
      case Left(key)    => return refusedEmail(key)
      case Right(saved) => saved
    }
    if (wikiUnlinked > 0)
      Logger("security.account").info(s"oauth_unlinked_by_admin accountId=$userId count=$wikiUnlinked")

    if (mayEdit) {
      // a new password ends the account's other sessions; this one stays, with the new version
      newHash.map(h => tx.quiet.localTx(implicit s => User.setPasswordHash(user, h, passwords))) match {
        case None                     => ()
        case Some(User.HashStored(v)) => newVersion = Some(v)
        // the account changed hands since the transaction above
        case Some(User.HashAccountChanged) => return ownSessionEnded(user)
        case Some(User.HashNotAllowed)     =>
          Logger("security.account").info(s"own_save_refused accountId=$userId reason=passwords_off")
          return refusedEmail(UserController.OwnPasswordOff)
      }
      for (_ <- newVersion)
        Logger("security.account").info(s"password_changed accountId=$userId by=self sessionsEnded=true")
      if (own && formUser.email != editedUser.emailLo) {
        // confirmed by a link mailed to the new address; the same answer if it is taken (N7)
        val owner = newVersion.fold(user)(v => user.copy(authVersion = v))
        if (!userService.requestEmailChange(owner, formUser.email)) return ownSessionEnded(user)
        notices += Messages("email.change.sent")
      }
    }

    // the account as it is now, for the mails and an invitation, and whether this editor may invite
    // it: read after the save's transactions have committed
    val (updated, usablePassword, invitationRefused, protectedTarget) = tx.read { implicit s =>
      val updated = User.findById(userId).map(u =>
        editedUser.copy(email = u.email, emailVerifiedAt = u.emailVerifiedAt,
          password = u.password)).getOrElse(editedUser)
      (updated, passwords.usable(updated), userService.invitationRefused(user, updated), User.isProtectedTarget(updated))
    }
    for (change <- emailChange if change.changed) {
      Logger("security.account").info(
        s"email_changed_by_admin accountId=$userId byAccountId=${user.getId}" + inContest.fold("")(c =>
          s" contestId=$c") +
          s" formerNotified=${change.notifyFormer} identitiesUnlinked=${change.unlinked} sessionsEnded=true")
      notices += Messages("email.changed.by.admin.done",
        if (updated.emailLo.isEmpty) Messages("email.none") else updated.emailLo)
      if (usablePassword) notices += Messages("email.changed.by.admin.password")
      // the former, verified address hears of it (the maintainer's decision): whatever the checkbox
      if (change.notifyFormer) {
        userService.notifyEmailChangedByAdmin(updated, change.oldEmail, user)
        notices += Messages("email.changed.by.admin.notified")
      }
    }

    // an invitation, mailed only if asked for ("Send an invitation email"): one that gives a role
    // the account can't take directly (O2, kept unsent otherwise, to send or share from the users
    // page), else one to sign in with, for a member with an access role who has no password
    // to use, one switched off included (or an unverified address)
    val invitable = !own && updated.emailLo.nonEmpty && !updated.isRoot &&
      (user.hasRole(User.ROOT_ROLE) || !protectedTarget) && updated.contestRole.exists(
        User.ACCESS_ROLES.contains) &&
      !(updated.emailVerified && usablePassword) && !invitationRefused
    // while mail is off, as if it weren't ticked, whatever the form says
    val sendInvitation = extras.sendInvitation && mailOn
    def outcome(sent: Boolean, text: => String = Messages("invitation.sent")) =
      if (sent) text else Messages("invitation.not.sent")
    // the account retired (A-4) after this save committed: no invitation, said rather than a 404
    def unlessRetired(notice: => String): String =
      try notice
      catch { case _: UserService.AccountNotFound => Messages("invitation.account.retired") }
    newRole.filter(_ => roleNeedsInvitation) match {
      case Some((role, _)) =>
        // O2: the role waits for the account's owner to accept an invitation
        if (updated.emailLo.isEmpty) notices += Messages("role.needs.invitation.email")
        else if (invitationRefused) notices += Messages("invitation.not.possible")
        else {
          notices += unlessRetired {
            val sent = userService.invite(user, updated, contest, Some(role), mail = sendInvitation, comment)
            if (sendInvitation) outcome(sent)
            else Messages(if (mailOn) "invitation.created.not.sent" else "invitation.created.mail.off")
          }
        }
      case None if sendInvitation && !own =>
        notices += (if (invitable)
                      unlessRetired(outcome(userService.invite(user, updated, contest, None, comment = comment),
                        tx.read(implicit s => userService.linkWordingOf(updated)).text("invitation.sent.role.given")))
                    else Messages("invitation.not.possible"))
      case None if emailChange.exists(_.changed) && invitable && !usablePassword =>
        notices += Messages(if (mailOn) "invitation.not.mailed" else "invitation.not.mailed.mail.off")
      case None =>
    }

    // another account's password, last: refused meanwhile, that refusal is the response
    val passwordRefusedNow = setOthersPassword.flatMap(set => set(otherFieldsChanged).left.toOption)
    if (passwordRefusedNow.nonEmpty) return passwordRefusedNow.get
    if (setOthersPassword.nonEmpty) notices +=
      Messages(if (mailOn) "password.set.by.admin.done" else "password.set.by.admin.done.mail.off")

    val notice = notices.result().mkString(" ")
    // one's own profile with a notice (an email change's link sent) shows it there, still
    // with the page it was opened from; without one, back to that page
    val back = if (own) UserController.requestReturnTo(request) else None
    val result = if (own && notice.nonEmpty) {
      Redirect(routes.UserController.editUser(userId, None, back))
    } else if (back.nonEmpty) {
      Redirect(back.get)
    } else if (user.hasAnyRole(User.ADMIN_ROLES)) {
      Redirect(routes.UserController.users(editedUser.contestId))
    } else {
      Redirect(routes.LoginController.index)
    }
    val withNotice =
      if (notice.isEmpty) result else result.flashing((if (own) "account-notice" else "users-added") -> notice)
    val lang = for (lang <- formUser.lang; if own)
      yield lang

    // the own profile's theme only (another user's form has none); a value that is not
    // one of the three changes nothing
    val theme = formUser.theme.flatMap(Theme.find).filter(_ => own)
    for (t <- theme) tx.autoCommit(implicit s => User.updateTheme(userId, t))
    // the own profile's colour set, the same way: `contest` clears it; no cookie, the next page writes it
    // (modules.StyleCookieFilter)
    for (choice <- formUser.style.flatMap(Style.choice).filter(_ => own))
      tx.autoCommit(implicit s => User.updateStyle(userId, choice))

    // the own new password: this session goes on with the account's new version
    val withVersion = newVersion.filter(_ => own).fold(withNotice)(v =>
      withNotice.addingToSession(Secured.AuthVersion -> v.toString))
    val withLang = lang.fold(withVersion)(l => withVersion.withLang(Lang(l)))
    theme.fold(withLang)(themeCookies.set(withLang, _))
  }

  /** Dismisses the own notices of adds from search ([[services.AccountNotices]]) in this browser,
    * up to the newest shown (`upTo`, a change id, never above the newest the account has): a POST
    * of the own profile's form with the CSRF token; back to the profile. Its cookie is `Secure`
    * when the session cookie is, as the theme's ([[ThemeCookies]]).
    */
  def dismissNotices(): EssentialAction = withAuth(_ => true) { user => implicit request =>
    val upTo = request.body.asFormUrlEncoded.flatMap(_.get("upTo")).flatMap(_.headOption).flatMap(_.toLongOption)
    val newest =
      tx.read(implicit s => AccountNotices.pending(user.getId, 0L)).headOption.map(_.changeId).getOrElse(0L)
    NoticeCookies.dismissed(Redirect(routes.UserController.editUser(user.getId)), user.getId,
      upTo.fold(newest)(math.min(_, newest)), secure = themeCookies.secure)
  }

  /** The navbar's colour mode switch (logged.scala.html): a POST with the CSRF token
    * that stores light, dark or auto in the signed-in user's own row and in the theme
    * cookie, then goes back to `returnTo`, a local path ([[Secured.safeLocalPath]]), else
    * the start page. Any signed-in user, root or without a contest too; the session's
    * contest stays as it is. Another value changes nothing.
    */
  def setTheme(): EssentialAction = withAuth(_ => true) { user => request =>
    val form = request.body.asFormUrlEncoded.getOrElse(Map.empty)
    def field(name: String) = form.get(name).flatMap(_.headOption)
    val back = Redirect(Secured.safeLocalPath(field("returnTo")).getOrElse(routes.LoginController.index.url))
    field("theme").flatMap(Theme.find).fold(back) { theme =>
      tx.autoCommit(implicit s => User.updateTheme(user.getId, theme))
      themeCookies.set(back, theme)
    }
  }

  /** The user's colour set (docs/plans/2026-12-10-contest-themes.md, D1): a POST with the CSRF
    * token that stores `codex`, `spring` or `autumn` in the signed-in user's own row, or clears it
    * for `contest` ("As the contest"), then goes back to `returnTo`, a local path
    * ([[Secured.safeLocalPath]]), else the start page. Any signed-in user, root or without a contest
    * too; the session's contest stays as it is. Another value changes nothing. It writes no cookie:
    * the page it goes back to shows the set and writes the `style` cookie if it changed
    * ([[modules.StyleCookieFilter]]).
    */
  def setStyle(): EssentialAction = withAuth(_ => true) { user => implicit request =>
    // a form that doesn't bind is as no fields: the choice stays, the start page
    val (choice, returnTo) = UserController.styleForm.bindFromRequest().fold(_ => (None, None), identity)
    choice.foreach(c => tx.autoCommit(implicit s => User.updateStyle(user.getId, c)))
    Redirect(Secured.safeLocalPath(returnTo).getOrElse(routes.LoginController.index.url))
  }

  /** How the user's tile galleries load their files (docs/plans/2026-11-19-own-gallery-tiles.md §3.6, Q20): a POST with
    * the CSRF token from a gallery's Loading files menu (in the pager's group) that stores `pages` or `continuous` in the signed-in user's own row, then
    * goes back to `returnTo`, a local path ([[Secured.safeLocalPath]]), else the start page. Any signed-in user, root or
    * without a contest too; the session's contest stays as it is. Another value, or none, changes nothing; no field
    * names the account, so a request can change no other account's.
    */
  def setTileLoading(): EssentialAction = withAuth(_ => true) { user => implicit request =>
    val (loading, returnTo) = UserController.tileLoadingForm.bindFromRequest().fold(_ => (None, None), identity)
    loading.foreach(l => tx.autoCommit(implicit s => User.updateTileLoading(user.getId, l)))
    Redirect(Secured.safeLocalPath(returnTo).getOrElse(routes.LoginController.index.url))
  }

  /** A trial switched on or off ([[FeatureFlag]], the own-gallery plan's G-5 (d), decided 2026-12-26): a POST with the
    * CSRF token from a gallery's File display menu that stores the flag in the signed-in root account's own row, then
    * goes back to `returnTo`, a local path ([[Secured.safeLocalPath]]), else the start page. Root only (anyone else is
    * refused before the form is read); the session's contest stays as it is. Another flag's value, or none, changes
    * nothing; no field names the account, so a request can change no other account's.
    */
  def setFeatureFlag(): EssentialAction = withAuth(rolePermission(Set(User.ROOT_ROLE))) { user => implicit request =>
    val (flag, on, returnTo) = UserController.featureFlagForm.bindFromRequest().fold(_ => (None, false, None), identity)
    flag.foreach(f => tx.write(implicit s => User.setFeatureFlag(user.getId, f, on)))
    Redirect(Secured.safeLocalPath(returnTo).getOrElse(routes.LoginController.index.url))
  }

  /** Runs `f` on `contestIdParam`, else the user's current contest; without either (a root
    * user, who needs no contest), shows the contests to pick one from.
    */
  private def withContestId(user: User, contestIdParam: Option[Long])(f: Long => Result): Result =
    contestIdParam.orElse(user.currentContest).fold(Redirect(routes.ContestController.list()))(f)

  /** The flash message for people added to a contest: how many got a new account, how many
    * joined it with the account they had (and of those, how many have no password yet: the role is
    * theirs, an invitation only sets the password), and how many were in it already; how many were
    * invited (the role given once they accept); the invitations that could not be mailed, and those
    * not mailed because no mail was asked for ("Send an invitation email" unticked).
    */
  private def addedMessage(added: Seq[UserService.Added])(implicit messages: Messages): String = {
    import UserService._
    // an invitation the account's retirement prevented (Mail.Retired) is not one
    val invited = added.count { case Invited(_, m) => m != Mail.Retired; case _ => false }
    // an unverified wiki account: to confirm in the add row (A-3), or, naming no account this admin
    // may confirm (a root account's), to add by email
    val unverifiedWiki = added.collect { case w: WikiAccountUnverified => w }
    val toConfirm = unverifiedWiki.count(_.matches.nonEmpty)
    val byEmailOnly = unverifiedWiki.size - toConfirm
    val noEmail = added.count(_.isInstanceOf[NoEmailToInvite])
    val inJoin = added.count(_.isInstanceOf[InJoin])
    def mailOf(a: Added): Option[Mail] = a match {
      case NewAccount(_, mail)    => Some(mail)
      case Invited(_, mail)       => Some(mail)
      case JoinedContest(_, mail) => Some(mail)
      case _                      => None
    }
    // joined with the role, but no password yet: an invitation only sets one (one this admin may
    // not send is counted by users.invitations.not.possible, which says to ask root)
    val noPassword = added.count {
      case JoinedContest(_, m) => m == Mail.NotAsked || m == Mail.Sent || m == Mail.Failed
      case _                   => false
    }
    // retired between joining and its password invitation (A-4): counted as retired, not joined
    val joined = added.count {
      case JoinedContest(_, m) => m != Mail.Retired
      case _                   => false
    }
    val notSent = added.count(a => mailOf(a).contains(Mail.Failed))
    val notAsked = added.count(a => mailOf(a).contains(Mail.NotAsked))
    val notPossible = added.count(a => mailOf(a).contains(Mail.NotPossible))
    val retired = added.count(a => mailOf(a).contains(Mail.Retired))
    (Seq(messages("users.added",
      added.count(_.isInstanceOf[NewAccount]),
      joined,
      added.count(_.isInstanceOf[AlreadyMember]))) ++
      (if (noPassword > 0) Seq(messages("users.joined.no.password", noPassword)) else Nil) ++
      (if (invited > 0) Seq(messages("users.invited", invited)) else Nil) ++
      (if (toConfirm > 0) Seq(messages("users.not.added.wiki.confirm", toConfirm)) else Nil) ++
      (if (byEmailOnly > 0) Seq(messages("users.not.added.wiki.unverified", byEmailOnly)) else Nil) ++
      (if (noEmail > 0) Seq(messages("users.not.added.no.email", noEmail)) else Nil) ++
      (if (inJoin > 0) Seq(messages("users.not.added.joining", inJoin)) else Nil) ++
      (if (notSent > 0) Seq(messages("users.invitations.not.sent", notSent)) else Nil) ++
      (if (notAsked > 0) Seq(
         messages(if (mailOn) "users.invitations.not.mailed" else "users.invitations.not.mailed.mail.off", notAsked))
       else Nil) ++
      (if (notPossible > 0) Seq(messages("users.invitations.not.possible", notPossible)) else Nil) ++
      (if (retired > 0) Seq(messages("users.invitations.account.retired", retired)) else Nil)).mkString(" ")
  }

  def showImportUsers(contestIdParam: Option[Long]): EssentialAction =
    withAuth(accountAdminPermission(contestIdParam)) {
      user => implicit request =>
        withContestId(user, contestIdParam) { contestId =>
          // after an import that didn't add every line (post/redirect/get): its result, once
          request.flash.get(UserController.ImportResultKey) match {
            case None      => Ok(views.html.importUsers(user, importUsersForm, contestId, mailOn = mailOn))
            case Some(key) =>
              val summary = request.flash.get("users-added")
              ImportResults.take(key, user.getId, contestId).fold {
                // gone (a restart, or read already): how many lines it had, from the flash
                val lost = request.flash.get(UserController.ImportResultCount).flatMap(_.toIntOption).getOrElse(0)
                Ok(views.html.importUsers(user, importUsersForm, contestId, mailOn = mailOn, result = summary,
                  lost = lost))
              } { r =>
                Ok(views.html.importUsers(user,
                  importUsersForm.fill((r.problems.map(_.entryText).mkString("\n"), r.role, r.sendInvitation)),
                  contestId, mailOn, r.problems, summary, notListed = r.notListed))
              }
          }
        }
    }

  def importUsers(contestIdParam: Option[Long] = None): EssentialAction =
    // a database round trip or more per line: off Play's default dispatcher
    withAuthOn(blocking)(accountAdminPermission(contestIdParam)) {
      user => implicit request =>
        withContestId(user, contestIdParam) { contestId =>
          importUsersForm
            .bindFromRequest()
            .fold(
              formWithErrors => // binding failure, you retrieve the form containing errors,
                BadRequest(
                  views.html.importUsers(user, formWithErrors, contestId, mailOn = mailOn)),
              { case (formUsers, role, sendInvitation) =>
                val contest = ContestJuryJdbc.findById(contestId)
                // each person with the line (1-based) the admin typed them on
                val parsed = UserController.importEntries(formUsers).map { case (line, pu) =>
                  line -> pu.copy(lang = user.lang, contestId = Some(contestId))
                }

                // One at a time, each in its own transactions (UserService.addToContest): a line
                // that fails rolls back only its own step, never another line's, and the lines
                // before and after it are added as usual. A failure after the line's account was
                // created (in its invitation) leaves the account, which the users page then lists
                // (a retry finds it a member: its invitation is sent from there); no mail goes out
                // for a failed line (the invitation's mail is its last step, UserService.invite).
                val (added, problems) =
                  parsed.foldLeft((Vector.empty[UserService.Added], Vector.empty[UserController.ImportProblem])) {
                    // a name or an email longer than its column: the admin's to correct, nothing written
                    case ((done, problems), (line, pu)) if UserController.tooLong(pu).isDefined =>
                      (done, problems :+ UserController.ImportProblem(line, pu, None, UserController.tooLong(pu)))
                    case ((done, problems), (line, pu)) =>
                      Try(userService.addToContest(user, pu.copy(roles = Set(role)), contest, sendInvitation)) match {
                        case Success(a)                                 => (done :+ a, problems)
                        case Failure(_: UserService.InvalidWikiAccount) =>
                          (done, problems :+ UserController.ImportProblem(line, pu, None))
                        case Failure(e) =>
                          // as ErrorHandler's: the reference the admin is shown, on the log line;
                          // with the classes and stacks of the exception and its causes, not their
                          // messages, which can carry the line's email or SQL values (R220-1)
                          val reference = Secured.newReference()
                          Logger("security.account").error(
                            s"user_import_line_failed ref=$reference " +
                              s"line=$line byAccountId=${user.getId} contestId=$contestId error=${e.getClass.getName}" +
                              LogSafe.causesField(e),
                            LogSafe.withoutMessages(e))
                          (done, problems :+ UserController.ImportProblem(line, pu, Some(reference)))
                      }
                  }
                val message = addedMessage(added)

                if (problems.isEmpty)
                  Redirect(routes.UserController.users(Some(contestId)))
                    .flashing("users-added" -> message)
                else {
                  // the import page (post/redirect/get: a reload imports nothing again), with what
                  // was added, each line not added with why (and an error's reference), and the
                  // form with only those people, to import again ([[ImportResults]])
                  val key = ImportResults.put(user.getId, contestId, ImportResults.Result(problems, role, sendInvitation))
                  // rows of an unverified wiki account: confirmed one by one in the add row (A-3)
                  val toConfirm = added.exists {
                    case w: UserService.WikiAccountUnverified => w.matches.nonEmpty
                    case _                                    => false
                  }
                  Redirect(routes.UserController.showImportUsers(Some(contestId))).flashing(Seq(
                    "users-added" -> message, UserController.ImportResultKey -> key,
                    UserController.ImportResultCount -> problems.size.toString) ++
                    (if (toConfirm) Seq(UserController.WikiConfirmFlash -> "1") else Nil): _*)
                }
              }
            )
        }
    }

  def editGreeting(contestIdParam: Option[Long],
      substituteJurors: Boolean = true): EssentialAction =
    withAuth(contestPermission(User.ADMIN_ROLES, contestIdParam, derived = true)) {
      user => implicit request =>
        // the contest and its members in one read
        val read = tx.read { implicit s =>
          for (contestId <- contestIdParam.orElse(user.currentContest);
            contest <- ContestJuryJdbc.findById(contestId))
            yield (contestId, contest, if (substituteJurors) User.findByContest(contestId) else Nil)
        }
        (for ((contestId, contest, members) <- read) yield {

          val greeting = userService.getGreeting(contest)

          val recipient = new User(fullname = "Recipient Full Name",
            email = "Recipient email",
            id = None,
            contestId = contest.id)

          val substitution = if (substituteJurors) {
            members.map { recipient =>
              userService.fillGreeting(
                greeting.text.get,
                contest,
                user,
                recipient.copy(password = Some("***PASSWORD***")))
            }
          } else {
            Seq.empty
          }

          Ok(
            views.html.greetingTemplate(
              user,
              greetingTemplateForm.fill(greeting),
              contestId,
              userService.variables(contest, user, recipient),
              substitution,
              mailOn = mailOn
            ))
        }).getOrElse(Redirect(routes.LoginController.index))
    }

  def saveGreeting(contestIdParam: Option[Long] = None): EssentialAction =
    withAuth(contestPermission(User.ADMIN_ROLES, contestIdParam, derived = true)) {
      user => implicit request =>
        withContestId(user, contestIdParam) { contestId =>
          greetingTemplateForm
            .bindFromRequest()
            .fold(
              formWithErrors => // binding failure, you retrieve the form containing errors,
                BadRequest(
                  views.html.importUsers(user, importUsersForm, contestId, mailOn = mailOn)),
              formGreeting => {

                tx.autoCommit(implicit s => ContestJuryJdbc.updateGreeting(contestId, formGreeting))
                Redirect(routes.UserController.users(Some(contestId)))
              }
            )
        }
    }

  /** A user added by wiki account only has no email: the email is optional, but a user needs
    * an email or a wiki account.
    */
  val editUserForm = Form(
    mapping(
      "id" -> longNumber,
      // at most users.fullname's length (V2): a longer name is a field error
      "fullname" -> nonEmptyText.verifying(ColumnLength(User.FullnameMaxLength)),
      // as pasted from a spreadsheet or messenger: without surrounding spaces, tabs or
      // non-breaking spaces ([[LoginText.clean]]), before the email is checked
      "wikiAccount" -> optional(text).transform[Option[String]](_.map(LoginText.clean).filter(_.nonEmpty), identity),
      // at most users.email's length (V2), as typed (an address the check takes is ASCII: its cleaned form is no
      // longer), before the transform, so the input gets its maxlength
      "email" -> text.verifying(ColumnLength(User.EmailMaxLength)).transform[String](LoginText.clean, identity)
        .verifying(Constraint[String]("constraint.email") { e =>
          if (e.trim.isEmpty) Valid else Constraints.emailAddress()(e)
        }),
      // a new password: not blank, at most 72 bytes (bcrypt's limit)
      "password" -> optional(text.verifying(Passwords.newPassword)),
      // exactly one contest role, never root ([[User.mayAssignRoles]]); no trimming, case
      // folding or lists. Empty or absent: no role given
      "roles" -> optional(text.verifying("error.invalid", User.isContestRole(_))),
      "contest" -> optional(longNumber),
      "lang" -> optional(text),
      // light, dark or auto; any other value is dropped (no change, or none for a new user)
      "theme" -> optional(text).transform[Option[String]](_.flatMap(Theme.find).map(_.value), identity),
      // the own profile's Colours: codex, spring, autumn, or contest for "As the contest"; any other value is
      // dropped (no change)
      "style" -> optional(text).transform[Option[String]](_.filter(Style.choice(_).nonEmpty), identity),
      // the account's root flag (users.is_root), not a contest role: the edit page's checkbox
      // for root, with a hidden "false" after it and the shown state, rootWas ([[rootFields]]);
      // absent: no change
      "root" -> optional(boolean)
    )(User.applyEdit)(User.unapplyEdit)
      .verifying("user.email.or.wiki.account",
        u => u.email.trim.nonEmpty || u.wikiAccount.exists(_.trim.nonEmpty))
  )

  /** "Import users": the people, the role they join the contest with (jury by default; one of
    * [[User.IMPORT_ROLES]]), and whether invitations are mailed ("Send an invitation email",
    * unticked by default).
    */
  val importUsersForm: Form[(String, String, Boolean)] = Form(
    tuple(
      "userstoimport" -> nonEmptyText,
      "role" -> default(text, User.JURY_ROLE).verifying("error.invalid", User.IMPORT_ROLES.contains(_)),
      "sendInvitation" -> default(boolean, false)
    )
  )

  val greetingTemplateForm = Form(
    mapping(
      "greetingtemplate" -> optional(text),
      "use" -> boolean
    )(Greeting.apply)(v => Some(Tuple.fromProductTyped(v)))
  )

  /** Makes `contestId`, one of the user's contests, the session's current contest: a POST
    * with the CSRF token (the navbar's contest menu), never a link another site could open.
    */
  def switchContest(contestId: Long): EssentialAction = withAuth(_ => true) { user => request =>
    // a real membership that opens the contest, or a contest the user's series grants reach
    // (contest series plan §3.3, Secured.maySwitchTo)
    if (Secured.maySwitchTo(user, contestId)) {
      val newSession = request.session + (Secured.CurrentContestId -> contestId.toString)
      Redirect(routes.LoginController.index).withSession(newSession)
    } else {
      onUnAuthorized(user, request, Secured.Denial.contest(Some(contestId), Secured.ViewerRoles))
    }
  }

  /** An old link to switch the contest (or a page cached from before it was a POST): the
    * start page, the contest unchanged.
    */
  def switchContestLink(contestId: Long): Action[AnyContent] = Action {
    Redirect(routes.LoginController.index)
  }

  /** Root's "reset password" (P7): mails the account a link that sets a new password
    * ([[UserService.sendPasswordLink]]). The old password works until the link is used; nobody
    * but the email's owner sees the new one. Root only; contest admins re-send an invitation
    * to an unverified member of their contest instead ([[reinvite]]), which does the same.
    */
  def resetPassword(id: Long): EssentialAction =
    // sends mail (SMTP blocks): off Play's default dispatcher
    withAuthOn(blocking)(rolePermission(Set(User.ROOT_ROLE))) { user => implicit request =>
      User.findById(id).filter(_.deletedAt.isEmpty).fold[Result](
        NotFound(views.html.errorPage(Some(user), "error.title", "error.user.not.found"))
      ) { found =>
        // B1: the account may be about to change hands. Once its link is mailed, its identities
        // are unlinked (its holder re-links after accepting) and the sessions they may have
        // signed in end with them. Without a mailed link nothing changes: an account without an
        // email (a wiki-only one, whose identity is its only way in) or a failed mail keeps its
        // sign-in methods, and root can try again.
        val (message, version) =
          if (found.emailLo.isEmpty) ("password.link.no.email", None)
          else if (!mailOn) ("password.link.mail.off", None)
          else userService.sendPasswordLink(user, found) match {
            case Right(true)  => ("password.link.sent", unlinkIdentities(user, id))
            case Right(false) => ("password.link.not.sent", None)
            case Left(_)      => (UserController.switchedOffKey(found, mailOn), None)
          }
        val result = Redirect(routes.UserController.editUser(id)).flashing("password-reset" -> Messages(message))
        // root's own account: this session keeps the new version, as an own unlink's does
        version.fold(result)(v => result.addingToSession(Secured.AuthVersion -> v.toString))
      }
    }

  /** Root's "end sessions" of an account (S3; a POST with the CSRF token, from its edit page):
    * its session version goes up, so every session of it ends (root's own too, if it is root's
    * account). API tokens stay: root revokes them on the account's tokens page.
    */
  def endSessions(id: Long): EssentialAction =
    withAuth(rolePermission(Set(User.ROOT_ROLE))) { user => implicit request =>
      User.findById(id).filter(_.deletedAt.isEmpty).flatMap(_ => tx.localTx(implicit s => User.endSessionsIn(id)))
        .fold[Result](
          NotFound(views.html.errorPage(Some(user), "error.title", "error.user.not.found"))
        ) { _ =>
          Logger("security.account").info(s"sessions_ended accountId=$id byAccountId=${user.getId}")
          tx.autoCommit(implicit s => AccountChangeLog.record(user, id, None, AccountChangeJdbc.SessionsEnded))
          Redirect(routes.UserController.editUser(id)).flashing("sessions-ended" -> Messages("sessions.ended"))
        }
    }

  /** Cancels the account's unused invitations into the contest (L4): an admin of that contest
    * (root too). Nothing to cancel is not found.
    */
  def cancelInvitation(id: Long, contestId: Long): EssentialAction =
    withAuth(accountAdminPermission(Some(contestId))) { user => implicit request =>
      val cancelled = tx.localTx { implicit session =>
        // the account's row first, then its links: the order of a link's acceptance and of
        // UserService.invite (the log entry's foreign key would take the row after the links)
        val _ = User.lockRow(id)
        val n = AccountTokenJdbc.revokeInvitations(id, contestId)
        if (n > 0) AccountChangeLog.record(user, id, Some(contestId), AccountChangeJdbc.InvitationCancelled)
        n
      }
      if (cancelled == 0)
        NotFound(views.html.errorPage(Some(user), "error.title", "error.user.not.found"))
      else {
        Logger("security.account").info(
          s"invitation_cancelled accountId=$id byAccountId=${user.getId} contestId=$contestId")
        Redirect(routes.UserController.users(Some(contestId))).flashing("users-added" -> Messages("invitation.cancelled"))
      }
    }

  /** The confirm page of removing a person from the contest (the remove-member plan, step 2;
    * [[services.MembershipRemoval]]): what the removal does, or why it can't be done, with the
    * person's role and their rounds, votes and comments in the contest. Only reads. Root, an admin
    * of the contest or a series admin whose reach includes it; anyone else gets the denial, also
    * one the service finds no longer administers it as stored now. A person who is neither a member
    * nor invited, or a retired account, is not found.
    */
  def removeFromContestPage(id: Long, contestId: Long): EssentialAction =
    withAuthOn(blocking)(accountAdminPermission(Some(contestId))) { user => implicit request =>
      val actor = Secured.inContest(user, contestId)
      tx.read { implicit s =>
        (ContestJuryJdbc.findById(contestId), MembershipRemoval.preview(actor, id, contestId))
      } match {
        case (Some(_), Some(preview)) if preview.refusal.contains(MembershipRemoval.NotAllowed) =>
          removalDenied(user, request, id, contestId)
        case (Some(contest), Some(preview)) => Ok(views.html.removeMember(actor, contest, contestId, preview))
        case _ => NotFound(views.html.errorPage(Some(user), "error.title", "error.user.not.found"))
      }
    }

  /** The removal's denial when the service finds the actor no longer administers the contest: the
    * denial page with its logged reference (`security.authz`), as the permission's own.
    */
  private def removalDenied(user: User, request: RequestHeader, id: Long, contestId: Long): Result =
    onUnAuthorized(user, request,
      Secured.Denial(Some(contestId), Some(s"account:$id"), Set(User.ADMIN_ROLE),
        Some(MembershipRemoval.NotAllowed.reason)))

  /** Removes the person from the contest (a POST with the CSRF token, from the confirm page):
    * everything is decided again in [[services.MembershipRemoval.remove]], under the account's
    * lock. Done: back to the users page with a flash (one's own removal: to the start page, since
    * the contest no longer opens). Refused: the confirm page again with the reason (409); the
    * actor no longer an admin as stored now, the denial page (403); gone, a 404, unless the form was
    * sent twice: no membership and a `membership_removed` row of the account in the contest, the
    * users page with the same flash. The check runs as the user in that contest; a POST never
    * switches the session's contest. On the blocking dispatcher: it may wait for the person's
    * row lock (db §5.6).
    */
  def removeFromContest(id: Long, contestId: Long): EssentialAction =
    withAuthOn(blocking)(accountAdminPermission(Some(contestId))) { user => implicit request =>
      val actor = Secured.inContest(user, contestId)
      def notFound = NotFound(views.html.errorPage(Some(user), "error.title", "error.user.not.found"))
      def removed = {
        val name = User.findById(id).map(UserController.shownName).getOrElse(s"#$id")
        if (actor.id.contains(id)) Redirect(routes.LoginController.index)
        else Redirect(routes.UserController.users(Some(contestId)))
          .flashing(UserController.MemberRemovedFlash -> Messages("member.removed", name))
      }
      ContestJuryJdbc.findById(contestId).fold(notFound) { contest =>
        MembershipRemoval.remove(actor, id, contestId) match {
          case Right(_) => removed
          // sent twice: the first one removed them (a read of its own, after the removal's transaction)
          case Left(MembershipRemoval.Gone) =>
            val removedBefore = tx.read { implicit s =>
              UserContestJdbc.find(id, contestId).isEmpty &&
                AccountChangeJdbc.findByUser(id, Some(contestId), 50).exists(
                  _.field == AccountChangeJdbc.MembershipRemoved)
            }
            if (removedBefore) removed else notFound
          case Left(MembershipRemoval.NotAllowed) => removalDenied(user, request, id, contestId)
          case Left(refusal)                      =>
            // the page again with the refusal: a read of its own, after the removal's transaction
            tx.read(implicit s => MembershipRemoval.preview(actor, id, contestId)).fold(notFound)(p =>
              Conflict(views.html.removeMember(actor, contest, contestId, p.copy(refusal = Some(refusal)))))
        }
      }
    }

  /** Sends a member (or a pending invitee) of the contest a new invitation: an admin of that
    * contest (root too), for an account whose email is unverified or whose password signs nobody in
    * ([[PasswordUse.usable]]); never a root account, nor one without an email. A
    * person not in the contest, or invited into it, is not found.
    */
  def reinvite(id: Long, contestId: Long): EssentialAction =
    withAuthOn(blocking)(accountAdminPermission(Some(contestId))) { user => implicit request =>
      // the account, the contest and whether an invitation is possible, in one read
      tx.read { implicit s =>
        val inContest = User.findInContest(id, contestId).orElse {
          val pending = AccountTokenJdbc.findByUser(id)
            .exists(t => t.live && t.purpose == AccountTokenJdbc.Invitation && t.contestId.contains(contestId))
          if (pending) User.findById(id) else None
        }.filter(_.deletedAt.isEmpty)
        for (account <- inContest; contest <- ContestJuryJdbc.findById(contestId)) yield {
          // a verified account without a password (none set yet) may still need its invitation
          // nor one with a password it may use: a retired legacy one (P8) needs the invitation to set one, one
          // switched off to sign in with Google or Wikimedia
          // nor one that would hand an account with a password to an address an admin set, unless
          // this admin may hand it a set-password link ([[UserService.invitationRefused]])
          // a protected account (a series admin, contest series plan §3.3) is invited by root only
          val notPossible = account.isRoot || !user.hasRole(User.ROOT_ROLE) && User.isProtectedTarget(account) ||
            account.emailVerified && passwords.usable(account) || account.emailLo.isEmpty ||
            userService.invitationRefused(user, account)
          (account, contest, notPossible)
        }
      } match {
        case Some((_, _, true)) =>
          BadRequest(views.html.errorPage(Some(user), "error.title", "invitation.not.possible"))
        // nothing made or revoked: the row has a link to share instead
        case Some((_, _, false)) if !mailOn =>
          Redirect(routes.UserController.users(Some(contestId)))
            .flashing("users-added" -> Messages("invitation.mail.off"))
        case Some((account, contest, false)) =>
          val sent = userService.reinvite(user, account, contest)
          Redirect(routes.UserController.users(Some(contestId)))
            .flashing("users-added" -> Messages(if (sent) "invitation.sent" else "invitation.not.sent"))
        case None => NotFound(views.html.errorPage(Some(user), "error.title", "error.user.not.found"))
      }
    }

  /** "Create a link to share" on a member's or a pending invitee's invitation into the contest
    * (a POST with the CSRF token, from the users page): a new invitation link, shown once on
    * the response to copy and pass on, never mailed, stored, logged or put in the session
    * ([[ShareLinkService]]). Root, or an admin of the contest for an account that is theirs
    * alone ([[ShareLinkService.refusal]]); the check runs as the user in that contest, never
    * switching the session's.
    */
  def shareInvitation(id: Long, contestId: Long): EssentialAction =
    withAuth(accountAdminPermission(Some(contestId))) { user => implicit request =>
      shareLink(user, id, AccountTokenJdbc.Invitation, Some(contestId))
    }

  /** "Create a link to share" on an account's edit page: a password link as root's mailed
    * reset, shown once ([[shareInvitation]]'s rules). An admin acts in `contestId`, else in
    * their current contest; root in `contestId` if given, else in none.
    */
  def sharePasswordLink(id: Long, contestId: Option[Long] = None): EssentialAction =
    withAuth(accountAdminPermission(contestId)) { user => implicit request =>
      val inContest = if (user.hasRole(User.ROOT_ROLE)) contestId else contestId.orElse(user.contestId)
      shareLink(user, id, AccountTokenJdbc.PasswordReset, inContest)
    }

  private def shareLink(user: User, id: Long, purpose: String, contestId: Option[Long])(implicit
      request: Request[AnyContent]
  ): Result =
    ShareLinkService.create(user, id, purpose, contestId, oauthSettings.wikimediaConfigured, passwords) match {
      case Right((link, token, account)) =>
        val back =
          if (purpose == AccountTokenJdbc.Invitation) routes.UserController.users(contestId).url
          else routes.UserController.editUser(id, contestId).url
        val wording = tx.read(implicit s => userService.linkWordingOf(account))
        // the link in this response only: never cached, never sent on as a referrer
        Ok(views.html.shareLink(user, account, userService.invitationUrl(token), link, wording, back, contestId))
          .withHeaders(CACHE_CONTROL -> "no-store", "Referrer-Policy" -> "no-referrer")
      case Left(refused) if refused.forbidden =>
        onUnAuthorized(user, request,
          Secured.Denial(contestId, Some(s"account:$id"), Set(User.ADMIN_ROLE), Some(refused.reason)))
      case Left(ShareLinkService.NotNeeded) =>
        BadRequest(views.html.errorPage(Some(user), "error.title", "invitation.not.possible"))
      case Left(ShareLinkService.PasswordsOff) =>
        val target = tx.read(implicit s => User.findById(id))
        BadRequest(views.html.errorPage(Some(user), "error.title",
          target.fold("password.switched.off")(UserController.switchedOffKey(_, mailOn))))
      case Left(ShareLinkService.NoLogin) =>
        BadRequest(views.html.errorPage(Some(user), "error.title", "share.link.no.login"))
      case Left(ShareLinkService.SignsInWithWikimedia) =>
        BadRequest(views.html.errorPage(Some(user), "error.title", "share.link.wikimedia"))
      case Left(_) => NotFound(views.html.errorPage(Some(user), "error.title", "error.user.not.found"))
    }
}

object UserController {

  /** Why root isn't given to `account` ([[User.rootUnproven]]), and what to do first: without an email there is
    * nothing to send a link to.
    */
  private def rootUnprovenKey(account: User, mailOn: Boolean): String =
    if (!mailOn) "root.needs.verified.email.mail.off"
    else if (account.emailLo.isEmpty) "root.needs.verified.email.no.email" else "root.needs.verified.email"

  /** Why another account gets no password, passwords switched off for it, and what to do instead: root, never invited
    * into a contest, signs in with a linked account.
    */
  def switchedOffKey(account: User, mailOn: Boolean): String =
    if (account.isRoot) "password.switched.off.root"
    else if (mailOn) "password.switched.off"
    else "password.switched.off.mail.off"

  /** Why one's own new password isn't taken, passwords switched off for the account. */
  private val OwnPasswordOff = "password.own.switched.off"

  /** What a save of the edit form changes, from the form and the account as read: plain values. */
  private final case class SaveChanges(own: Boolean, userId: Long, wikiChanged: Boolean,
      newWiki: Either[String, Option[String]], emailChanged: Boolean, accountChanged: Boolean)

  private def changesOf(user: User, editedUser: User, formUser: User): SaveChanges = {
    val own = editedUser.id == user.id
    // both sides cleaned as the form cleans: a stored name with a pasted space is not a change
    def wikiAccount(u: User) = u.wikiAccount.map(LoginText.clean).filter(_.nonEmpty)
    val wikiChanged = wikiAccount(formUser) != wikiAccount(editedUser)
    val newWiki = wikiAccount(formUser).fold[Either[String, Option[String]]](Right(None))(User.normalizeWikiAccount)
    // another account's address as stored (lowercased): a change of case only is none
    val emailChanged =
      if (own) formUser.email != editedUser.emailLo else LoginText.email(formUser.email) != editedUser.emailLo
    // another account's password has its own rule (passwordRefusal); one's own, the current password
    val accountChanged =
      formUser.fullname.trim != editedUser.fullname.trim || emailChanged || wikiChanged
    SaveChanges(own, editedUser.getId, wikiChanged, newWiki, emailChanged, accountChanged)
  }

  /** What the edit form's checks read ([[UserController.saveReads]]); `currentHash` and `ownAllowed`, of one's own
    * account only: [[UserController.ownPassword]].
    */
  private final case class SaveReads(passwordRefusal: Option[ShareLinkService.Refusal],
      wikiTakenBy: Option[(String, Seq[User])], newRole: Option[String], contest: Option[ContestJury],
      mayEdit: Boolean, emailTaken: Boolean, currentHash: Option[String], ownAllowed: Boolean, rootUnproven: Boolean)

  /** What saving the edit form of `account` does ([[UserController.editSave]]): the account as saved, root's change of
    * it, and why it is refused ([[EditRefusal]]) or what [[UserController.updateUser]] checks with.
    */
  private final case class EditSave(account: User, saved: User, rootChange: Option[Boolean],
      outcome: Either[EditRefusal, SaveReads])

  /** Why [[UserController.editSave]] refuses a save before reading its checks: `key`, the message key (the denial's
    * reason for [[EditRefusal.RootChange]]).
    */
  private sealed abstract class EditRefusal(val key: String)

  private object EditRefusal {

    /** Another account's address, changed since the page showed it, edited too: the form again with the stored one. */
    case object EmailChangedMeanwhile extends EditRefusal("user.email.changed.meanwhile")

    /** Root changed by anyone but root (only a crafted request: nobody else's page has the field): denied. */
    case object RootChange extends EditRefusal("root_change")

    /** Root's own root changed: the form with the error. */
    case object RootOwnUnchanged extends EditRefusal("root.own.unchanged")
  }

  /** A page the own profile may send back to after a save: a local path
    * ([[Secured.safeLocalPath]]), not the profile's or another account action's (`/users/...`,
    * no loop), nor signing out or switching the contest, also written with dot segments. None: the save goes where it did
    * before (the users list for an admin, else the start page).
    */
  def profileReturnTo(value: Option[String]): Option[String] =
    Secured.safeLocalPath(value).filterNot { url =>
      // as the router would take it: dot segments resolved, percent-escapes decoded
      // (/./users/edit/1, /%75sers/...); one that doesn't parse is refused
      Try(new URI(url).normalize().getPath).toOption.forall { path =>
        path.startsWith("/users/") || path == "/logout" || path.startsWith("/logout/") ||
          path.startsWith("/switch-contest/")
      }
    }

  /** The request's returnTo for the profile: the query's (the profile page's GET) or the form's
    * (its save, also a refused one), if [[profileReturnTo]] takes it.
    */
  def requestReturnTo(request: Request[_]): Option[String] = {
    val formField = request.body match {
      case body: AnyContent => body.asFormUrlEncoded.flatMap(_.get("returnTo")).flatMap(_.headOption)
      case _                => None
    }
    profileReturnTo(request.getQueryString("returnTo").orElse(formField))
  }

  /** The navbar's profile link's returnTo: the page shown (a GET's, `backHere`), or on the
    * profile itself the one it was opened from.
    */
  def profileLinkReturnTo(request: RequestHeader, backHere: Boolean): Option[String] =
    if (!backHere || request.method != "GET") None
    else if (request.path.startsWith("/users/edit/")) profileReturnTo(request.getQueryString("returnTo"))
    else profileReturnTo(Some(request.uri))

  /** The flash keys of an import's result ([[ImportResults]]): its key, and how many lines it
    * lists (said if the result is gone).
    */
  val ImportResultKey = "import-result"
  val ImportResultCount = "import-result-count"

  /** The users page's flash after a removal from the contest ([[UserController.removeFromContest]]). */
  val MemberRemovedFlash = "member-removed"

  /** "Import users"' people, each with the line (1-based) it is on: [[User.parseList]] line by
    * line (it splits at line ends as well as commas and `|`, so this finds the same people).
    */
  def importEntries(text: String): Seq[(Int, User)] =
    text.split("\n", -1).toSeq.zipWithIndex.flatMap { case (line, i) => User.parseList(line).map(i + 1 -> _) }

  /** An imported person's name or email longer than its column (users.fullname, users.email): the message's key and
    * the column's length.
    */
  final case class ImportTooLong(key: String, max: Int)

  val ImportNameTooLongKey = "users.import.line.name.too.long"
  val ImportEmailTooLongKey = "users.import.line.email.too.long"

  /** Why an imported person can't be saved as parsed: a name or an email longer than its column (counted as
    * [[ColumnLength]] counts). None: it fits.
    */
  def tooLong(person: User): Option[ImportTooLong] =
    if (!ColumnLength.fits(Option(person.fullname).getOrElse(""), User.FullnameMaxLength))
      Some(ImportTooLong(ImportNameTooLongKey, User.FullnameMaxLength))
    else if (!ColumnLength.fits(Option(person.email).getOrElse(""), User.EmailMaxLength))
      Some(ImportTooLong(ImportEmailTooLongKey, User.EmailMaxLength))
    else None

  /** An imported person not added: on `line`, as entered; with the reference of the server log's
    * line for an error (None: an invalid wiki account name, or a name or email too long ([[tooLong]]), the
    * admin's to correct).
    */
  final case class ImportProblem(line: Int, person: User, reference: Option[String],
      tooLong: Option[ImportTooLong] = None) {

    /** The email or the wiki account, as the import read it. */
    def entry: String = Option(person.email).filter(_.nonEmpty).orElse(person.wikiAccount).getOrElse("")

    /** The person as an import line again: `Name <email>` (quoted as needed), the email or the
      * wiki account.
      */
    def entryText: String =
      if (Option(person.email).exists(_.nonEmpty) && person.fullname.nonEmpty)
        Try(new InternetAddress(person.email, person.fullname, "UTF-8").toUnicodeString)
          .getOrElse(person.email)
      else entry
  }

  /** The edit form's fields that are not the account's: "Send an invitation email" (unticked by
    * default) and an optional comment for the account change log.
    */
  final case class EditExtras(sendInvitation: Boolean, comment: Option[String])

  val editExtrasForm: Form[EditExtras] = Form(
    mapping(
      "sendInvitation" -> default(boolean, false),
      // never the search's marker (UserService.SearchComment), which makes a notice for the owner
      "comment" -> optional(text(maxLength = AccountChangeJdbc.CommentMaxLength)
        .verifying("account.change.comment.reserved",
          c => !UserService.isReservedComment(c)))
    )(EditExtras.apply)(v => Some(Tuple.fromProductTyped(v)))
  )

  /** POST /style's fields ([[UserController.setStyle]]): the choice, `Some(Some(set))` for one of the three sets,
    * `Some(None)` for "As the contest" (`contest`, which clears it), `None` for any other value or none (nothing
    * changes); and the page to go back to, checked by the action ([[Secured.safeLocalPath]]).
    */
  val styleForm: Form[(Option[Option[Style]], Option[String])] = Form(
    tuple(
      "style" -> optional(text).transform[Option[Option[Style]]](
        _.flatMap(Style.choice), _.map(_.fold(Style.AsContest)(_.value))),
      "returnTo" -> optional(text)
    )
  )

  /** POST /tile-loading's fields ([[UserController.setTileLoading]]): the choice, one of [[TileLoading.All]]'s values,
    * `None` for any other value or none (nothing changes); and the page to go back to, checked by the action
    * ([[Secured.safeLocalPath]]).
    */
  val tileLoadingForm: Form[(Option[TileLoading], Option[String])] = Form(
    tuple(
      "loading" -> optional(text).transform[Option[TileLoading]](_.flatMap(TileLoading.find), _.map(_.value)),
      "returnTo" -> optional(text)
    )
  )

  /** POST /feature-flag's fields ([[UserController.setFeatureFlag]]): the flag, one of [[FeatureFlag.All]]'s values,
    * `None` for any other value or none (nothing changes); on (`true`) or off (anything else); and the page to go back
    * to, checked by the action ([[Secured.safeLocalPath]]).
    */
  val featureFlagForm: Form[(Option[FeatureFlag], Boolean, Option[String])] = Form(
    tuple(
      "flag" -> optional(text).transform[Option[FeatureFlag]](_.flatMap(FeatureFlag.find), _.map(_.value)),
      "on" -> optional(text).transform[Boolean](_.contains("true"), on => Option.when(on)("true")),
      "returnTo" -> optional(text)
    )
  )

  /** "Add to this contest" on a search result ([[UserController.addExistingAccount]]): the
    * account's id, the role (one of the add row's, [[User.FORM_ROLES]]), "Send an invitation
    * email" and "Tell its owner by email" (both unticked by default), and, from the Edit user
    * panel only, "Retire the account being edited" (its id if ticked; unticked by default, A-4).
    */
  val addExistingForm: Form[(Long, String, Boolean, Boolean, Option[Long])] = Form(
    tuple(
      "accountId" -> longNumber,
      "role" -> nonEmptyText.verifying("error.invalid", User.isContestRole(_)),
      "sendInvitation" -> default(boolean, false),
      "tellOwner" -> default(boolean, false),
      "retireAccountId" -> optional(longNumber)
    )
  )

  /** The confirmation of an add by an unverified wiki account ([[UserController.confirmWikiAccount]],
    * accounts plan A-3): the wiki account typed, the account picked (none: the page again), the
    * role, the two mails (unticked by default) and "This is the person I mean".
    */
  final case class WikiConfirm(wikiAccount: String, accountId: Option[Long], role: String, typedName: Option[String],
      sendInvitation: Boolean, tellOwner: Boolean, confirmed: Boolean)

  val wikiConfirmForm: Form[WikiConfirm] = Form(
    mapping(
      "wikiAccount" -> nonEmptyText(maxLength = 255),
      "accountId" -> optional(longNumber),
      "role" -> nonEmptyText.verifying("error.invalid", User.isContestRole(_)),
      "typedName" -> optional(text.verifying(ColumnLength(User.FullnameMaxLength))),
      "sendInvitation" -> default(boolean, false),
      "tellOwner" -> default(boolean, false),
      "confirmed" -> default(boolean, false)
    )(WikiConfirm.apply)(v => Some(Tuple.fromProductTyped(v)))
  )

  /** The import's flash when rows matched an unverified wiki account: its page links the users
    * page, where each is confirmed in the add row (accounts plan A-3).
    */
  val WikiConfirmFlash = "users-wiki-confirm"

  /** [[Refused]]'s key for one's own save whose session ended meanwhile: no message key, but
    * [[UserController.ownSessionEnded]]'s answer.
    */
  private val SessionEnded = "session_ended"

  /** A save refused inside its transaction (a message key): nothing of it is written. */
  final class Refused(val key: String) extends RuntimeException(key, null, false, false)

  /** Whether the exception is a violation of users.email's unique key (`email`, V2: another
    * account took the address): error 1062 naming that key, not any integrity violation.
    */
  def isDuplicateKey(e: Throwable): Boolean =
    Iterator.iterate(e)(_.getCause).takeWhile(_ != null).take(5).exists {
      case s: SQLException =>
        val text = Option(s.getMessage).getOrElse("")
        s.getErrorCode == 1062 && (text.contains("for key 'email'") || text.contains("for key 'users.email'"))
      case _ => false
    }

  /** Whether a change to `role` waits for an invitation of `account`, whose role in the contest is
    * `held`: an access role for an account that may not take one directly
    * ([[User.mayTakeAccessRole]], O2), unless it holds an access role in the contest already (the
    * maintainer's decision of 2026-12-19): the contest's admins trust that membership, as "Add
    * people from another of your contests" does. A role without access (joined by an email or wiki
    * account nobody proved) vouches for nothing, nor does a role in another contest.
    */
  def roleNeedsInvitation(account: User, held: Option[String], role: String): Boolean =
    User.ACCESS_ROLES.contains(role) && !account.mayTakeAccessRole && !held.exists(User.ACCESS_ROLES.contains)

  /** Whether a role write of `role` for `account` in the contest the edit form shows is allowed by
    * the series rule (contest series plan §3.3, "The role writes"; the maintainer kept it on
    * 2026-11-24 rather than the security review's root-only rule): when the account holds an
    * unrevoked grant on the contest's series, no one but root adds it as a Juror there, or removes
    * or downgrades its Admin row. Elsewhere its roles change as any member's. Checked before the
    * save and again under the account's row lock ([[updateAccount]]).
    */
  def seriesRoleWriteAllowed(actor: User, account: User, role: String)(implicit session: DBSession): Boolean =
    actor.hasRole(User.ROOT_ROLE) || account.contestId.forall { contestId =>
      val touches = role == User.JURY_ROLE || account.contestRole.contains(User.ADMIN_ROLE) && role != User.ADMIN_ROLE
      !touches || !User.seriesProtected(account.getId, contestId)
    }

  /** A person as the remove page and its flash name them: their full name, else their wiki account,
    * else the account's id. Never the email address.
    */
  def shownName(u: User): String =
    Option(u.fullname).map(_.trim).filter(_.nonEmpty).orElse(u.wikiAccount.map(_.trim).filter(_.nonEmpty))
      .getOrElse(s"#${u.getId}")

  /** The users page lists the live invitations into the contest and those of the last 30 days. */
  val InvitationsShownDays = 30

  /** An account's edit page shows its latest 5 links that set the password. */
  val LinksShown = 5
}
