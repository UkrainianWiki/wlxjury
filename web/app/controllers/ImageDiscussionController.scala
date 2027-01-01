package controllers

import db.scalikejdbc.{PoolTxRunner, Round, RoundImageJdbc, User, VoteJdbc}
import play.api.data.Form
import play.api.data.Forms._
import play.api.i18n.I18nSupport
import play.api.mvc.{AnyContent, ControllerComponents, EssentialAction, Request, Result}
import scalikejdbc.DBSession
import services.GalleryService
import ua.org.wikimedia.wlx.jury.CommentJdbc

import javax.inject.Inject

case class CommentBody(id: Long, text: String)

class ImageDiscussionController @Inject() (cc: ControllerComponents, galleryService: GalleryService)
    extends SecuredController(cc)
    with I18nSupport {

  val editCommentForm = Form(
    mapping(
      "id" -> longNumber(),
      "text" -> text()
    )(CommentBody.apply)(v => Some(Tuple.fromProductTyped(v)))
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
    *
    * A comment on an open round's file posted from that large view goes back there in the same way, as does a refusal's
    * way back ([[returnUrl]]); any other goes back to the file's large view in the list it was made in.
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
        .fold(onUnAuthorized(sessionUser, request,
          Secured.Denial(
            requested.map(_.contestId).orElse(contestId), round.map(id => s"round:$id"), commenterRoles))) {
          targetRound =>
            val user = Secured.inContest(sessionUser, targetRound.contestId)
            // one read: the user's rounds (a round in review needs none), the round in review's check, the round's
            // refusal, and once they allow it whether the file is in the user's view of the round (takesComment, the one
            // condition of taking the comment, the files' large view's form's too), and the way back
            val (rounds, refusal, takes, mayComment, back) = PoolTxRunner.read { implicit s =>
              val rounds = if (targetRound.distributing) Nil else galleryService.viewerRounds(user, targetRound)
              val inReview = targetRound.distributing && ImageDiscussionController.inReview(user, targetRound, pageId)
              val refusal = Option.unless(targetRound.distributing)(
                galleryService.refusal(user, Some(targetRound), targetRound.contestId, rounds)).flatten
              val takes = ImageDiscussionController.takesComment(user, targetRound, pageId, inReview, refusal)
              (rounds, refusal, takes,
                takes || targetRound.distributing ||
                  ImageDiscussionController.mayComment(user, targetRound, refusal, pageId),
                returnUrl(user, targetRound, pageId, region, asUserId))
            }
            // a refusal's round state, as the gallery tells it
            val state =
              if (mayComment) None
              else refusal.collect { case s: GalleryService.RoundState => s -> rounds }
            if (targetRound.distributing) {
              if (takes) addCommentTo(user, targetRound, pageId, back)
              else onUnAuthorized(user, request, Secured.Denial.round(targetRound, RoundReviewController.ViewRoles))
            } else if (takes) addCommentTo(user, targetRound, pageId, back)
            // refused: why, as before (a round given out)
            else if (!mayComment)
              // its juror on a round not open to them now: the round's state page, or the 409 to a
              // script (DG7), logged on round.access; anyone else is denied
              state.fold(
                onUnAuthorized(user, request, Secured.Denial.round(targetRound, commenterRoles))
              ) { case (state, rounds) =>
                roundStateResult(user, targetRound, state, rounds,
                  json = Secured.isScriptRequest(request),
                  back = Some(back), commentLost = true)
              }
            else {
              // it may comment on the file, and the round is stopped (takesComment's other half)
              val denial = Secured.Denial.round(targetRound, commenterRoles)
                .copy(reason = Some(ImageDiscussionController.RoundStopped))
              if (Secured.isScriptRequest(request)) onUnAuthorizedJson(user, request, denial)
              else onUnAuthorized(user, request, denial, back = Some(back))
            }
        }
  }

  /** The list the comment was made in ([[RoundList.commentUrl]]): its votes' user (`asUserId`,
    * another juror's or 0 for all of them) if the user may view the round so
    * ([[GalleryService.viewAs]], as the large view checks it), else the user's own; its
    * region, view, filter, comments toggle and order from the request.
    */
  private def listOf(user: User, round: Round, region: String, asUserId: Option[Long])(
      implicit
      request: Request[AnyContent],
      session: DBSession
  ): RoundList = {
    val viewed = asUserId.filter(id => galleryService.viewAs(user, round, id) == GalleryService.ViewAs.Allowed)
    RoundList.of(round, user, viewed.getOrElse(user.getId), region, GalleryView.of(request))
  }

  /** The file's large view on Matching files ([[RoundReviewController.file]]) the comment was made in: its tab
    * ([[ImageDiscussionController.ReviewParam]], one of [[RoundReviewController.Tabs]], else `in`), region and country,
    * with the Rounds page's filter the large view carried in the form's address (ContestFilesView.commentUrl), its
    * way back to the Disqualified tab (`back=dq`, the one word read; anything else dropped) and the list's batch (`n`,
    * a number capped as [[TileBatch.parse]] reads it; anything else dropped). Built by the reverse router from the
    * parsed values, never from the request's text.
    */
  private def filesLargeUrl(targetRound: Round, pageId: Long, region: String)(
      implicit request: Request[AnyContent]): String = {
    val status = request.getQueryString(ImageDiscussionController.ReviewParam)
      .filter(RoundReviewController.Tabs.contains).getOrElse(RoundImageJdbc.Status.In)
    val country = request.getQueryString(RoundList.CountryParam).filter(_.nonEmpty)
    val way = RoundReviewController.backOf(request.getQueryString(RoundReviewController.BackParam))
    val url = RoundsFilter.fromRequest(request).addTo(
      routes.RoundReviewController.file(targetRound.getId, pageId, status, region, country, way).url)
    TileBatch.ofParam(request).fold(url)(n => url + (if (url.contains('?')) "&" else "?") + TileBatch.Param + "=" + n)
  }

  /** Whether the comment was posted from Matching files' large view: the request carries that form's own parameter
    * ([[ImageDiscussionController.ReviewParam]], one of [[RoundReviewController.Tabs]]) and `user` (in the round's
    * contest) may open the round's files page ([[RoundReviewController.mayOpen]]). A crafted `review` from anyone else
    * is not: nobody is sent to a page that refuses them.
    */
  private def fromFiles(user: User, targetRound: Round)(implicit request: Request[AnyContent]): Boolean =
    request.getQueryString(ImageDiscussionController.ReviewParam).exists(RoundReviewController.Tabs.contains) &&
      RoundReviewController.mayOpen(user, targetRound)

  /** Where a comment on the file goes back to (and a refusal's way back): the file's large view on Matching files for
    * a round in review, or for one given out when posted from there ([[fromFiles]]; the maintainer, 2026-12-06); else
    * the file's large view in the list it was made in ([[listOf]]).
    */
  private def returnUrl(user: User, targetRound: Round, pageId: Long, region: String, asUserId: Option[Long])(
      implicit
      request: Request[AnyContent],
      session: DBSession
  ): String =
    if (targetRound.distributing || fromFiles(user, targetRound)) filesLargeUrl(targetRound, pageId, region)
    else listOf(user, targetRound, region, asUserId).largeUrl(pageId)

  /** Adds the comment, then goes back to the file's large view it was made in ([[returnUrl]]): on Matching files for a
    * round in review, or if posted from there; else in the list it was made in. A text that is empty or only whitespace
    * is never saved (the maintainer, 2026-12-06): back to the same place. Any other is saved as typed.
    */
  private def addCommentTo(user: User, targetRound: Round, pageId: Long, back: String)(
      implicit
      request: Request[AnyContent]
  ): Result = {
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
    * roles in the round's contest ([[CommenterRoles]]), may view the round (`refusal`, [[GalleryService.refusal]] with the
    * user's rounds, has none: [[GalleryService.mayViewRound]]), and the file is in their view of it ([[inView]]), read
    * in the caller's read only once the role and the refusal allow it.
    */
  def mayComment(user: User, round: Round, refusal: Option[GalleryService.Refusal], pageId: Long)(implicit
      session: DBSession): Boolean =
    Secured.ContestPermission(CommenterRoles, Some(round.contestId))(user) && refusal.isEmpty &&
      inView(user, round, pageId)

  /** Whether the file is in the user's view of a round given out (`VoteJdbc.inRound`: a file `in` the round for those who
    * see its organiser info, else one of their own tasks), read in the caller's read.
    */
  def inView(user: User, round: Round, pageId: Long)(implicit session: DBSession): Boolean =
    VoteJdbc.inRound(round.getId, pageId, Option.unless(user.canViewOrgInfo(round))(user.getId))

  /** Whether the user may comment on the file of a round in review ([[mayCommentInReview]]) and the file is one of the
    * round's (a `round_image` row, any status): read in the caller's read.
    */
  def inReview(user: User, round: Round, pageId: Long)(implicit session: DBSession): Boolean =
    mayCommentInReview(user, round) && RoundImageJdbc.find(round.getId, pageId).isDefined

  /** Whether [[ImageDiscussionController.addComment]] takes a comment by `user` (in the round's contest) on the file now:
    * a round in review from its staff on a file of the round (`inReview`, [[inReview]] read in the caller's read); a
    * round given out from those who may comment on the file ([[mayComment]], with the caller's `refusal`) while the
    * round is open. The one condition of the POST's accepting branches and of the files' large view's form
    * (`RoundReviewController.file`). Read in the caller's read, after its checks ([[inView]]).
    */
  def takesComment(user: User, round: Round, pageId: Long, inReview: Boolean,
      refusal: Option[GalleryService.Refusal])(implicit session: DBSession): Boolean =
    if (round.distributing) inReview
    else round.active && mayComment(user, round, refusal, pageId)
}
