package controllers

import db.scalikejdbc.{Round, RoundImageJdbc, VoteJdbc, User}
import org.intracer.wmua.CommentJdbc
import play.api.data.Form
import play.api.data.Forms._
import play.api.i18n.I18nSupport
import play.api.mvc.{AnyContent, ControllerComponents, EssentialAction, Request, Result}
import services.GalleryService

import javax.inject.Inject

case class CommentBody(id: Long, text: String)

class ImageDiscussionController @Inject()(cc: ControllerComponents, galleryService: GalleryService)
    extends Secured(cc)
      with I18nSupport {

  val editCommentForm = Form(
    mapping(
      "id" -> longNumber(),
      "text" -> text()
    )(CommentBody.apply)(CommentBody.unapply)
  )

  /** Comments on a file of a round, as its large view shows them: for those who may view
    * the round ([[GalleryService.mayViewRound]]) and the file in it, in the round's
    * contest ([[Secured.inContest]]); the session's contest is not switched (a POST). Only
    * while the round is open (`active`), as the large view offers the form: a stopped round's
    * is refused to everyone, staff included ([[ImageDiscussionController.RoundStopped]]).
    *
    * A round not yet distributed (`distributing`: held in review, P3) takes comments from its
    * staff ([[ImageDiscussionController.mayCommentInReview]]) on its files (`round_image`, any
    * status), from its review page's large view ([[RoundReviewController.file]]), which they go
    * back to (its tab and place from the request: [[ImageDiscussionController.ReviewParam]],
    * `country`, and `back=dq`, the large view's way back to the Disqualified tab, kept); anyone else is refused. They are ordinary round comments: its jurors see them
    * once it is distributed, as any of its comments.
    */
  def addComment(pageId: Long,
                 region: String = "all",
                 round: Option[Long],
                 contestId: Option[Long],
                 asUserId: Option[Long] = None): EssentialAction = withAuth(rolePermission(Secured.ViewerRoles, derived = true)) {
    sessionUser => implicit request =>
      val requested = round.flatMap(Round.findById)
      val commenterRoles = ImageDiscussionController.CommenterRoles
      requested
        .filter(targetRound => contestId.forall(_ == targetRound.contestId))
        .fold(onUnAuthorized(sessionUser, request, Secured.Denial(
          requested.map(_.contestId).orElse(contestId), round.map(id => s"round:$id"), commenterRoles))) { targetRound =>
          val user = Secured.inContest(sessionUser, targetRound.contestId)
          // the one condition of taking the comment, the files' large view's form's too
          val takes = ImageDiscussionController.takesComment(galleryService)(user, targetRound, pageId)
          if (targetRound.distributing) {
            if (takes) addReviewComment(user, targetRound, pageId, region)
            else onUnAuthorized(user, request, Secured.Denial.round(targetRound, RoundReviewController.ViewRoles))
          } else if (takes) addCommentTo(user, targetRound, pageId, region, asUserId)
          // refused: why, as before (a round given out)
          else if (!ImageDiscussionController.mayComment(galleryService)(user, targetRound, pageId))
            // its juror on a round not open to them now: the round's state page, or the 409 to a
            // script (DG7), logged on round.access; anyone else is denied
            galleryService.roundState(user, targetRound).fold(
              onUnAuthorized(user, request, Secured.Denial.round(targetRound, commenterRoles))
            )(state => roundStateResult(user, targetRound, state, galleryService.viewerRounds(user, targetRound),
              json = Secured.isScriptRequest(request),
              back = Some(listOf(user, targetRound, region, asUserId).largeUrl(pageId)), commentLost = true))
          else {
            // it may comment on the file, and the round is stopped (takesComment's other half)
            val denial = Secured.Denial.round(targetRound, commenterRoles)
              .copy(reason = Some(ImageDiscussionController.RoundStopped))
            if (Secured.isScriptRequest(request)) onUnAuthorizedJson(user, request, denial)
            else onUnAuthorized(user, request, denial,
              back = Some(listOf(user, targetRound, region, asUserId).largeUrl(pageId)))
          }
        }
  }

  /** The list the comment was made in ([[RoundList.commentUrl]]): its votes' user (`asUserId`,
    * another juror's or 0 for all of them) if the user may view the round so
    * ([[GalleryService.viewAs]], as the large view checks it), else the user's own; its
    * region, view, filter, comments toggle and order from the request.
    */
  private def listOf(user: User, round: Round, region: String, asUserId: Option[Long])(implicit
      request: Request[AnyContent]
  ): RoundList = {
    val viewed = asUserId.filter(id => galleryService.viewAs(user, round, id) == GalleryService.ViewAs.Allowed)
    RoundList.of(round, user, viewed.getOrElse(user.getId), region, GalleryView.of(request))
  }

  /** Adds the comment on a file of a round in review, then goes back to the file's large view on
    * the review page, in the tab and place it was made in.
    */
  private def addReviewComment(user: User, targetRound: Round, pageId: Long, region: String)(implicit
      request: Request[AnyContent]
  ): Result = {
    val status = request.getQueryString(ImageDiscussionController.ReviewParam)
      .filter(RoundReviewController.Tabs.contains).getOrElse(db.scalikejdbc.RoundImageJdbc.Status.In)
    val country = request.getQueryString(RoundList.CountryParam).filter(_.nonEmpty)
    // with the Rounds page's filter the review's large view carried in the form's address (ContestFilesView.commentUrl),
    // and its way back to the Disqualified tab (`back=dq`, the one word read; anything else dropped)
    val way  = RoundReviewController.backOf(request.getQueryString(RoundReviewController.BackParam))
    val back = RoundsFilter.fromRequest(request).addTo(routes.RoundReviewController.file(targetRound.getId, pageId, status, region, country, way).url)
    editCommentForm.bindFromRequest().fold(
      _ => Redirect(back),
      commentBody => {
        if (commentBody.text.trim.nonEmpty)
          // the author's account re-checked under its row lock (A-4): retired meanwhile, nothing written
          CommentJdbc.createLive(user.getId, user.fullname, targetRound.getId, Some(targetRound.contestId), pageId,
            commentBody.text)
        Redirect(back + "#comments")
      }
    )
  }

  /** Adds the comment, then goes back to the file's large view in the list it was made in
    * ([[listOf]]).
    */
  private def addCommentTo(user: User, targetRound: Round, pageId: Long, region: String, asUserId: Option[Long])(implicit
      request: Request[AnyContent]
  ): Result = {
    val roundId = targetRound.getId
    val list = listOf(user, targetRound, region, asUserId)

    editCommentForm.bindFromRequest().fold(
      _ => Redirect(list.largeUrl(pageId)),
      commentBody => {
        // the author's account re-checked under its row lock (A-4): retired meanwhile, nothing written
        CommentJdbc.createLive(
          user.getId,
          user.fullname,
          roundId,
          Some(targetRound.contestId),
          pageId,
          commentBody.text
        )
        Redirect(list.largeUrl(pageId) + "#comments")
      }
    )
  }

}

object ImageDiscussionController {

  /** The denial reason of a comment on a stopped round's file ([[Secured.Denial]]). */
  val RoundStopped = "round_stopped"

  /** A review comment's URL parameter: the review page's tab (status) it goes back to. */
  val ReviewParam = "review"

  /** Whether the user may comment on the files of a round not yet distributed (held in review):
    * its staff, those who see its review page (root, its contest's admins and organizers:
    * [[User.canViewOrgInfo]], `user` in the round's contest).
    */
  def mayCommentInReview(user: User, round: Round): Boolean = user.canViewOrgInfo(round)

  /** Who may write a comment on a round's file. */
  val CommenterRoles: Set[String] = User.ADMIN_ROLES ++ User.JURY_ROLES ++ User.ORG_COM_ROLES

  /** Whether the user may comment on the file of a round given out, whatever the round's state: one of the commenters'
    * roles in the round's contest ([[CommenterRoles]]), may view the round ([[GalleryService.mayViewRound]]), and the
    * file is in their view of it (`VoteJdbc.inRound`: a file `in` the round for those who see its organiser info, else
    * one of their own tasks).
    */
  def mayComment(galleryService: GalleryService)(user: User, round: Round, pageId: Long): Boolean =
    Secured.ContestPermission(CommenterRoles, Some(round.contestId))(user) &&
      galleryService.mayViewRound(user, round) &&
      VoteJdbc.inRound(round.getId, pageId, Option.unless(user.canViewOrgInfo(round))(user.getId))

  /** Whether [[ImageDiscussionController.addComment]] takes a comment by `user` (in the round's contest) on the file now:
    * a round in review from its staff ([[mayCommentInReview]]) on a file of the round (a `round_image` row, any status);
    * a round given out from those who may comment on the file ([[mayComment]]) while the round is open. The one
    * condition of the POST's accepting branches and of the files' large view's form (`RoundReviewController.file`).
    */
  def takesComment(galleryService: GalleryService)(user: User, round: Round, pageId: Long): Boolean =
    if (round.distributing) mayCommentInReview(user, round) && RoundImageJdbc.find(round.getId, pageId).isDefined
    else round.active && mayComment(galleryService)(user, round, pageId)
}
