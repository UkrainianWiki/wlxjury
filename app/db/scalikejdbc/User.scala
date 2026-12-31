package db.scalikejdbc

import controllers.{FeatureFlag, Style, Theme, TileLoading}
import play.api.Logger
import play.api.data.validation.{Constraints, Invalid, Valid}
import scalikejdbc._
import scalikejdbc.orm.CRUDMapper
import scalikejdbc.{DBSession, ResultName, WrappedResultSet, insert, select, sqls}
import services.PasswordHasher
import ua.org.wikimedia.wlx.jury.{HasId, LoginText}

import java.lang.{Long => JLong}
import java.security.SecureRandom
import java.time.ZonedDateTime
import java.util.Locale
import javax.mail.internet.InternetAddress
import scala.runtime.ScalaRunTime
import scala.util.Try
import scala.util.control.NonFatal

case class User(
    fullname: String,
    email: String,
    id: Option[Long] = None,
    roles: Set[String] = Set.empty,
    password: Option[String] = None,
    contestId: Option[Long] = None,
    lang: Option[String] = None,
    createdAt: Option[ZonedDateTime] = None,
    deletedAt: Option[ZonedDateTime] = None,
    wikiAccount: Option[String] = None,
    hasWikiEmail: Boolean = false,
    accountValid: Boolean = true,
    active: Option[Boolean] = Some(true),
    isRoot: Boolean = false,
    userContests: Seq[UserContest] = Nil,
    /** users.theme (V71): light, dark or auto as chosen, None if never; read through
      * [[controllers.Theme.find]], which takes nothing else.
      */
    theme: Option[String] = None,
    /** users.style (V126): the colour set chosen, codex, spring or autumn; None, "As the contest"
      * (docs/plans/2026-12-10-contest-themes.md); read through [[controllers.Style.find]], which
      * takes nothing else.
      */
    style: Option[String] = None,
    /** users.tile_loading (V129): how the account's tile galleries load their files, pages or continuous; read through
      * [[controllers.TileLoading.of]], which takes nothing else (None, a user not read from its row: pages).
      */
    tileLoading: Option[String] = None,
    /** users.feature_flags (V130): the trials the account switched on; read through [[controllers.FeatureFlag.isOn]],
      * which takes them for a root account only. Empty, every account's to begin with and a user not read from its row.
      */
    featureFlags: Set[FeatureFlag] = Set.empty,
    /** users.email_verified_at (V77): when the email was proven (an accepted invitation or
      * password link, a confirmed email change); None: unverified.
      */
    emailVerifiedAt: Option[ZonedDateTime] = None,
    /** users.wiki_account_verified_at (V77): None, unverified, for every account until the
      * Commons OAuth login verifies one.
      */
    wikiAccountVerifiedAt: Option[ZonedDateTime] = None,
    /** users.auth_version (V77): a session signed in with another version is refused. */
    authVersion: Int = 0,
    /** The contests the account's live series grants reach, with the derived role in each (contest
      * series plan §3.3, CA20): set for a session only ([[controllers.Secured.withSeries]]), never for
      * an API token or root's edit form. Kept apart from [[roles]] and [[userContests]], which stay
      * real; read only by `Secured`, `JurorContests` and the series controller (a guard spec).
      */
    seriesContests: Seq[SeriesContest] = Nil,
    /** The live series the account is a series admin of (the session's, as [[seriesContests]]). */
    seriesGranted: Seq[Long] = Nil,
    /** Set by a permission that opts in to derived roles (`derived = true`,
      * [[controllers.Secured.withDerivedRoles]]): [[roles]] then hold the merged role in the current
      * contest, and `Secured.inContest` merges it in the contest it moves to.
      */
    derivedOptIn: Boolean = false
) extends HasId
    with Ordered[User] {

  /** Without the password hash, should a user ever be logged or shown in a test failure. */
  override def toString: String =
    ScalaRunTime._toString(copy(password = password.map(_ => "***")))

  def emailLo: String = LoginText.email(email)

  def emailVerified: Boolean = emailVerifiedAt.isDefined

  /** Whether this row, read under its lock, is still the account as `proven` was read: not deleted, and its sessions
    * not ended since, as every change of hands ends them ([[User.lockUnchanged]]).
    */
  def unchangedSince(proven: User): Boolean =
    deletedAt.isEmpty && id == proven.id && authVersion == proven.authVersion

  def wikiAccountVerified: Boolean = wikiAccountVerifiedAt.isDefined

  /** Whether an access role ([[User.ACCESS_ROLES]]) may be given to this account directly:
    * Root; a proven email; or no password at all: an invitee who hasn't accepted yet, a wiki-only
    * placeholder, but also a person who accepted a shared link with a Google or Wikimedia identity
    * ([[services.AccountTokenService.acceptLinkByProvider]]), whose address nobody proved. The
    * maintainer accepted that for contest roles on 2026-12-30; for root see [[User.rootUnproven]],
    * and for whether nobody holds the account [[User.unclaimed]]. Otherwise whoever registered the
    * email, or set the wiki account, without owning it would get the role: the role goes through
    * an invitation instead ([[services.UserService.addToContest]]).
    */
  def mayTakeAccessRole: Boolean = isRoot || hasRole(User.ROOT_ROLE) || emailVerified || password.isEmpty

  /** Whether the account has a password its owner can sign in with: not none, and not a legacy
    * hash retired after its grace period ([[PasswordHasher.RetiredLegacy]], P8), which only a
    * link (an invitation, root's password link) replaces.
    */
  def hasUsablePassword: Boolean = password.exists(_ != PasswordHasher.RetiredLegacy)

  /** Whether the account's legacy hash was retired after its grace period (P8). */
  def passwordRetired: Boolean = password.contains(PasswordHasher.RetiredLegacy)

  def currentContest: Option[Long] = contestId

  /** The user's roles in [[contestId]]: [[roles]] without root and the USER_ID_ marker. */
  def contestRoles: Set[String] =
    roles.filterNot(r => r == User.ROOT_ROLE || r.startsWith(User.USER_ID_PREFIX))

  /** The role for a round_user row or the edit form; contestRoles normally has one. */
  def contestRole: Option[String] = contestRoles.toSeq.sorted.headOption

  /** This user as a member of the membership's contest, with their role there: only an
    * allowlisted one ([[User.ContestRoles]]), never root or a USER_ID_ marker, which come
    * only from the users row ([[User.extract]]).
    */
  def inContest(membership: UserContest): User =
    copy(
      contestId = Some(membership.contestId),
      roles = roles -- contestRoles ++ (membership.roles & User.ContestRoles) ++ optedInRoles(membership.contestId)
    )

  /** This user in a contest their series grants reach but no real membership opens: no real role
    * there, and the derived one only if [[derivedOptIn]] (`Secured.inContest`).
    */
  def inSeriesContest(contestId: Long): User =
    copy(contestId = Some(contestId), roles = roles -- contestRoles ++ optedInRoles(contestId))

  /** The derived role in the contest if [[derivedOptIn]], else none. */
  private def optedInRoles(contestId: Long): Set[String] =
    if (derivedOptIn) derivedRoles.getOrElse(contestId, Set.empty) else Set.empty

  /** The role the account's series grants give it in the contest (Admin or Organizer; none outside
    * them), apart from its real roles. Read only by `Secured` (a guard spec).
    */
  def derivedRoles: Map[Long, Set[String]] = seriesContests.map(sc => sc.contestId -> Set(sc.role)).toMap

  def hasRole(role: String): Boolean = roles.contains(role)

  def hasAnyRole(otherRoles: Set[String]): Boolean = roles.intersect(otherRoles).nonEmpty

  def sameContest(other: User): Boolean = isInContest(other.contestId)

  def isInContest(refContestId: Option[Long]): Boolean =
    (for (c <- contestId; oc <- refContestId) yield c == oc)
      .getOrElse(false)

  /** Root, or one of `otherRoles` in the contest ([[controllers.Secured.contestPermission]]). */
  def hasContestRole(otherRoles: Set[String], refContestId: Option[Long]): Boolean =
    hasRole(User.ROOT_ROLE) || hasAnyRole(otherRoles) && isInContest(refContestId)

  def isAdmin(refContestId: Option[Long]): Boolean =
    hasRole(User.ADMIN_ROLE) && isInContest(refContestId) ||
      hasRole(User.ROOT_ROLE)

  /** Whether the user may browse the contest's files, those deleted on Commons too
    * ([[controllers.GalleryController.contestFiles]]): its admins and organizers, and root; never
    * its jurors, who browse within their rounds (the maintainer's decision of 2026-11-14).
    */
  def canViewContestFiles(refContestId: Long): Boolean =
    hasContestRole(User.ADMIN_ROLES ++ User.ORG_COM_ROLES, Some(refContestId))

  /** Whether the user may see the authors of the contest's files: their names and links, the
    * contest files page's author filter ([[controllers.GalleryController.contestFiles]]'s
    * `author`) and the authors list ([[controllers.AuthorsController]]). Its admins and
    * organizers, and root; never its jurors, from whom the files' authors are hidden. The check
    * of every author surface outside a round's pages, so a page jurors may open shows them
    * none; a round's large view, its JSON and file list check [[canViewOrgInfo]], the same
    * people for a round of the contest.
    */
  def canViewAuthors(refContestId: Long): Boolean =
    hasContestRole(User.ADMIN_ROLES ++ User.ORG_COM_ROLES, Some(refContestId))

  /** Whether the user may see a round's conflicts of interest: the contest's admins and organizers (only its admins
    * disqualify or requalify). The check of the links to Matching files' Disqualified tab (the statistics', Round info's)
    * and of the retired page's redirect (`RetiredRoundPages.conflicts`); the tab itself is gated by Matching files' own
    * check, [[controllers.RoundReviewController.mayOpen]], which `RoundFilesDisqualifiedSpec` holds equal to this one.
    */
  def canViewRoundConflicts(refContestId: Long): Boolean =
    hasContestRole(User.RoundConflictsRoles, Some(refContestId))

  /** Whether the user may import the contest's files and cache them locally
    * ([[controllers.ImageController.images]]): its admins.
    */
  def canManageContestFiles(refContestId: Long): Boolean =
    hasContestRole(User.ADMIN_ROLES, Some(refContestId))

  /** Whether the user may see the round's organizer views (its statistics, the jurors'
    * votes and names, the files' authors): root, or in the round's contest an admin or
    * organizer. Never a juror (the legacy `jury_org_view` flag is ignored, [[Round]]).
    */
  def canViewOrgInfo(round: Round): Boolean =
    hasRole(User.ROOT_ROLE) ||
      contestId.contains(round.contestId) && hasAnyRole(User.ADMIN_ROLES ++ User.ORG_COM_ROLES)

  /** Whether the user may see the statistics of the contest's rounds without a round at hand (the
    * navbar's Statistics on every page of the contest): those [[canViewOrgInfo]] lets see each
    * of its rounds, root or the contest's admins and organizers.
    */
  def canViewContestStats(refContestId: Long): Boolean =
    hasContestRole(User.ADMIN_ROLES ++ User.ORG_COM_ROLES, Some(refContestId))

  /** Whether the user may vote in the round ([[controllers.Secured.VotePermission]]): their
    * role in the round's contest is jury. Only their own vote rows, a round juror's, change.
    */
  def mayVoteIn(round: Round): Boolean =
    hasAnyRole(User.VoterRoles) && contestId.contains(round.contestId)

  def description: String =
    Seq(fullname, wikiAccount.fold("")(u => "User:" + u), email).mkString(" / ")

  /** By account id, i.e. in the order the accounts were added (the Users list, the round form's
    * jurors, a round's distribution); one not yet stored (no id) first. users.sort (V34), an
    * order root once set per account, is no longer read or written.
    */
  override def compare(that: User): Int = JLong.compare(id.getOrElse(0L), that.id.getOrElse(0L))
}

object User extends CRUDMapper[User] {
  val JURY_ROLE = "jury"
  val JURY_ROLES = Set(JURY_ROLE)

  /** Who may vote in a round of their contest ([[User.mayVoteIn]]): its jurors only. */
  val VoterRoles: Set[String] = JURY_ROLES
  val ORG_COM_ROLES = Set("organizer")
  val ADMIN_ROLE = "admin"
  val ROOT_ROLE = "root"
  val ADMIN_ROLES = Set(ADMIN_ROLE, ROOT_ROLE)

  /** Who may see a round's conflicts of interest ([[User.canViewRoundConflicts]]): the links to Matching files'
    * Disqualified tab, and the tab's old address (`RetiredRoundPages.conflicts`).
    */
  val RoundConflictsRoles: Set[String] = ADMIN_ROLES ++ ORG_COM_ROLES
  val USER_ID_PREFIX = "USER_ID_"

  /** The edit form's "no role": a member of the contest without access to it. */
  val NO_ROLE = "no"

  /** The contest's board, audit committee and staff: roles that grant nothing in the tool
    * (in no permission set, and a membership with only one of them is not active,
    * [[UserContest.active]]), only there so that their files are conflicts of interest
    * ([[CoiMembers]]).
    */
  val BOARD_ROLE = "board"
  val AUDITOR_ROLE = "auditor"
  val STAFF_ROLE = "staff"
  val NON_ACCESS_ROLES: Set[String] = Set(BOARD_ROLE, AUDITOR_ROLE, STAFF_ROLE)

  /** Roles of a membership that is not the user's to open: none, or only roles without access. */
  val INACTIVE_ROLES: Set[String] = NON_ACCESS_ROLES + NO_ROLE

  /** The contest roles whose members' files are conflicts of interest ([[CoiMembers]]): all
    * but "no"; root users count in every contest too.
    */
  val COI_ROLES: Set[String] = Set(ADMIN_ROLE, "organizer", JURY_ROLE) ++ NON_ACCESS_ROLES

  /** The roles the users page and its edit form offer, in their order. */
  val FORM_ROLES: Seq[String] = Seq(NO_ROLE, JURY_ROLE, "organizer", ADMIN_ROLE, BOARD_ROLE, AUDITOR_ROLE, STAFF_ROLE)

  /** Every role a contest membership (user_contest.role) may hold: exactly [[FORM_ROLES]],
    * compared exactly (no trimming, no case folding, no lists). Root is not one (it is
    * users.is_root, set by root only), nor a USER_ID_ marker. The database holds the same
    * list in V76's CHECK constraint: adding a role needs a migration too.
    */
  val ContestRoles: Set[String] = FORM_ROLES.toSet

  /** Whether `role` may be stored as a contest membership's role ([[ContestRoles]]). */
  def isContestRole(role: String): Boolean = ContestRoles.contains(role)

  /** Whether `editor` may submit `roles` for a user (the edit form's, the add-user row's):
    * each one a contest role. Root is none, from anyone: it is the account's users.is_root,
    * which only root changes, with the edit page's own Root field (`root`), never with a role.
    */
  def mayAssignRoles(editor: User, roles: Set[String]): Boolean =
    roles.forall(isContestRole)

  /** The contest roles that let a member in: an account gets one only if
    * [[User.mayTakeAccessRole]], else through an invitation.
    */
  val ACCESS_ROLES: Set[String] = ContestRoles -- INACTIVE_ROLES

  /** The roles "Import users" adds people with: all of [[FORM_ROLES]] but "no". */
  val IMPORT_ROLES: Seq[String] = FORM_ROLES.filterNot(_ == NO_ROLE)

  /** users.email as stored: none (a user added by wiki account only) is NULL (V67), so any
    * number of such users fit the unique key.
    */
  def storedEmail(email: String): Option[String] = Option(email).map(LoginText.email).filter(_.nonEmpty)
  val LANGS = Map("en" -> "English", "fr" -> "Français", "ru" -> "Русский", "uk" -> "Українська")

  def unapplyEdit(user: User): Option[
    (
        Long,
        String,
        Option[String],
        String,
        Option[String],
        Option[String],
        Option[Long],
        Option[String],
        Option[String],
        Option[String],
        Option[Boolean]
    )
  ] = {
    Some(
      (
        user.getId,
        user.fullname,
        user.wikiAccount,
        user.email,
        None,
        // the contest role only: root is the account's, its own field
        user.contestRole,
        user.contestId,
        user.lang,
        user.theme,
        user.style,
        Some(user.isRoot || user.hasRole(ROOT_ROLE))
      )
    )
  }

  def applyEdit(
      id: Long,
      fullname: String,
      wikiAccount: Option[String],
      email: String,
      password: Option[String],
      roles: Option[String],
      contest: Option[Long],
      lang: Option[String],
      theme: Option[String],
      style: Option[String],
      root: Option[Boolean] = None
  ): User = {
    new User(
      fullname,
      LoginText.email(email),
      Some(id),
      roles.fold(Set.empty[String])(Set(_)),
      password,
      contest,
      lang,
      wikiAccount = wikiAccount,
      theme = theme,
      // the profile's Colours as sent: a set's value, or `contest` for "As the contest", which no row keeps
      // (only controllers.Style.find's values are written); UserController.updateUser saves the own profile's
      style = style,
      // what the Root field asks for; only root's save of another account applies it
      // (UserController.updateUser, UserService.createAccount)
      isRoot = root.contains(true)
    )
  }

  val emailConstraint = Constraints.emailAddress

  /** "Import users": an email (with a name, `Name <email>`) or else a wiki account per token,
    * tokens split at commas, `|` and line ends. Each token, the address and the wiki account
    * without its `User:` prefix are cleaned ([[LoginText.clean]]): a pasted non-breaking space
    * or tab around an email must not turn it into a wiki account named with it.
    */
  def parseList(usersText: String): Seq[User] = {

    def fromUserName(str: String): Option[User] = {
      val withoutPrefix = LoginText.clean(str.replaceFirst("User:", ""))
      Some(withoutPrefix).filter(_.nonEmpty).map { _ =>
        User(
          id = None,
          contestId = None,
          fullname = "",
          email = "",
          wikiAccount = Some(withoutPrefix)
        )
      }
    }

    def fromInternetAddress(internetAddress: InternetAddress): Option[User] = {
      val address = LoginText.clean(internetAddress.getAddress)
      Constraints.emailAddress()(address) match {
        case Valid =>
          Some(
            User(
              id = None,
              contestId = None,
              fullname = Option(internetAddress.getPersonal).getOrElse(""),
              email = address
            )
          )
        case Invalid(_) => None
      }
    }

    usersText.split("[,|\n|]|,[ ]*\n").map(LoginText.clean).filter(_.nonEmpty).flatMap { str =>
      Try {
        InternetAddress.parse(str, false)
      }.toOption.flatMap(_.headOption.flatMap(fromInternetAddress)).orElse(fromUserName(str))
    }
  }

  override val tableName = "users"

  val u = User.syntax("u")

  def isNotDeleted = sqls.isNull(u.deletedAt)

  private val passwordLogger = Logger("security.password")
  private val secureRandom = new SecureRandom()

  /** A generated password (a new user's, a reset's): letters and digits from a secure random. */
  def randomString(len: Int): String = {
    val rand = secureRandom
    val sb = new StringBuilder(len)
    val ab = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    for (i <- 0 until len) {
      sb.append(ab(rand.nextInt(ab.length)))
    }
    sb.toString()
  }

  /** The user with the login (an email, else a wiki account) and password, if they match
    * ([[PasswordHasher.check]]). A legacy SHA-1 hash, or a bcrypt hash of a lower cost, is
    * replaced by a new bcrypt hash on success, unless the password was changed meanwhile. A
    * legacy hash never matches after its grace period (P8, [[legacyGraceOver]]), nor does any
    * where the account may use no password (`passwords`): refused as a wrong one, checked all the same.
    * Throws [[PasswordHasher.Busy]] if no turn to check comes before `deadline`.
    */
  def login(username: String, password: String, passwords: PasswordUse,
      deadline: Long = PasswordHasher.default.deadline()): Option[User] = {
    // the account and its usable hash in one read, before the check (slow by design: outside the read)
    val (user, hash) = PoolTxRunner.read { implicit s =>
      val user = byUserName(username, underscoresAsSpaces = true)
      (user, user.flatMap(usableHash(_, passwords)))
    }
    PasswordHasher.default.check(hash, password, deadline) match {
      case PasswordHasher.Accepted(rehash) =>
        for (u <- user; stored <- hash) yield rehash.fold(u)(upgradeHash(u, stored, _)())
      case PasswordHasher.Rejected => None
    }
  }

  /** The account's stored hash to check a password against (a sign-in, the current password of
    * one's own change): none after the grace period if it is a legacy one (P8), whether or not
    * the retirement has replaced it yet ([[User.hasUsablePassword]]); none either where the account
    * may use no password ([[PasswordUse.allowed]]).
    */
  def usableHash(user: User, passwords: PasswordUse)(implicit session: DBSession): Option[String] =
    signingInHash(user, legacyGraceOver()).filter(_ => user.id.exists(passwords.allowed(_)))

  /** [[usableHash]] without the switches; `graceOver` ([[legacyGraceOver]]) is asked for a legacy hash only. */
  private[scalikejdbc] def signingInHash(user: User, graceOver: => Boolean): Option[String] =
    user.password.filter(_ => user.hasUsablePassword).filterNot(h => PasswordHasher.isLegacy(h) && graceOver)

  /** Whether legacy hashes no longer sign in ([[LegacyPasswordRetirementJdbc.over]]): read at
    * each legacy sign-in (rare: each one replaces its hash). Never without the grace period's
    * table or row (V81 undone); over if it can't be read otherwise: such a sign-in fails, as it
    * would after the grace period.
    */
  def legacyGraceOver()(implicit session: DBSession): Boolean =
    try LegacyPasswordRetirementJdbc.over()
    catch {
      case NonFatal(e) =>
        passwordLogger.warn(s"legacy_password_grace_unreadable error=${e.getClass.getSimpleName}")
        true
    }

  /** Replaces the stored hash `expected` (only it: not a password changed since it was read), in
    * the caller's quiet session ([[TxRunner.quiet]]): a sign-in's rehash ([[upgradeHash]]).
    */
  private[db] def replaceHash(id: Long, expected: String, hash: String)(implicit q: QuietSession): Boolean =
    sql"UPDATE users SET password = $hash WHERE id = $id AND password = $expected".update.apply()(q.session) == 1

  /** [[replaceHash]] in a quiet auto-commit session of its own: a sign-in's rehash, which may fail
    * without failing the sign-in.
    */
  private def replaceHashAtOnce(id: Long, expected: String, hash: String): Boolean =
    PoolTxRunner.quiet.autoCommit(implicit q => replaceHash(id, expected, hash))

  /** The signed-in user after storing `hash` in place of `stored`; a failure to store it
    * (a lock timeout, a read-only database) doesn't fail the sign-in: the next one tries again.
    */
  private[db] def upgradeHash(user: User, stored: String, hash: String)(
      replace: (Long, String, String) => Boolean = replaceHashAtOnce): User =
    try {
      if (replace(user.getId, stored, hash)) {
        passwordLogger.info(s"password hash upgraded: accountId=${user.getId}")
        user.copy(password = Some(hash))
      } else user
    } catch {
      case NonFatal(e) =>
        // the exception's text could hold the statement: only its class
        passwordLogger.warn(s"password hash not upgraded: accountId=${user.getId} error=${e.getClass.getName}")
        user
    }

  /** The account a login (a session's, or the sign-in form's) names: by email, trimmed and
    * lowercased (P18; a sign-in's, `underscoresAsSpaces`, cleaned of pasted spaces too,
    * [[LoginText.clean]]; a session's as before, so it names the same account), else by wiki account, which must name exactly one account (N4: the
    * name is not unique; an ambiguous one names no one, rather than the oldest account with
    * it). Deleted accounts are never found (P14).
    */
  def byUserName(username: String, underscoresAsSpaces: Boolean = false)(implicit session: DBSession): Option[User] = {
    val unameTrimmed = if (underscoresAsSpaces) LoginText.email(username) else username.trim.toLowerCase
    val users = Constraints.emailAddress()(unameTrimmed) match {
      case Valid => findByEmail(unameTrimmed)
      // sign-in only: as typed, and with underscores as spaces (how names are stored since S2).
      // A session resolves the name exactly: an id-less session from before S2 must not start
      // naming another account once a near-duplicate name is renamed (S2 follow-up review)
      case Invalid(_) =>
        (if (underscoresAsSpaces) Seq(unameTrimmed, unameTrimmed.replace('_', ' ')).distinct else Seq(unameTrimmed))
          .flatMap(findByAccount)
    }
    users.filter(_.deletedAt.isEmpty).distinctBy(_.id) match {
      case Seq(one) => Some(one)
      case _        => None
    }
  }

  override lazy val defaultAlias = createAlias("u")

  /** A user row: no contest, and only the USER_ID_ marker and root in [[User.roles]]. A
    * contest and the role in it come from user_contest ([[User.inContest]]).
    */
  override def extract(rs: WrappedResultSet, c: ResultName[User]): User = {
    val id = rs.long(c.id)
    val root = rs.boolean(c.isRoot)
    User(
      id = Some(id),
      fullname = rs.string(c.fullname),
      email = rs.stringOpt(c.email).getOrElse(""),
      roles = Set(USER_ID_PREFIX + id) ++ (if (root) Set(ROOT_ROLE) else Set.empty),
      isRoot = root,
      password = rs.stringOpt(c.password),
      lang = rs.stringOpt(c.lang),
      theme = rs.stringOpt(c.theme),
      style = rs.stringOpt(c.style),
      tileLoading = rs.stringOpt(c.tileLoading),
      featureFlags = FeatureFlag.parse(rs.stringOpt(c.featureFlags)),
      wikiAccount = rs.stringOpt(c.wikiAccount),
      createdAt = rs.timestampOpt(c.createdAt).map(_.toZonedDateTime),
      deletedAt = rs.timestampOpt(c.deletedAt).map(_.toZonedDateTime),
      emailVerifiedAt = rs.timestampOpt(c.emailVerifiedAt).map(_.toZonedDateTime),
      wikiAccountVerifiedAt = rs.timestampOpt(c.wikiAccountVerifiedAt).map(_.toZonedDateTime),
      authVersion = rs.int(c.authVersion)
    )
  }

  def apply(c: ResultName[User])(rs: WrappedResultSet): User = extract(rs, c)

  /** The contest's members, each with their role in it, ordered by id; only those with one
    * of `roles` if given, and of `ids` if given.
    */
  def contestMembers(
      contestId: Long,
      roles: Option[Seq[String]] = None,
      ids: Option[Seq[Long]] = None
  )(implicit session: DBSession): Seq[User] =
    if (roles.exists(_.isEmpty) || ids.exists(_.isEmpty)) Nil
    else {
      val uc = UserContestJdbc.syntax("uc")
      withSQL {
        select(u.result.*, uc.result.*)
          .from(User as u)
          .join(UserContestJdbc as uc).on(u.id, uc.userId)
          .where(
            sqls.toAndConditionOpt(
              Some(sqls.eq(uc.contestId, contestId)),
              roles.map(sqls.in(uc.role, _)),
              ids.map(sqls.in(u.id, _))
            )
          )
          .orderBy(u.id)
      }.map { rs =>
        User(u.resultName)(rs).inContest(UserContestJdbc.extract(rs, uc.resultName))
      }.list()
        // the column compares case- and trailing-space-insensitively: keep exact matches only
        .filter(member => roles.forall(_.exists(member.contestRoles.contains)))
    }

  def findByContest(contestId: Long)(implicit session: DBSession): Seq[User] =
    contestMembers(contestId)

  /** The user as a member of the contest, with their role there; None if not a member. */
  def findInContest(userId: Long, contestId: Long)(implicit session: DBSession): Option[User] =
    contestMembers(contestId, ids = Some(Seq(userId))).headOption

  /** Users with all their memberships in [[User.userContests]]. */
  def withMemberships(users: Seq[User])(implicit session: DBSession): Seq[User] = {
    val byUser = UserContestJdbc.findAll().groupBy(_.userId)
    users.map(user => user.copy(userContests = byUser.getOrElse(user.getId, Nil).sortBy(-_.contestId)))
  }

  /** The contests the user has a past in: a round they are or were assigned to
    * (round_user), or voted in (vote, for legacy rounds without round_user rows).
    * DISTINCT round_id over vote's (jury_id, round_id, rate, ...) index
    * (vote_jury_round_rate_mon_page_idx, or V85's vote_jury_round_ratedesc_mon_page_idx on
    * MariaDB 10.8+) is a loose index scan.
    */
  def contestsWorkedIn(userId: Long)(implicit session: DBSession): Seq[Long] =
    sql"""SELECT r.contest_id FROM round_user ru JOIN round r ON r.id = ru.round_id
          WHERE ru.user_id = $userId
          UNION
          SELECT r.contest_id FROM (SELECT DISTINCT round_id FROM vote WHERE jury_id = $userId) s
          JOIN round r ON r.id = s.round_id""".map(_.long(1)).list()

  /** What the account has in the contest's rounds and comments ([[WorkInContest]]), in one statement: the rounds it is
    * assigned to (`round_user`) or has a vote, a set-aside vote or an orphaned vote in; those vote rows; its comments
    * of the contest (by `contest_id`, or by a round of the contest). The removal of a member reads it
    * ([[services.MembershipRemoval]]): only an account with none of these leaves the contest.
    */
  def workInContest(userId: Long, contestId: Long)(implicit session: DBSession): WorkInContest =
    sql"""SELECT
            (SELECT COUNT(*) FROM (
               SELECT ru.round_id FROM round_user ru JOIN round r ON r.id = ru.round_id
                 WHERE ru.user_id = $userId AND r.contest_id = $contestId
               UNION SELECT v.round_id FROM vote v JOIN round r ON r.id = v.round_id
                 WHERE v.jury_id = $userId AND r.contest_id = $contestId
               UNION SELECT va.round_id FROM vote_aside va JOIN round r ON r.id = va.round_id
                 WHERE va.jury_id = $userId AND r.contest_id = $contestId
               UNION SELECT vo.round_id FROM vote_orphan vo JOIN round r ON r.id = vo.round_id
                 WHERE vo.jury_id = $userId AND r.contest_id = $contestId) rounds),
            (SELECT COUNT(*) FROM vote v JOIN round r ON r.id = v.round_id
               WHERE v.jury_id = $userId AND r.contest_id = $contestId)
              + (SELECT COUNT(*) FROM vote_aside va JOIN round r ON r.id = va.round_id
                   WHERE va.jury_id = $userId AND r.contest_id = $contestId)
              + (SELECT COUNT(*) FROM vote_orphan vo JOIN round r ON r.id = vo.round_id
                   WHERE vo.jury_id = $userId AND r.contest_id = $contestId),
            (SELECT COUNT(*) FROM comment c WHERE c.user_id = $userId
               AND (c.contest_id = $contestId OR c.round_id IN (SELECT id FROM round WHERE contest_id = $contestId)))"""
      .map(rs => WorkInContest(rs.long(1), rs.long(2), rs.long(3))).single.apply()
      .getOrElse(WorkInContest(0, 0, 0))

  /** [[contestsWorkedIn]] of each of the users, in one query (the users page's batch). */
  def contestsWorkedInBy(userIds: Seq[Long])(implicit session: DBSession): Map[Long, Seq[Long]] =
    if (userIds.isEmpty) Map.empty
    else {
      val ids = userIds.distinct
      sql"""SELECT ru.user_id, r.contest_id FROM round_user ru JOIN round r ON r.id = ru.round_id
            WHERE ru.user_id IN ($ids)
            UNION
            SELECT s.jury_id, r.contest_id FROM (SELECT DISTINCT jury_id, round_id FROM vote WHERE jury_id IN ($ids)) s
            JOIN round r ON r.id = s.round_id""".map(rs => rs.long(1) -> rs.long(2)).list()
        .groupMap(_._1)(_._2)
    }

  /** Whether the user is a juror of the round: with votes in it (vote, as
    * [[findByRoundSelection]] lists them, for legacy rounds without round_user rows) or
    * assigned to it (round_user, active or not).
    */
  def isRoundJuror(roundId: Long, userId: Long)(implicit session: DBSession): Boolean =
    sql"""SELECT EXISTS(SELECT 1 FROM users u WHERE u.id = $userId AND (
            EXISTS(SELECT 1 FROM vote s WHERE s.round_id = $roundId AND s.jury_id = $userId) OR
            EXISTS(SELECT 1 FROM round_user ru WHERE ru.round_id = $roundId AND ru.user_id = $userId)))"""
      .map(_.boolean(1)).single().getOrElse(false)

  /** Of `roundIds`, the rounds the user is a juror of as [[isRoundJuror]] decides it (votes in
    * it, or round_user, active or not), in one query: the galleries' round menu, which opens
    * another round with the juror's votes only where they are its juror
    * ([[controllers.RoundList.inRound]]).
    */
  def roundsJuredIn(userId: Long, roundIds: Seq[Long])(implicit session: DBSession): Set[Long] =
    if (roundIds.isEmpty) Set.empty
    else {
      val ids = roundIds.distinct
      sql"""SELECT j.round_id FROM (
              SELECT DISTINCT round_id FROM vote WHERE round_id IN ($ids) AND jury_id = $userId
              UNION
              SELECT round_id FROM round_user WHERE round_id IN ($ids) AND user_id = $userId) j
            WHERE EXISTS(SELECT 1 FROM users u WHERE u.id = $userId)"""
        .map(_.long(1)).list().toSet
    }

  /** The round's jurors as [[isRoundJuror]] accepts them, ordered by id: with votes in it
    * or assigned to it (round_user, active or not). The galleries' juror menu, so that it
    * lists every juror an organiser may view the round as, also one without votes yet.
    */
  def findRoundJurorsToView(roundId: Long)(implicit session: DBSession): Seq[User] = {
    val ids = sql"""SELECT DISTINCT jury_id FROM vote WHERE round_id = $roundId
                    UNION
                    SELECT user_id FROM round_user WHERE round_id = $roundId"""
      .map(_.long(1))
      .list()
    if (ids.isEmpty) Nil else findAllBy(sqls.in(u.id, ids)).sortBy(_.id)
  }

  /** The users with vote rows in the round (its jurors), ordered by id.
    *
    * DISTINCT jury_id over vote_round_jury_rate_idx is a loose index scan, one
    * index dive per juror, instead of joining every vote row of the round (a few
    * hundred thousand in a large contest) to users. Not filtered by users.contest_id: a
    * user's contest can move on to a later contest. Not round_user either: for legacy
    * rounds it doesn't always match the vote rows.
    */
  def findByRoundSelection(roundId: Long)(implicit session: DBSession): Seq[User] = {
    val ids = sql"SELECT DISTINCT jury_id FROM vote WHERE round_id = $roundId"
      .map(_.long(1))
      .list()
    if (ids.isEmpty) Nil else findAllBy(sqls.in(u.id, ids)).sortBy(_.id)
  }

  /** The round's jurors, ordered by id, for its edit page: [[findByRoundSelection]],
    * or, for a round without vote rows (its first distribution failed and was
    * rolled back), its active jurors in round_user.
    */
  def findRoundJurors(roundId: Long)(implicit session: DBSession): Seq[User] =
    findByRoundSelection(roundId) match {
      case Nil   => activeRoundJurors(roundId)
      case found => found
    }

  /** Of the rounds, those [[findRoundJurors]] finds a juror of, in one statement: a user with vote rows in the round,
    * else one of its active round_user rows (the Rounds page's "Find the matching files again", for the few rounds it
    * may be offered to).
    */
  def roundsWithJurors(roundIds: Seq[Long])(implicit session: DBSession): Set[Long] =
    if (roundIds.isEmpty) Set.empty
    else
      sql"""SELECT r.id FROM round r WHERE r.id IN (${roundIds.distinct}) AND (
              EXISTS (SELECT 1 FROM vote v JOIN users u ON u.id = v.jury_id WHERE v.round_id = r.id)
              OR EXISTS (SELECT 1 FROM round_user ru JOIN users u ON u.id = ru.user_id
                         WHERE ru.round_id = r.id AND ru.active = TRUE))"""
        .map(_.long(1)).list().toSet

  /** The jurors a distribution to the round gives images to, ordered by id: its active
    * jurors in round_user, so a juror stopped on the round gets no new images; never a deleted
    * (retired) account. Rounds
    * without round_user rows (created before round_user was filled) fall back to the
    * jurors with vote rows in the round.
    */
  def distributionJurors(roundId: Long)(implicit session: DBSession): Seq[User] =
    (if (RoundUser.byRoundId(roundId).isEmpty) findByRoundSelection(roundId)
     else activeRoundJurors(roundId))
      // a retired account (A-4) has no round_user row nor vote; never given files if one appears
      .filter(_.deletedAt.isEmpty)

  private def activeRoundJurors(roundId: Long)(implicit session: DBSession): Seq[User] = {
    val ids = RoundUser.activeJurors(roundId).map(_.userId).distinct
    if (ids.isEmpty) Nil else findAllBy(sqls.in(u.id, ids)).sortBy(_.id)
  }

  /** The accounts with these ids, deleted ones too (the change log names them), read in the caller's session. */
  def findByIds(ids: Seq[Long])(implicit session: DBSession): Seq[User] =
    if (ids.isEmpty) Nil else findAllBy(sqls.in(u.id, ids.distinct))

  def countByEmail(id: Long, email: String)(implicit session: DBSession): Long =
    countBy(
      sqls
        .eq(column.email, email)
        .and
        .ne(column.id, id)
    )

  def findByEmail(email: String)(implicit session: DBSession): Seq[User] =
    where("email" -> email)
      .orderBy(u.id)
      .apply()

  def findByAccount(account: String)(implicit session: DBSession): Seq[User] =
    where("wikiAccount" -> account)
      .orderBy(u.id)
      .apply()

  /** `text` for a `LIKE ... ESCAPE '!'` pattern matching it literally anywhere: `!`, `%` and `_`
    * escaped with `!` (a search for `%` matches a literal `%`, never everything). Not the default
    * backslash, whose meaning depends on `NO_BACKSLASH_ESCAPES` (review L2): with `!` a backslash
    * is an ordinary character in either mode.
    */
  def likeAnywhere(text: String): String =
    "%" + text.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%"

  /** Whether the account (alias `u`) is within the actor's contests, `adminOf` (None: root, every
    * account): a member, or a live invitee at its current address, of one of them (accounts plan
    * A-1's rule for showing an address in full).
    */
  private def withinActorSql(adminOf: Option[Seq[Long]]): SQLSyntax = adminOf match {
    case None                     => sqls"TRUE"
    case Some(ids) if ids.isEmpty => sqls"FALSE"
    case Some(ids)                =>
      val contests = ids.distinct
      sqls"""(EXISTS (SELECT 1 FROM user_contest uc WHERE uc.user_id = ${u.id} AND uc.contest_id IN ($contests))
             OR EXISTS (SELECT 1 FROM account_token t WHERE t.user_id = ${u.id}
                          AND t.purpose = ${AccountTokenJdbc.Invitation} AND t.contest_id IN ($contests)
                          AND t.used_at IS NULL AND t.revoked_at IS NULL AND t.expires_at > NOW(3)
                          AND t.email = COALESCE(${u.email}, '')))"""
  }

  /** Of the accounts `ids`, those within the actor's contests `adminOf` ([[searchAccounts]]'s
    * rule: a member or a live invitee of one of them; every account for root, None).
    */
  def withinActor(ids: Seq[Long], adminOf: Option[Seq[Long]])(implicit
      session: DBSession): Set[Long] =
    if (ids.isEmpty) Set.empty
    else if (adminOf.isEmpty) ids.toSet
    else
      sql"""SELECT ${u.id} FROM ${User as u} WHERE ${u.id} IN (${ids.distinct}) AND ${withinActorSql(adminOf)}"""
        .map(_.long(1)).list.apply().toSet

  /** What each of the accounts `ids` did in the contests `adminOf` (None: every contest, root's):
    * its votes (a `vote` row with a rate), its comments, and the rounds it is a juror of (a
    * `round_user` row, or votes in a legacy round without one). Accounts with none are left out.
    * The Edit user form's panel of the other accounts with a wiki account (accounts plan A-2).
    */
  def activityIn(ids: Seq[Long], adminOf: Option[Seq[Long]])(implicit
      session: DBSession): Map[Long, (Long, Long, Long)] =
    if (ids.isEmpty || adminOf.exists(_.isEmpty)) Map.empty
    else {
      val accounts = ids.distinct
      def inContests(column: SQLSyntax): SQLSyntax =
        adminOf.fold(sqls"TRUE")(c => sqls"$column IN (${c.distinct})")
      val votes = sql"""SELECT v.jury_id, COUNT(*) FROM vote v JOIN round r ON r.id = v.round_id
                        WHERE v.jury_id IN ($accounts) AND v.rate <> 0 AND ${inContests(sqls"r.contest_id")}
                        GROUP BY v.jury_id""".map(rs => rs.long(1) -> rs.long(2)).list.apply().toMap
      val comments = sql"""SELECT c.user_id, COUNT(*) FROM comment c
                           WHERE c.user_id IN ($accounts) AND ${inContests(sqls"c.contest_id")}
                           GROUP BY c.user_id""".map(rs => rs.long(1) -> rs.long(2)).list.apply().toMap
      val rounds = sql"""SELECT s.user_id, COUNT(*) FROM (
                           SELECT ru.user_id, ru.round_id FROM round_user ru WHERE ru.user_id IN ($accounts)
                           UNION
                           SELECT DISTINCT v.jury_id, v.round_id FROM vote v WHERE v.jury_id IN ($accounts)) s
                         JOIN round r ON r.id = s.round_id
                         WHERE ${inContests(sqls"r.contest_id")}
                         GROUP BY s.user_id""".map(rs => rs.long(1) -> rs.long(2)).list.apply().toMap
      (votes.keySet ++ comments.keySet ++ rounds.keySet).map { id =>
        id -> ((votes.getOrElse(id, 0L), comments.getOrElse(id, 0L), rounds.getOrElse(id, 0L)))
      }.toMap
    }

  /** The users page's search for existing accounts (accounts plan A-1, A1): the non-deleted
    * accounts whose name or wiki account contains `text` (case-insensitive), whose email is the
    * whole of it, or whose email contains it if the account is `within` the actor's contests
    * (every account for root, `adminOf` None). At most `limit` of them, by id, each with whether it
    * is within: a member, or a live invitee at its current address, of a contest in `adminOf`
    * (always true for root). Root accounts only for root (review L1). A name or wiki account with
    * an `@` in it is matched only within (review L3): outside, the masked address it may hold
    * could otherwise be rebuilt a character at a time. `text` is the caller's, trimmed; it decides
    * its least length.
    */
  def searchAccounts(text: String, adminOf: Option[Seq[Long]], limit: Int)(implicit
      session: DBSession): Seq[(User, Boolean)] = {
    val pattern = likeAnywhere(text.toLowerCase(Locale.ROOT))
    val whole = LoginText.email(text)
    val within = withinActorSql(adminOf)
    val rootShown: SQLSyntax = if (adminOf.isEmpty) sqls"TRUE" else sqls"${u.isRoot} = FALSE"
    sql"""SELECT ${u.result.*}, $within AS within_actor FROM ${User as u}
          WHERE ${u.deletedAt} IS NULL AND $rootShown
            AND ((LOWER(${u.fullname}) LIKE $pattern ESCAPE '!' AND ($within OR ${u.fullname} NOT LIKE '%@%'))
                 OR (LOWER(${u.wikiAccount}) LIKE $pattern ESCAPE '!' AND ($within OR ${u.wikiAccount} NOT LIKE '%@%'))
                 OR LOWER(${u.email}) = $whole
                 OR ($within AND LOWER(${u.email}) LIKE $pattern ESCAPE '!'))
          ORDER BY ${u.id}
          LIMIT $limit"""
      .map(rs => User(u.resultName)(rs) -> rs.boolean("within_actor")).list.apply()
  }

  /** Inserts the user, without a password, and, when [[User.contestId]] and a contest role are
    * set, their membership in that contest, in the caller's session. [[User.isRoot]] (or a root
    * role, for tests and setup) sets users.is_root. An account with a password hash is created by
    * [[createWithHash]], in a quiet session: this one refuses it.
    */
  def create(user: User)(implicit session: DBSession): User = {
    require(user.password.isEmpty, "a password hash is stored by createWithHash, in a quiet session")
    insertAccount(user)
  }

  /** [[create]] for an account with a password hash, in the caller's quiet session
    * ([[TxRunner.quiet]]): the insert binds the hash, so it is never logged (secure-coding §3, §13).
    */
  def createWithHash(user: User)(implicit q: QuietSession): User = insertAccount(user)(q.session)

  /** The insert of [[create]] and [[createWithHash]]: the account, and its membership if any. */
  private def insertAccount(user: User)(implicit session: DBSession): User = {
    // before anything is written: a contest role is an allowlisted one, nothing else
    require(user.contestRoles.forall(isContestRole), "not a contest role")
    val root = user.isRoot || user.hasRole(ROOT_ROLE)
    val insertUser = withSQL {
      insert
        .into(User)
        .namedValues(
          column.fullname -> user.fullname,
          column.email -> storedEmail(user.email),
          column.wikiAccount -> user.wikiAccount,
          column.password -> user.password,
          column.isRoot -> root,
          column.lang -> user.lang,
          column.theme -> user.theme.flatMap(Theme.find).map(_.value),
          column.style -> user.style.flatMap(Style.find).map(_.value),
          column.tileLoading -> user.tileLoading.flatMap(TileLoading.find).map(_.value),
          column.createdAt -> user.createdAt,
          column.emailVerifiedAt -> user.emailVerifiedAt,
          column.authVersion -> user.authVersion
        )
    }.updateAndReturnGeneratedKey
    // with a hash, the session is a quiet one (createWithHash)
    val id = insertUser.apply()

    for (contestId <- user.contestId; role <- user.contestRole)
      UserContestJdbc.createMembership(id, contestId, role)

    user.copy(
      id = Some(id),
      isRoot = root,
      roles = user.roles ++ Set(USER_ID_PREFIX + id) ++ (if (root) Set(ROOT_ROLE) else Set.empty)
    )
  }

  /** Updates the account's name and language; roles are per contest, set with
    * [[UserContestJdbc.updateRole]], the email with [[setEmail]], the wiki account with
    * [[setWikiAccount]].
    */
  def updateUser(
      id: Long,
      fullname: String,
      lang: Option[String]
  )(implicit session: DBSession): Unit =
    updateById(id)
      .withAttributes(
        "fullname" -> fullname,
        "lang" -> lang
      )

  /** A new account's auth version: random and non-zero, so that no session from before S2
    * (version 0) resolves to it, nor, most likely, any other stale one (H2).
    */
  def newAuthVersion(): Int = 1 + secureRandom.nextInt(1 << 30)

  /** The SQL that adds one to users.auth_version, back to 1 at Int's maximum (read as an Int;
    * never reached in practice, a bump a sign-in at most).
    */
  val BumpAuthVersion: SQLSyntax = sqls"IF(auth_version >= 2147483646, 1, auth_version + 1)"

  /** Sets the wiki account (None: none); a changed one is unverified, and the account's
    * sessions end (auth_version + 1): one signed in by the old name, or one from before S2 that
    * named the new one, must not act as this account (H2).
    */
  def setWikiAccount(id: Long, wikiAccount: Option[String])(implicit session: DBSession): Unit =
    sql"""UPDATE users SET
            wiki_account_verified_at = IF(wiki_account <=> $wikiAccount, wiki_account_verified_at, NULL),
            auth_version = IF(wiki_account <=> $wikiAccount, auth_version, $BumpAuthVersion),
            wiki_account = $wikiAccount
          WHERE id = $id""".update.apply()

  /** Sets the email (blank: none), verified now if `verified`, else unverified. Only an
    * accepted link proves an address ([[services.AccountTokenService]]); an admin's fix of an
    * invitee's address leaves it unverified.
    */
  def setEmail(id: Long, email: String, verified: Boolean, byAdmin: Boolean = false)(implicit
      session: DBSession): Unit = {
    val stored = storedEmail(email)
    // a changed address ends the account's sessions (auth_version + 1): see setWikiAccount. An
    // address a non-root admin set is marked (V96, [[emailSetByAdmin]]); a proved one, or one
    // root or its owner set, is not
    sql"""UPDATE users SET
            auth_version = IF(email <=> $stored, auth_version, $BumpAuthVersion),
            email = $stored, email_verified_at = IF($verified, NOW(3), NULL),
            email_set_by_admin_at = IF($byAdmin AND NOT $verified, NOW(3), NULL)
          WHERE id = $id""".update.apply()
  }

  /** Whether a non-root admin set the account's current address and its owner hasn't proved it
    * since (`users.email_set_by_admin_at`, V96; [[services.UserService.invitationRefused]]).
    */
  def emailSetByAdmin(id: Long)(implicit session: DBSession): Boolean =
    sql"SELECT email_set_by_admin_at IS NOT NULL FROM users WHERE id = $id".map(_.boolean(1)).single.apply()
      .contains(true)

  /** The other non-deleted accounts with the wiki account (compared as the column's
    * collation does: case-insensitively).
    */
  def otherAccountsWithWikiAccount(id: Long, wikiAccount: String)(implicit session: DBSession): Seq[User] =
    findByAccount(wikiAccount).filter(u => u.deletedAt.isEmpty && !u.id.contains(id))

  /** The longest name of a person stored (V2's `users.fullname`, VARCHAR(255) utf8mb4), in characters. */
  val FullnameMaxLength = 255

  /** The longest email stored (`users.email`, VARCHAR(190) since V2; `account_token.email`, V77), in characters. */
  val EmailMaxLength = 190

  /** The longest user name MediaWiki takes. */
  val WikiAccountMaxLength = 85

  /** Characters MediaWiki refuses in a user name: those no title may hold, its
    * `$wgInvalidUsernameCharacters` (`@`, `:`, `=`), and `/` (a subpage).
    */
  private val InvalidWikiAccountChars: Set[Char] = "#<>[]|{}/@:=".toSet

  /** A wiki account name as MediaWiki stores it (N4): without a `User:` prefix, underscores as
    * spaces, runs of spaces as one, trimmed (also of pasted spaces, [[LoginText.clean]]), the
    * first letter upper case. Left: a message key
    * (an invalid character, a control character, too long). Right(None): blank.
    */
  def normalizeWikiAccount(input: String): Either[String, Option[String]] = {
    // one normalisation for names stored here and the CoI filter's keys (L5): CoiMembers.normalize
    // (title case of the first letter, as MediaWiki: Georgian Mkhedruli stays, `ǆ` becomes `ǅ`)
    val normalized = CoiMembers.normalize(input)
    if (normalized.isEmpty) Right(None)
    else if (normalized.exists(c => InvalidWikiAccountChars.contains(c) || Character.isISOControl(c)))
      Left("wiki.account.invalid")
    else if (normalized.codePointCount(0, normalized.length) > WikiAccountMaxLength) Left("wiki.account.invalid")
    else Right(Some(normalized))
  }

  /** The user's colour mode ([[controllers.Theme]]): one of its three values only. */
  def updateTheme(id: Long, theme: Theme)(implicit session: DBSession): Unit =
    updateById(id)
      .withAttributes("theme" -> theme.value)

  /** The user's colour set ([[controllers.Style]]): one of its three values, or none, "As the
    * contest" (NULL).
    */
  def updateStyle(id: Long, style: Option[Style])(implicit session: DBSession): Unit = {
    withSQL {
      update(User).set(column.style -> style.map(_.value)).where.eq(column.id, id)
    }.update.apply()
    ()
  }

  /** How the user's tile galleries load their files ([[controllers.TileLoading]]): one of its values only. */
  def updateTileLoading(id: Long, loading: TileLoading)(implicit session: DBSession): Unit = {
    withSQL {
      update(User).set(column.tileLoading -> loading.value).where.eq(column.id, id)
    }.update.apply()
    ()
  }

  /** Switches the trial `flag` ([[controllers.FeatureFlag]]) on or off in the account's own row, its other flags kept:
    * in the caller's transaction, the row locked first, so two switches at once don't lose one. Only for an active
    * root account (`is_root`, not retired), as the row is when locked; for any other, nothing is written. Whether it
    * was written.
    */
  def setFeatureFlag(id: Long, flag: FeatureFlag, on: Boolean)(implicit session: DBSession): Boolean = {
    val current = sql"""SELECT feature_flags FROM users WHERE id = $id AND is_root = TRUE AND deleted_at IS NULL
                         FOR UPDATE""".map(rs => FeatureFlag.parse(rs.stringOpt(1))).single.apply()
    current.exists { flags =>
      val stored = FeatureFlag.stored(if (on) flags + flag else flags - flag)
      withSQL {
        update(User).set(column.featureFlags -> stored).where.eq(column.id, id)
      }.update.apply() == 1
    }
  }

  /** Whether nobody has ever held the account: no password, no email, its wiki account never verified and no
    * Google or Wikimedia identity ever linked, tombstones included. Its wiki account's user may then have it by
    * name ([[services.oauth.IdentityLinker]]), and no one loses it when it is retired
    * ([[services.UserService.isPlaceholder]]). No password and nothing verified alone don't say so: a shared link
    * accepted with an identity leaves both ([[services.AccountTokenService.acceptLinkByProvider]]).
    */
  def unclaimed(account: User)(implicit session: DBSession): Boolean =
    nothingHeld(account) && !UserIdentityJdbc.everLinked(account.getId)

  /** [[unclaimed]]'s part in the account's own row; its identities are the other. */
  def nothingHeld(account: User): Boolean =
    account.password.isEmpty && account.emailLo.isEmpty && !account.wikiAccountVerified

  /** Whether someone who didn't prove the account's email may hold it (L2): root isn't given to it. The email is
    * unverified, and there is a password, or an identity (a shared link accepted with it): one unlinked since too,
    * as its holder may still be signed in, and a grant ends no session. A verified wiki account is proof only for an
    * account without an email (and a password): the holder of a shared link may link a Wikimedia account of their
    * own and take its name ([[setVerifiedWikiAccount]]), which says nothing about the address on the account. So a
    * person who only signs in with Wikimedia, and whose email an admin typed in, accepts one mailed link first.
    * An invitee nobody has ever signed in as is not unproven.
    */
  def rootUnproven(account: User)(implicit session: DBSession): Boolean =
    !account.emailVerified && (account.password.nonEmpty ||
      !(account.emailLo.isEmpty && account.wikiAccountVerified) && UserIdentityJdbc.everLinked(account.getId))

  /** Root's change of another account's users.is_root (the edit page's Root field), decided and
    * written in one transaction with the actor's and the target's rows locked by primary key, in
    * id order, retried on a deadlock ([[WriteTx.write]]). Refused (a message key, nothing
    * written) if `actor`, as read with the session, is no longer an active root or that session has
    * ended since (another `auth_version`), or is the target, or the target is gone
    * (`root.changed.meanwhile`); a grant to a deleted account (the same), or to one
    * whose holder may be someone else ([[rootUnproven]], `root.needs.verified.email`: an admin's
    * password set, which unverifies the email, or a shared link's use may have landed since the
    * form was checked). Right(false): the account
    * already was as asked (another root's change came first), nothing written. A removal always
    * leaves a root: the actor, an active root other than the target, re-read under its lock.
    * `shownEmail`: the account's address as the page showed it, by which root chose the account;
    * another one now is refused (`user.email.changed.meanwhile`).
    */
  def setRootLocked(actor: User, targetId: Long, root: Boolean,
      onChanged: DBSession => Unit = _ => (), shownEmail: Option[String] = None): Either[String, Boolean] =
    WriteTx.write { implicit session =>
      val actorId = actor.getId
      val rows = sql"""SELECT id, is_root, deleted_at IS NULL AS active, auth_version
                       FROM users WHERE id IN ($actorId, $targetId) ORDER BY id FOR UPDATE"""
        .map(rs =>
          rs.long("id") -> ((rs.boolean("is_root"), rs.boolean("active"), rs.int("auth_version"))))
        .list()
        .toMap
      val actorActiveRoot = rows.get(actorId).exists { case (isRoot, active, version) =>
        isRoot && active && version == actor.authVersion
      }
      rows.get(targetId) match {
        case _ if actorId == targetId || !actorActiveRoot => Left("root.changed.meanwhile")
        case None                                         => Left("root.changed.meanwhile")
        case Some((isRoot, _, _)) if isRoot == root       => Right(false)
        case Some((_, active, _)) if root && !active      => Left("root.changed.meanwhile")
        case Some(_) if shownEmail.exists(shown => !findById(targetId).exists(_.emailLo == shown)) =>
          Left("user.email.changed.meanwhile")
        // the account as stored, read after its lock: an acceptance and a password set take it too
        case Some(_) if root && findById(targetId).exists(rootUnproven(_)) =>
          Left("root.needs.verified.email")
        case Some(_) =>
          // a root taken away takes its trials with it (controllers.FeatureFlag): granted again, it starts with none
          sql"""UPDATE users SET is_root = $root, feature_flags = IF($root, feature_flags, '')
                WHERE id = $targetId""".update.apply()
          // the caller's account change log entry, in this transaction
          onChanged(session)
          Right(true)
      }
    }

  /** Stores a hash made by [[PasswordHasher.hash]] (to hash before writing anything else), one's own
    * change: only while the account is as `proven`, read with the session and the current password
    * checked ([[lockUnchanged]]), and may use a password (`passwords`, asked under that lock: the switches may have
    * gone off since the form was checked), in the caller's transaction. A new password ends every session of the account
    * (auth_version + 1, S3); the new version, for the session that changed it to stay signed in with, or why nothing
    * was stored. API tokens stay (the user's decision: like MediaWiki's
    * bot passwords). A hash upgrade of the same password ([[replaceHash]]) ends none. In the
    * caller's quiet session ([[TxRunner.quiet]]): the statement binds the hash.
    */
  def setPasswordHash(proven: User, hash: String, passwords: PasswordUse)(implicit q: QuietSession): HashChange = {
    // the quiet session, for the statements below
    implicit val session: DBSession = q.session
    lockUnchanged(proven).fold[HashChange](HashAccountChanged) { account =>
      val id = account.getId
      if (!passwords.allowed(id)) HashNotAllowed
      else {
        sql"UPDATE users SET password = $hash, auth_version = $BumpAuthVersion WHERE id = $id".update.apply()
        authVersionOf(id).fold[HashChange](HashAccountChanged)(HashStored(_))
      }
    }
  }

  /** What [[setPasswordHash]] did. */
  sealed trait HashChange

  /** Stored; the account's new session version. */
  final case class HashStored(authVersion: Int) extends HashChange

  /** Nothing: the account isn't as the session found it (it may have changed hands). */
  case object HashAccountChanged extends HashChange

  /** Nothing: the account may use no password. */
  case object HashNotAllowed extends HashChange

  /** Ends every session of the account (auth_version + 1), in the caller's transaction, with the
    * write it belongs to if any: "sign out everywhere", root's "end sessions" (S3). The new
    * version; None if there is no such account.
    */
  def endSessionsIn(id: Long)(implicit session: DBSession): Option[Int] = {
    sql"UPDATE users SET auth_version = $BumpAuthVersion WHERE id = $id".update.apply()
    authVersionOf(id)
  }

  /** Marks the account's wiki account verified, if it is `wikiAccount` (as the column compares):
    * a Wikimedia sign-in by that very name proved it (services.oauth.IdentityLinker). The name
    * stays, so no session ends.
    */
  def verifyWikiAccount(id: Long, wikiAccount: String)(implicit session: DBSession): Unit =
    sql"""UPDATE users SET wiki_account_verified_at = NOW(3)
          WHERE id = $id AND wiki_account = $wikiAccount AND wiki_account_verified_at IS NULL""".update.apply()

  /** Clears the wiki account's verification: the Wikimedia account that proved it was renamed
    * (M1), so the name may now be someone else's.
    */
  def unverifyWikiAccount(id: Long)(implicit session: DBSession): Unit =
    sql"UPDATE users SET wiki_account_verified_at = NULL WHERE id = $id".update.apply()

  /** Why [[setVerifiedWikiAccount]] set nothing: `reason` for the log. */
  sealed abstract class WikiAccountRefusal(val messageKey: String, val reason: String)
  case object WikiAccountTaken extends WikiAccountRefusal("oauth.linked.wiki.taken", "wiki_account_taken")
  case object WikiAccountOther extends WikiAccountRefusal("oauth.wiki.ask.organizer", "other_wiki_account")

  /** Sets the account's wiki account to `wikiAccount` (normalised, [[normalizeWikiAccount]]),
    * verified now: its holder linked that Wikimedia account from their own profile and confirmed
    * (B4). In the caller's transaction, the account's row locked: only if its wiki account is
    * empty or already this name, and no other account has the name. A changed name ends the
    * account's sessions, as [[setWikiAccount]]; the new version, for the session that changed it
    * to stay signed in with.
    */
  def setVerifiedWikiAccount(id: Long, wikiAccount: String)(implicit
      session: DBSession): Either[WikiAccountRefusal, Int] = {
    val current =
      sql"SELECT wiki_account FROM users WHERE id = $id FOR UPDATE".map(_.stringOpt(1)).single.apply().flatten
        .map(_.trim).filter(_.nonEmpty)
    if (current.exists(c => normalizeWikiAccount(c).toOption.flatten.forall(_ != wikiAccount))) Left(WikiAccountOther)
    else if (sql"""SELECT EXISTS(SELECT 1 FROM users WHERE wiki_account = $wikiAccount AND id <> $id
                     AND deleted_at IS NULL)""".map(_.boolean(1)).single.apply().contains(true)) Left(WikiAccountTaken)
    else {
      // MariaDB assigns left to right: the version reads the old name, as in setWikiAccount
      sql"""UPDATE users SET
                wiki_account_verified_at = NOW(3),
                auth_version = IF(wiki_account <=> $wikiAccount, auth_version, $BumpAuthVersion),
                wiki_account = $wikiAccount
              WHERE id = $id""".update.apply()
      authVersionOf(id).toRight(WikiAccountOther)
    }
  }

  /** Of the accounts `ids`, those not deleted, read under a shared lock on each one's users row
    * (in id order) until the transaction ends: the re-check of every `round_user` insert (the
    * existing accounts plan's A-4, "Retire vs round_user inserts"). The insert's foreign key takes
    * the same shared lock anyway (V37); taken first, a retirement either committed before it (the
    * account is left out here) or waits until the insert commits, and then sees the account's
    * `round_user` row and is refused ([[services.AccountRetirement]]). A locking read, so it reads
    * the latest committed row, never an older snapshot.
    */
  def lockLive(ids: Seq[Long])(implicit session: DBSession): Set[Long] =
    if (ids.isEmpty) Set.empty
    else
      sql"""SELECT id, deleted_at IS NULL FROM users WHERE id IN (${ids.distinct.sorted}) ORDER BY id LOCK IN SHARE MODE"""
        .map(rs => rs.long(1) -> rs.boolean(2)).list.apply().collect { case (id, true) => id }.toSet

  /** Of the accounts `ids`, those not deleted ([[lockLive]], its shared lock on each one's users row) whose membership
    * of the contest is exactly the jury role, read under a shared lock on those `user_contest` rows until the
    * transaction ends: the re-check of every path that gives a juror new tasks (round creation, the review's jurors,
    * add juror, reassign, jurors per file; the remove-member plan's PR 1). In the lock order of secure-coding §14:
    * `users`, then `user_contest`, every users row before any membership. A role change (Edit user) takes the
    * account's row for update first, so it either committed before (a juror set to "No role" is left out here) or
    * waits for this transaction to commit. The users rows' shared locks decide it: every writer of a membership
    * (a role change, an add, an invitation's acceptance, a join, a retirement) holds its account's users row for
    * update, and the pool reads at READ COMMITTED, so a plain read of the memberships would see the same. Their shared
    * lock is kept as a second line, for a membership writer that might one day skip the users row.
    */
  def lockLiveJurors(contestId: Long, ids: Seq[Long])(implicit session: DBSession): Set[Long] = {
    val live = lockLive(ids)
    if (live.isEmpty) Set.empty
    else
      sql"""SELECT user_id, role FROM user_contest WHERE contest_id = $contestId AND user_id IN (${live.toSeq.sorted})
            ORDER BY user_id LOCK IN SHARE MODE"""
        .map(rs => rs.long(1) -> rs.string(2)).list.apply().collect { case (id, JURY_ROLE) => id }.toSet
  }

  /** Every account but the deleted ones (root's all users page). */
  def findAllLive()(implicit session: DBSession): Seq[User] =
    findAllBy(isNotDeleted)

  /** Whether `account` is a protected target (contest series plan §3.3): root, or a holder of an
    * unrevoked grant of "Series admin", live or not (waiting for root's confirmation, its series
    * retired: a grant that could come back protects its holder meanwhile; the security review of
    * #140, M1). Only root edits, links, invites, retires or joins it, or changes its roles; non-root
    * actors never act on it (one's own account aside). On write paths, read under the account's row
    * lock ([[lockRow]]).
    */
  def isProtectedTarget(account: User)(implicit session: DBSession): Boolean =
    account.isRoot || account.hasRole(ROOT_ROLE) || account.id.exists(SeriesAdminJdbc.hasHeldGrant(_))

  /** Those of `accounts` that are protected targets ([[isProtectedTarget]]), by id, in one query. */
  def protectedTargets(accounts: Seq[User])(implicit session: DBSession): Set[Long] =
    accounts.filter(a => a.isRoot || a.hasRole(ROOT_ROLE)).flatMap(_.id).toSet ++
      SeriesAdminJdbc.withHeldGrant(accounts.flatMap(_.id))

  /** Whether `accountId` holds an unrevoked grant (live or not) on the contest's series: then no
    * one but root adds it as a Juror there, or removes or downgrades its Admin row (the role
    * writes, contest series plan §3.3; protection counts a grant that may come back, as
    * [[isProtectedTarget]]).
    */
  def seriesProtected(accountId: Long, contestId: Long)(implicit session: DBSession): Boolean =
    SeriesAdminJdbc.holdsGrantOnContest(accountId, contestId)

  /** The account's row, locked until the transaction ends. */
  def lockRow(id: Long)(implicit session: DBSession): Option[User] =
    sql"SELECT ${u.result.*} FROM ${User as u} WHERE ${u.id} = $id FOR UPDATE".map(User(u.resultName)).single.apply()

  /** [[lockRow]] of the account a proof (a session, a password, a mailed link) was checked for, `proven` as read with
    * it, if it is unchanged since ([[User.unchangedSince]]); None: it was handed over or its sessions ended meanwhile,
    * and whatever rests on that proof writes nothing and gives no session (docs/security/secure-coding.md §15).
    */
  def lockUnchanged(proven: User)(implicit session: DBSession): Option[User] =
    lockRow(proven.getId).filter(_.unchangedSince(proven))

  private def authVersionOf(id: Long)(implicit session: DBSession): Option[Int] =
    sql"SELECT auth_version FROM users WHERE id = $id".map(_.int(1)).single.apply()

  /** The first account of an empty installation (P20, [[controllers.LoginController.setup]]): root,
    * its email taken as verified (the operator's). None, creating nothing, if any account exists.
    * Under a named lock, in the caller's quiet auto-commit session ([[TxRunner.quiet]]: the insert
    * binds the hash), so that the insert is committed before the lock is released: of two
    * concurrent setups, the second sees the first's account.
    */
  def createFirstRoot(email: String, passwordHash: String)(implicit q: QuietSession): Option[User] = {
    // the quiet session, for the statements below
    implicit val session: DBSession = q.session
    val locked = sql"SELECT GET_LOCK('wlxjury.setup', 10)".map(_.intOpt(1)).single.apply().flatten.contains(1)
    try {
      val empty = locked && sql"SELECT COUNT(*) FROM users".map(_.long(1)).single.apply().contains(0L)
      if (!empty) None
      else
        Some(createWithHash(User(fullname = "", email = email, password = Some(passwordHash), isRoot = true,
          createdAt = Some(ZonedDateTime.now), emailVerifiedAt = Some(ZonedDateTime.now),
          authVersion = newAuthVersion())))
    } finally if (locked) sql"SELECT RELEASE_LOCK('wlxjury.setup')".map(_.intOpt(1)).single.apply()
  }

  def loadJurors(contestId: Long)(implicit session: DBSession): Seq[User] =
    contestMembers(contestId, roles = Some(Seq(JURY_ROLE)))

  def loadJurors(contestId: Long, jurorIds: Seq[Long])(implicit session: DBSession): Seq[User] =
    contestMembers(contestId, roles = Some(Seq(JURY_ROLE)), ids = Some(jurorIds))

  def findByContestAndRoles(contestId: Long, roles: Seq[String])(implicit session: DBSession): Seq[User] =
    contestMembers(contestId, roles = Some(roles))

}

/** What an account has in one contest ([[User.workInContest]]): the rounds it is assigned to or voted in, its vote
  * rows there (set aside and orphaned included) and its comments there.
  */
final case class WorkInContest(rounds: Long, votes: Long, comments: Long) {
  def isEmpty: Boolean = rounds == 0 && votes == 0 && comments == 0
}
