package controllers

import db.scalikejdbc.{AccountJoinJdbc, AccountToken, TxRunner, User}
import play.api.Logger
import play.api.i18n.{I18nSupport, Lang}
import play.api.mvc._
import scalikejdbc.DBSession
import services.{AccountNotices, ShareLinkService}

/** Where a sign-in leads, for the password ([[LoginController]]) and the Google and Wikimedia
  * sign-ins ([[OAuthController]]): one session model (S2/S3) for both.
  */
trait LoginResults { this: Secured with I18nSupport =>

  def themeCookies: ThemeCookies

  /** The runner of the sign-in's reads ([[signedIn]]). */
  def tx: TxRunner

  def noStore(result: Result): Result =
    result.withHeaders(CACHE_CONTROL -> "no-store")

  /** The user's start page: a page of their role, else a page saying why there is none. */
  def indexRedirect(user: User)(implicit request: RequestHeader): Result = {
    user match {
      case u if u.hasAnyRole(User.ORG_COM_ROLES) =>
        Redirect(routes.RoundController.currentRoundStat())
      case u if u.hasAnyRole(User.JURY_ROLES) =>
        // an open round of the current contest, else of the juror's latest other contest with
        // one (last year's membership has none): the session goes on in that contest
        // one read: the round, else the "no round" page's facts
        tx.read { implicit s =>
          JurorContests
            .firstOpenRound(u)
            .fold {
              // a state, not an error: the juror waits for a round
              JurorContests.noRoundPageOf(u)
            } { round =>
              val inRound = Secured.inContest(u, round.contestId)
              // all the juror's files, in their order
              () => Secured.switchingContest(u, inRound)(Redirect(RoundList.landing(round, inRound).pageUrl(1)))
            }
        }()
      case u if u.hasRole(User.ROOT_ROLE) =>
        Redirect(routes.ContestController.list())
      case u if u.hasAnyRole(User.ADMIN_ROLES) =>
        Redirect(routes.UserController.users(u.contestId))
      case u if Secured.seriesLanding(u).nonEmpty =>
        // a series admin without a real role here: their series page (contest series plan §3.3)
        Secured.seriesLanding(u).fold(Redirect(routes.LoginController.index))(id =>
          Redirect(routes.SeriesController.seriesHome(id)))
      case _ =>
        // the reason (not a member, an inactive membership, no role) is derived
        onUnAuthorized(user, request, Secured.denialOf(rolePermission(Secured.ViewerRoles)))
    }
  }

  /** A new session of `user` (as read when the sign-in was checked: its auth version is the one
    * the session carries), named `login` (resolved in the sign-in's read), in `contestId` if they
    * are an active member of it,
    * else in the latest contest where they may see a page; issued now, persistent if `keep`
    * ([[SessionLifetime]]). It replaces the whole session: nothing of a signed-out one (an OAuth
    * sign-in's flow keys, another account's sign-in) stays.
    */
  def signedIn(user: User, login: DBSession => String, returnTo: Option[String], keep: Boolean,
      contestId: Option[Long] = None)(implicit request: RequestHeader): Result =
    // an account an account join retires (J-2) signs in no more while the join runs: its sessions
    // ended with the join's first step, and its votes would stay behind on it. Read with the
    // account's notices and its contests with the series' reach, in one read
    tx.read { implicit s =>
      if (user.id.exists(id => AccountJoinJdbc.retiring(Seq(id)).nonEmpty)) None
      else
        // adds from other admins' search the owner hasn't dismissed in this browser: a bar on every
        // page leads to them (services.AccountNotices)
        Some(Secured.orOnFailure("account_notices_unavailable", user, "-", false)(
          AccountNotices.pendingFor(request, user).nonEmpty) ->
          // with the series' reach (contest series plan §3.3): a user with only series reach has no
          // contest and lands on their series page (indexRedirect)
          (Secured.withSeries(user, contestId.map(_.toString)), login(s)))
    } match {
      case None =>
        LoginResults.accountLogger.info(s"sign_in_refused accountId=${user.getId} reason=account_join")
        noStore(Forbidden(views.html.errorPage(None, "error.title", "account.join.signin.refused")(
          messagesApi.preferred(request), request)))
      case Some((notices, (latest, name))) => startSession(user, name, returnTo, keep, latest, notices)
    }

  /** [[signedIn]] for an account that has just accepted `link`, with a password or a provider's identity: to the
    * start page (a redirect: a reload must not post the form again), in the link's contest if it has one. Kept
    * signed in, the sign-in form's default, as there is no checkbox; an account without an email (a shared link's)
    * signs in by its wiki account.
    */
  def signedInByLink(account: User, link: AccountToken)(implicit request: RequestHeader): Result =
    signedIn(account, implicit s => ShareLinkService.loginName(account).getOrElse(account.emailLo),
      Some(routes.LoginController.index.url), keep = true, link.contestId)

  private def startSession(user: User, login: String, returnTo: Option[String], keep: Boolean,
      latest: User, notices: Boolean)(implicit request: RequestHeader): Result = {
    // defensive: withSeries already picks an active membership; kept should its rules change
    val inContest = Secured.permitted(latest, _.hasAnyRole(Secured.ViewerRoles)).getOrElse(latest)
    val sessionData = Secured.signedInSession(user, login, keep) ++
      inContest.contestId.map(id => Secured.CurrentContestId -> id.toString) ++
      Option.when(notices)(AccountNotices.SessionKey -> "1")
    // always a redirect (303), never a page in answer to the sign-in's POST: reloading such a
    // page posted the form again, and its own forms (Sign out, a contest switch) failed CSRF,
    // since this session has no token until a GET renders one. The start page (index) runs
    // indexRedirect in the new session
    // never back to "already signed in" (a signed-out visit to it keeps it as the returnTo)
    val nextPage = Redirect(Secured.safeLocalPath(returnTo)
      .filterNot(_ == routes.LoginController.signedInPage.url)
      .getOrElse(routes.LoginController.index.url))
    val result = nextPage.withSession(sessionData: _*)
    // the user's colour mode, if they chose one, follows them to this browser
    val withTheme = themeCookies.setStored(result, user.theme)
    user.lang.fold(withTheme)(l => withTheme.withLang(Lang(l)))
  }
}

object LoginResults {
  private[controllers] val accountLogger = Logger("security.account")
}
