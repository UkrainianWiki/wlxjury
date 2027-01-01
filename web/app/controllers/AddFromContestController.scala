package controllers

import db.scalikejdbc.{ContestJuryJdbc, TxRunner, User}
import modules.BlockingExecutionContext
import play.api.i18n.I18nSupport
import play.api.mvc.{ControllerComponents, EssentialAction, Result}
import play.api.mvc.{Request, RequestHeader}
import services.LinkHost
import services.oauth.OAuthSettings
import services.{AddFromContest, UserService}
import ua.org.wikimedia.wlx.jury.ContestJury

import javax.inject.Inject

/** "Add people from another of your contests" on the users page ([[AddFromContest]]): the
  * current contest's admins (and root) pick one of their other contests (root: any) and add some
  * of its members, none ticked, with "Send an invitation email" unticked. The page and the add
  * are the users page's (its admins and root); organizers, jurors, inactive members and other
  * contests' admins are denied (403, logged on `security.authz`); signed out, the login page. A
  * source contest the actor may not use, or an id that is not one of its members, is a 404. The
  * add is a form POST with the CSRF token.
  */
class AddFromContestController @Inject() (cc: ControllerComponents, userService: UserService,
    blocking: BlockingExecutionContext, oauthSettings: OAuthSettings, tx: TxRunner)
    extends SecuredController(cc)
    with I18nSupport {

  private implicit def linkHostOf(implicit request: RequestHeader): LinkHost =
    LinkHosts.of(request)

  /** The page: the contests to pick from and, with `from`, its members (only those of `role`, one
    * of [[AddFromContest.RoleFilters]], if given).
    */
  def page(contestId: Option[Long] = None, from: Option[Long] = None, role: Option[String] = None): EssentialAction =
    withAuthOn(blocking)(accountAdminPermission(contestId)) { user => implicit request =>
      val shownRole = role.filter(AddFromContest.RoleFilters.contains)
      // the contest, the source picked, its members and the contests to pick from in one read, then the page
      val read = tx.read { implicit s =>
        contestId.orElse(user.contestId).flatMap(ContestJuryJdbc.findById(_)).map { contest =>
          val picked = from.map(id => AddFromContest.source(user, contest.getId, id))
          val rows = picked.flatten.fold(Seq.empty[AddFromContest.Row])(
            AddFromContest.members(user, contest.getId, _, shownRole)
          )
          (contest, picked, rows, AddFromContest.sources(user, contest.getId))
        }
      }
      read match {
        case None => NotFound(views.html.errorPage(Some(user), "error.title", "error.contest.not.found"))
        case Some((_, Some(None), _, _)) =>
          NotFound(views.html.errorPage(Some(user), "error.title", "error.contest.not.found"))
        case Some((contest, picked, rows, sources)) =>
          // email addresses: never kept by a cache
          Ok(views.html.addFromContest(user, contest, sources, picked.flatten, shownRole, rows,
            mailOn = userService.mailOn))
            .withHeaders(CACHE_CONTROL -> "no-store")
      }
    }

  /** The add: the source contest (`from`), the ids ticked (`accountId`, repeated), each one's role
    * (`role-<id>`), and "Send an invitation email". Back to the users page with what happened;
    * nothing ticked: back to this page, which says so.
    */
  def add(contestId: Option[Long] = None): EssentialAction =
    withAuthOn(blocking)(accountAdminPermission(contestId)) { user => implicit request =>
      def badRequest = BadRequest(views.html.errorPage(Some(user), "error.title", "error.bad.request"))
      val form = request.body.asFormUrlEncoded.getOrElse(Map.empty)
      def one(name: String) = form.get(name).flatMap(_.headOption).map(_.trim)
      val from = one("from").flatMap(_.toLongOption)
      // the contest and the source contest in one read; the add's own transactions after it
      val (found, picked) = tx.read { implicit s =>
        val found = contestId.orElse(user.contestId).flatMap(ContestJuryJdbc.findById(_))
        (found, for (c <- found; f <- from) yield AddFromContest.source(user, c.getId, f))
      }
      found match {
        case None          => NotFound(views.html.errorPage(Some(user), "error.title", "error.contest.not.found"))
        case Some(contest) =>
          val ids = form.getOrElse("accountId", Nil).map(_.trim.toLongOption)
          val picks = ids.flatten.distinct.map(id => id -> one(s"role-$id").getOrElse(""))
          val sendInvitation = one("sendInvitation").contains("true")
          if (from.isEmpty || ids.exists(_.isEmpty) || picks.size > AddFromContest.MaxPeople ||
              picks.exists { case (_, role) => !User.isContestRole(role) })
            badRequest
          else picked.flatten match {
            case None => NotFound(views.html.errorPage(Some(user), "error.title", "error.contest.not.found"))
            case Some(source) if picks.isEmpty =>
              Redirect(routes.AddFromContestController.page(contest.id, source.id))
                .flashing("add-from" -> "users.add.from.none.ticked")
            case Some(source) => added(user, source, contest, picks, sendInvitation)
          }
      }
    }

  private def added(user: User, source: ContestJury, contest: ContestJury, picks: Seq[(Long, String)],
      sendInvitation: Boolean)(implicit request: Request[_]): Result =
    try {
      val outcome = AddFromContest.add(userService, user, source, contest, picks, sendInvitation,
        oauthSettings.wikimediaConfigured)
      Redirect(routes.UserController.users(contest.id)).flashing("users-added" -> outcome.message(userService.mailOn))
    } catch {
      case _: AddFromContest.NotMembers =>
        NotFound(views.html.errorPage(Some(user), "error.title", "error.user.not.found"))
      case _: UserService.RoleNotAssignable =>
        BadRequest(views.html.errorPage(Some(user), "error.title", "error.bad.request"))
    }
}
