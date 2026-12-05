package controllers

import db.scalikejdbc.{Round, User}
import modules.BlockingExecutionContext
import play.api.mvc.{AnyContent, ControllerComponents, EssentialAction, Request, Result}

import javax.inject.Inject

/** The retired addresses of a round's pages (design D, docs/plans/2026-12-04-round-pages-d.md): each a GET that only
  * redirects (303) an address a round's page no longer has to where its content lives now. Nothing else belongs here:
  * no page, no state change, no POST (a form's POST stays with its page's controller). The steps of design D that
  * retire a page add its redirect here (the Disqualified files page, a list's lines, the round form, Round info), never
  * in the page's own controller.
  *
  * Each action keeps the builder, the permission and the round check of the page it was (or of its old controller):
  * one who may not open the target gets the page's refusal (403, 404, the sign-in page), never a redirect that then
  * refuses, so that a redirect tells nothing about a round. The target is built by the reverse router from parsed
  * values, never a URL taken from the request. Each redirect writes one INFO line on `round.retired` with the fixed
  * name of its address ([[RetiredRoundPages.used]]), so that their use can be checked before they go.
  *
  * Removing the set: delete this class, the block "RETIRED ROUND PAGES" of `conf/routes` and
  * `controllers.RetiredRoundPagesSpec` together (the spec holds the block and the class to each other).
  */
class RetiredRoundPages @Inject() (
    cc: ControllerComponents,
    blocking: BlockingExecutionContext
) extends Secured(cc)
    with play.api.i18n.I18nSupport {

  import RetiredRoundPages._
  import RoundJurorsPage.Section

  /** The old add page's address: to the page's add section, the juror chosen (`add`), the donors ticked kept. */
  def addJuror(id: Long, juror: Option[Long]): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { sessionUser => implicit request =>
      withAdminRound(sessionUser, id) { (_, round) =>
        used(AddJuror)
        SeeOther(RoundJurorsPage.choiceUrl(round, juror.map("add" -> _.toString), Some("donor"), request, Section.Add.anchor))
      }
    }

  /** The old reassign page's address: to the page's reassign of the juror (`reassign`), the receivers ticked kept; with
    * no juror, the page's jurors.
    */
  def reassignJuror(id: Long, juror: Option[Long]): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { sessionUser => implicit request =>
      withAdminRound(sessionUser, id) { (_, round) =>
        used(ReassignJuror)
        SeeOther(RoundJurorsPage.choiceUrl(round, juror.map("reassign" -> _.toString), Some("receiver"), request,
          if (juror.isDefined) Section.ReassignPreviewAnchor else Section.Reassign.anchor))
      }
    }

  /** The old jurors-per-file preview's address: to the page's jurors per file, the number chosen (`to`) as `perFile`,
    * for everyone its builder admits (the page says the rest; decided in part 2's fix wave of the jurors page).
    */
  def quorum(id: Long, to: Option[Int]): EssentialAction =
    withAuthOn(blocking)(rolePermission(RoundReviewController.ViewRoles, derived = true)) { sessionUser => implicit request =>
      withViewRound(sessionUser, id, RoundReviewController.ViewRoles) { (_, round) =>
        used(Quorum)
        SeeOther(RoundJurorsPage.choiceUrl(round, to.map("perFile" -> _.toString), None, request, Section.PerFile.anchor))
      }
    }

  /** The review page's old address, `…/review` (before design D's step 4): to its place on Matching files
    * ([[RoundReviewController.movedTo]]), with the review page's own check first.
    */
  def review(id: Long, status: Option[String], page: Int, region: String, country: Option[String]): EssentialAction =
    withAuthOn(blocking)(rolePermission(RoundReviewController.ViewRoles, derived = true)) { sessionUser => implicit request =>
      withReviewRound(sessionUser, id) { (_, round) =>
        used(Review)
        Redirect(RoundReviewController.movedTo(request, status)(
          routes.RoundReviewController.files(round.getId, _, page, region, country).url))
      }
    }

  /** A file's large view at the review page's old address, `…/review/file/{pageId}`: to its new one, as [[review]]. */
  def reviewFile(id: Long, pageId: Long, status: Option[String], region: String, country: Option[String]): EssentialAction =
    withAuthOn(blocking)(rolePermission(RoundReviewController.ViewRoles, derived = true)) { sessionUser => implicit request =>
      withReviewRound(sessionUser, id) { (_, round) =>
        used(ReviewFile)
        Redirect(RoundReviewController.movedTo(request, status)(
          routes.RoundReviewController.file(round.getId, pageId, _, region, country).url))
      }
    }

  /** The round, if `user` administers it ([[Secured.administersRound]]): `f` with the user in its contest; the 404
    * page for no round, the 403 page (logged) otherwise. As `RoundJurorsController`'s, whose old pages these were.
    */
  private def withAdminRound(user: User, id: Long)(f: (User, Round) => Result)(implicit
      request: Request[AnyContent]
  ): Result =
    Round.findById(id) match {
      case None =>
        NotFound(views.html.errorPage(Some(user), "error.title", "error.round.not.found")(messagesApi.preferred(request), request))
      case Some(round) =>
        if (Secured.administersRound(user, round)) f(Secured.inContest(user, round.contestId), round)
        else onUnAuthorized(user, request, Secured.Denial.round(round, User.ADMIN_ROLES))
    }

  /** The round, if `sessionUser` has one of `roles` in its own contest: `f` with the user in that contest; the 404 page
    * for no round, the 403 page (logged) otherwise. As `RoundQuorumController`'s for its old preview.
    */
  private def withViewRound(sessionUser: User, id: Long, roles: Set[String])(f: (User, Round) => Result)(
      implicit request: Request[AnyContent]): Result =
    Round.findById(id) match {
      case None =>
        NotFound(views.html.errorPage(Some(sessionUser), "error.title", "error.round.not.found")(messagesApi.preferred(request), request))
      case Some(round) =>
        val user = Secured.inContest(sessionUser, round.contestId)
        if (!contestPermission(roles, Some(round.contestId))(user)) onUnAuthorized(sessionUser, request, Secured.Denial.round(round, roles))
        else f(user, round)
    }

  /** The round, if `user` may open Matching files ([[RoundReviewController.mayOpen]]): `f` with the user in its contest;
    * the 404 page for no round, the 403 page (logged) otherwise. As the page's own check.
    */
  private def withReviewRound(user: User, id: Long)(f: (User, Round) => Result)(implicit request: Request[AnyContent]): Result =
    Round.findById(id) match {
      case None => NotFound(views.html.errorPage(Some(user), "error.title", "error.round.not.found"))
      case Some(round) =>
        val inRound = Secured.inContest(user, round.contestId)
        if (RoundReviewController.mayOpen(inRound, round)) f(inRound, round)
        else onUnAuthorized(user, request, Secured.Denial.round(round, RoundReviewController.ViewRoles))
    }
}

object RetiredRoundPages {

  /** The log of their use: one INFO line per redirect, `retired_round_page name=…`. */
  val Log: play.api.Logger = play.api.Logger("round.retired")

  /** The fixed names of the retired addresses, as their log lines name them. */
  val AddJuror      = "add-juror"
  val ReassignJuror = "reassign-juror"
  val Quorum        = "quorum"
  val Review        = "review"
  val ReviewFile    = "review-file"

  /** Writes that the retired address `name` (one of the fixed names above) was used: never its query, nor the account. */
  def used(name: String): Unit = Log.info(s"retired_round_page name=$name")
}
