package controllers

import db.scalikejdbc.{PoolTxRunner, Round, User}
import modules.RequestTiming
import play.api.Logging
import play.api.libs.json.Json
import play.api.mvc._
import services.GalleryService
import ua.org.wikimedia.wlx.jury.ContestJury

import scala.concurrent.{ExecutionContext, Future}

/** Base class of the controllers with secured actions: the action builders (`withAuth` and the others), and what a
  * refused request is answered with. The session's user and the decisions are [[Secured]]'s.
  */
abstract class SecuredController(cc: ControllerComponents) extends AbstractController(cc) with Logging {

  type Permission = User => Boolean

  /** @param request
    *   HTTP request with username set in session
    * @return
    *   optional user from database, in the session's current contest
    */
  def userFromRequest(request: RequestHeader): Option[User] = Secured.sessionUserOf(request)

  /** To the login page, which comes back here after signing in: a GET's page only. A
    * request sent by script ([[Secured.isScriptRequest]]) gets a JSON 401 instead, so that
    * a fragment loaded into a page is not replaced by the login page.
    */
  def onUnAuthenticated(request: RequestHeader): Result =
    if (Secured.isScriptRequest(request)) Results.Unauthorized(Json.obj("error" -> "unauthenticated"))
    else
      Results.Redirect(
        routes.LoginController.login(Secured.safeLocalPath(Option.when(request.method == "GET")(request.uri)))
      )

  /** The denial page (403): what the page needs, what the user has, a useful destination
    * and the reference of the denial's log line ([[Secured.logDenial]]); `notice`, what the
    * request did before it was refused; `back`, a local page to go back to (a refusal that is no
    * matter of access: a stopped round's comment, back to the file's large view).
    */
  def onUnAuthorized(user: User, request: RequestHeader, denial: Secured.Denial = Secured.Denial.empty,
      notice: Option[String] = None, back: Option[String] = None): Result = {
    val reference = Secured.logDenial(user, request, denial)
    // a destination is a help, not the page: none if it can't be found (a database error)
    val suggestion = Secured.orOnFailure[Option[Secured.AccessSuggestion]](
      "denial_suggestion_unavailable", user, reference, None)(suggestedAccess(user)(request))
    val safeReturnTo = Secured.safeLocalPath(Option.when(request.method == "GET")(request.uri))
    val messages = cc.messagesApi.preferred(request)
    val reason = Secured.denialReason(user, denial)
    // a stopped round's page says nothing of roles
    val roles =
      if (reason == "round_stopped") Secured.DeniedRoles.Unknown
      else Secured.deniedRolesOrUnknown(user, denial, reference, deniedContests)
    Results.Forbidden(
      views.html.accessDenied(
        user,
        suggestion,
        safeReturnTo,
        denial.copy(reason = Some(reason)),
        roles,
        reference,
        Secured.referenceTime(),
        notice,
        back.flatMap(url => Secured.safeLocalPath(Some(url))),
        // a series admin's series, named (a help, not the page: none on a database error)
        Secured.orOnFailure[Seq[(String, Option[String])]]("denial_series_unavailable", user, reference, Nil)(
          Secured.seriesDenial(user, denial)
        )
      )(request.flash, messages, request)
    )
  }

  /** The contests of these ids, for the denial page's roles ([[Secured.deniedRoles]]). */
  protected def deniedContests(ids: Seq[Long]): Seq[ContestJury] = Secured.contestsByIds(ids)

  /** [[onUnAuthorized]] for JSON endpoints: the same log line, a JSON body, no suggestion. */
  def onUnAuthorizedJson(user: User, request: RequestHeader, denial: Secured.Denial = Secured.Denial.empty): Result = {
    val reference = Secured.logDenial(user, request, denial)
    Results.Forbidden(Json.obj("error" -> "forbidden", "reference" -> reference))
  }

  /** The answer to a round's view with a user's votes that [[services.GalleryService.viewAs]]
    * refuses: another user's votes (or all jurors' together) a denial (403); an organiser's
    * view as a user who is not a juror of the round, not found (404).
    */
  def viewAsRefused(user: User, round: Round, refusal: GalleryService.ViewAs, json: Boolean)(implicit
      request: RequestHeader
  ): Result =
    refusal match {
      case GalleryService.ViewAs.NotRoundJuror =>
        if (json) Secured.jsonError(NOT_FOUND, "juror_not_found", Some(user))
        else
          Results.NotFound(
            views.html.errorPage(Some(user), "error.title", "error.juror.not.found")(
              cc.messagesApi.preferred(request), request)
          )
      case _ =>
        val denial = Secured.Denial
          .round(round, User.ADMIN_ROLES ++ User.ORG_COM_ROLES)
          .copy(reason = Some(GalleryService.OtherUsersVotesReason))
        if (json) onUnAuthorizedJson(user, request, denial) else onUnAuthorized(user, request, denial)
    }

  /** A juror's gallery or large view of a round not open to them now
    * ([[services.GalleryService.RoundState]], DG7 of the support diagnostics plan): a 200 page
    * saying so, with links to their open rounds (`openRounds`), and a Reload button for a state
    * that passes shortly (to `back`, else to this page if it was a GET); `commentLost`: from a
    * comment's send, which says the comment was not saved; to a script, the vote path's 409 `round_closed` (what vote-errors.js
    * reads) with the state's `reason`. A state, not a denial: no `security.authz` line, but one
    * INFO line on `round.access` ([[services.GalleryService.accessRefusedLine]]).
    */
  def roundStateResult(user: User, round: Round, state: GalleryService.RoundState, openRounds: Seq[Round],
      json: Boolean, back: Option[String] = None, commentLost: Boolean = false)(
      implicit request: RequestHeader): Result = {
    GalleryService.accessLogger.info(GalleryService.accessRefusedLine(state, round, user))
    if (json) Results.Conflict(Json.obj("error" -> "round_closed", "reason" -> state.reason))
    else {
      // the page to try again: `back` (a comment's file in the large view), else this page if a GET
      val reload = Option.when(GalleryService.RoundState.Transient(state))(
        back.orElse(Option.when(request.method == "GET")(request.uri))).flatten
      Results.Ok(views.html.roundState(user, round, state.reason, openRounds.filterNot(_.id == round.id), reload,
        commentLost)(
        cc.messagesApi.preferred(request), request))
    }
  }

  /** A useful destination from an active membership, the current contest's first: the
    * contest's files if the user may view them, else a gallery of one of its active rounds.
    */
  protected def suggestedAccess(user: User)(implicit request: RequestHeader): Option[Secured.AccessSuggestion] = {
    val memberships = user.userContests
      .filter(_.opens)
      .sortBy(membership => if (user.contestId.contains(membership.contestId)) 0 else 1)

    // the denial page's read, after any read of the refused action: the rounds of the memberships up to the first
    // that gives a destination
    PoolTxRunner.read { implicit s =>
      memberships.iterator.flatMap { membership =>
        val memberUser = user.inContest(membership)
        if (memberUser.canViewContestFiles(membership.contestId))
          Some(
            Secured.AccessSuggestion(
              routes.GalleryController.contestFiles(membership.contestId).url,
              "access.denied.suggested.files",
              Some(membership.contestId),
              None,
              Seq.empty
            )
          )
        else {
          val rounds = Round.activeRounds(memberUser)
          rounds.headOption.map { round =>
            val url = RoundList.landing(round, memberUser).pageUrl(1)
            Secured.AccessSuggestion(url, "access.denied.suggested.gallery", Some(membership.contestId), Some(round),
              rounds)
          }
        }
      }.nextOption()
    }
      // a series admin: their series page (contest series plan §3.3, "Menu and hints")
      .orElse(Secured.seriesLanding(user).map(id =>
        Secured.AccessSuggestion(routes.SeriesController.seriesHome(id).url, "access.denied.suggested.series", None,
          None,
          Seq.empty)))
  }

  def withAuth(
      permission: Permission = rolePermission(Secured.ViewerRoles)
  )(f: => User => Request[AnyContent] => Result): EssentialAction =
    authenticated(permission, onUnAuthorized(_, _, _))(f)

  /** [[withAuth]] for a form that a script may post as well (async-form.js, `data-async-form`):
    * a denial of a script request ([[Secured.isScriptRequest]]) is a JSON 403
    * ([[onUnAuthorizedJson]]) instead of the denial page; signed out it is a JSON 401 already
    * ([[onUnAuthenticated]]). A form posted without script gets [[withAuth]]'s answers.
    */
  def withAuthForm(
      permission: Permission = rolePermission(Secured.ViewerRoles)
  )(f: => User => Request[AnyContent] => Result): EssentialAction =
    authenticated(permission,
      (user, request, denial) =>
        if (Secured.isScriptRequest(request)) onUnAuthorizedJson(user, request, denial)
        else onUnAuthorized(user, request, denial))(
      f)

  private def authenticated(permission: Permission, denied: (User, RequestHeader, Secured.Denial) => Result)(
      f: => User => Request[AnyContent] => Result): EssentialAction =
    Security.Authenticated(r => RequestTiming.within(r)(userFromRequest(r)), onUnAuthenticated) { user =>
      Action { request =>
        RequestTiming.within(request) {
          checked(user, permission).fold(
            denied(user, request, _),
            permittedUser =>
              Secured.styled(permittedUser, request)(styledRequest =>
                Secured.switchingContestAround(user, permittedUser)(f(permittedUser)(styledRequest))(styledRequest))
          )
        }
      }
    }

  /** [[withAuth]] for JSON endpoints polled by script: signed out is a JSON 401 and a
    * denial a JSON 403 ([[onUnAuthorizedJson]]) instead of the login redirect and the
    * denial page, and the session's contest is never switched.
    */
  def withAuthJson(
      permission: Permission = rolePermission(Secured.ViewerRoles)
  )(f: => User => Request[AnyContent] => Result): EssentialAction =
    Action { request =>
      RequestTiming.within(request) {
        userFromRequest(request).fold[Result](Results.Unauthorized(Json.obj("error" -> "unauthenticated"))) { user =>
          checked(user, permission).fold(onUnAuthorizedJson(user, request, _), permittedUser => f(permittedUser)(request))
        }
      }
    }

  /** [[withAuthJson]] for script requests that run slow blocking JDBC work: on `ec` (the
    * blocking dispatcher), as [[withAuthOn]]; never switching the session's contest.
    */
  def withAuthJsonOn(ec: ExecutionContext, maxBodyBytes: Option[Long] = None)(
      permission: Permission = rolePermission(Secured.ViewerRoles)
  )(f: => User => Request[AnyContent] => Result): EssentialAction =
    Action.async(bodyParser(maxBodyBytes)) { request =>
      Future {
        RequestTiming.dequeued(request)
        RequestTiming.within(request) {
          userFromRequest(request).fold[Result](Results.Unauthorized(Json.obj("error" -> "unauthenticated"))) { user =>
            checked(user, permission).fold(onUnAuthorizedJson(user, request, _),
              permittedUser => f(permittedUser)(request))
          }
        }
      }(ec)
    }

  /** [[withAuth]] for actions that run slow blocking JDBC work: the authentication, the
    * permission check and the action run on `ec` (the blocking dispatcher) instead of
    * Play's default dispatcher, whose few threads every other request needs. `maxBodyBytes`: a
    * larger form body than Play's default (`play.http.parser.maxMemoryBuffer`), for the one action
    * that needs it (the round form with a file list). `parser`: another body parser instead (the round
    * form's, [[FormFileParser]]: its CSV file read into memory).
    */
  def withAuthOn(ec: ExecutionContext, maxBodyBytes: Option[Long] = None, parser: Option[BodyParser[AnyContent]] = None)(
      permission: Permission = rolePermission(Secured.ViewerRoles)
  )(f: => User => Request[AnyContent] => Result): EssentialAction =
    Action.async(parser.getOrElse(bodyParser(maxBodyBytes))) { request =>
      Future {
        RequestTiming.dequeued(request)
        RequestTiming.within(request) {
          userFromRequest(request).fold(onUnAuthenticated(request)) { user =>
            checked(user, permission).fold(
              onUnAuthorized(user, request, _),
              permittedUser =>
                Secured.styled(permittedUser, request)(styledRequest =>
                  Secured.switchingContestAround(user, permittedUser)(f(permittedUser)(styledRequest))(styledRequest))
            )
          }
        }
      }(ec)
    }

  /** Play's default body parser, with `maxBodyBytes` instead of its memory limit if given. */
  private def bodyParser(maxBodyBytes: Option[Long]): BodyParser[AnyContent] =
    maxBodyBytes.fold(parse.default)(n => parse.default(Some(n)))

  /** `action` with `Cache-Control: no-store`, for the pages that show votes (the galleries and
    * the large view): Back after a vote must load the page again, not bring it back with the
    * votes it had from the back/forward cache, or from the HTTP cache, which Back uses even
    * when stale. This keeps these pages out of the back/forward cache; reloading a page
    * restored from it (`pageshow`) instead would flash the old votes first, and miss a page
    * Back takes from the HTTP cache.
    */
  def noStore(action: EssentialAction): EssentialAction = EssentialAction { request =>
    action(request).map(_.withHeaders(CACHE_CONTROL -> "no-store"))(ExecutionContext.parasitic)
  }

  /** The permitted user ([[Secured.permitted]]), or the denial of the permission as checked
    * for them ([[Secured.forUser]]).
    */
  private def checked(user: User, permission: Permission): Either[Secured.Denial, User] =
    Secured.checked(user, permission)

  /** One of `roles` in the user's contest; `derived = true` lets a series grant's derived role count
    * ([[Secured.RolePermission]]).
    */
  def rolePermission(roles: Set[String], derived: Boolean = false): Secured.RolePermission =
    Secured.RolePermission(roles, derived)

  def isRoot(user: User): Boolean = rolePermission(Set(User.ROOT_ROLE))(user)

  /** Root, or one of `roles` in the contest by a real membership only, unless the action opts in
    * (contest series plan §3.3): `derived = true`, a series grant's derived role counts (the guard
    * spec lists every such action); `accountReach = true`, a contest the user's grants reach for the
    * account rules counts as a real Admin row (CA17).
    */
  def contestPermission(roles: Set[String], contestId: Option[Long], derived: Boolean = false,
      accountReach: Boolean = false): Secured.ContestPermission =
    Secured.ContestPermission(roles, contestId, derived, accountReach)

  def roundPermission(roles: Set[String], roundId: Long, derived: Boolean = false): Secured.RoundPermission =
    Secured.RoundPermission(roles, roundId, derived)

  /** The contest's Admins, real or by account reach (CA17): the permission of the actions the plan
    * puts in "Real Admin row needed, or a series contest with year >= the grant's start year".
    */
  def accountAdminPermission(contestId: Option[Long]): Secured.ContestPermission =
    contestPermission(User.ADMIN_ROLES, contestId, accountReach = true)
}
