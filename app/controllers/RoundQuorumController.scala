package controllers

import db.scalikejdbc.{Round, User}
import modules.BlockingExecutionContext
import play.api.data.Form
import play.api.data.Forms.{nonEmptyText, number, tuple}
import play.api.mvc.{AnyContent, ControllerComponents, EssentialAction, Request, Result}
import services.distribution.{RoundQuorum, RoundRebalanceHandler, RoundRebalanceService}
import services.jobs.JobError

import javax.inject.Inject

/** Changing a running or a stopped round's jurors per file (R5 PR 1, docs/plans/2026-11-30-round-quorum.md): the
  * preview (GET, read-only, computed on request: [[RoundQuorum.preview]]) and its POST, which queues a
  * [[RoundRebalanceHandler]] quorum job.
  *
  * Authorization (§5): the page for the round's contest's admins and organizers (organizers read only: the figures,
  * no confirm) and root, the POST for its admins and root ([[Secured.administersRound]]), the round checked in its
  * own contest ([[Secured.inContest]], the POST never switching the session's contest); a juror and anyone else get
  * the 403 page; a viewer who is a juror of the open round (who sees only their own votes there, and the figures
  * count others' votes) and a missing round get the 404 page. The POST carries the CSRF token; the GET writes
  * nothing.
  */
class RoundQuorumController @Inject() (
    cc: ControllerComponents,
    rebalance: RoundRebalanceService,
    blocking: BlockingExecutionContext
) extends Secured(cc)
    with play.api.i18n.I18nSupport {

  import RoundRebalanceService._

  /** Who may open the preview, in the round's contest: its admins and organizers. */
  private val ViewRoles: Set[String] = RoundReviewController.ViewRoles

  def page(id: Long, to: Option[Int]): EssentialAction =
    withAuthOn(blocking)(rolePermission(ViewRoles, derived = true)) { sessionUser => implicit request =>
      withRound(sessionUser, id, ViewRoles, admin = false) { (user, round) =>
        Secured.switchingContest(sessionUser, user)(Ok(view(sessionUser, user, round, to, notice = None)))
      }
    }

  /** Queues the change if the page's figures still hold (`from`, `jury`, `outcome`); otherwise the page again with
    * fresh figures. Back to the page that opened the page (the form action's query, [[RoundOrigin]]: the round form,
    * Round info; else the statistics) with its message, keeping the Rounds page's filter (round flow plan D1).
    */
  def change(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { sessionUser => implicit request =>
      withRound(sessionUser, id, User.ADMIN_ROLES, admin = true) { (user, round) =>
        val messages = messagesApi.preferred(request)
        changeForm.bindFromRequest().fold(
          _ => BadRequest(view(sessionUser, user, round, None, Some(messages(RoundQuorum.InvalidKey)))),
          { case (from, to, shownJury, shownOutcome) =>
            // the page again with the round as it is now: its N, so that the figures and the form's `from` are current
            // (a page built on the N the admin saw would be refused again; review of #261)
            def again(notice: String) =
              Conflict(view(sessionUser, user, Round.findById(round.getId).getOrElse(round), Some(to), Some(notice)))
            rebalance.quorum(round, from, to, user, shownJury, shownOutcome) match {
              case Queued(job) =>
                // the new number as the messages' choice pattern words it (0: all jurors), F37 of the workflow review
                val text =
                  if (job.isDone) {
                    val st = RoundRebalanceHandler.quorumStateOf(job)
                    messages("round.quorum.done", round.number, to, st.added, st.removed)
                  } else messages("round.quorum.queued", round.number, to)
                Redirect(RoundOrigin.back(request).url(round, RoundOrigin.Stat)).flashing("success" -> text)
              case JuryChanged    => again(messages(RoundQuorum.StaleKey))
              case Busy(_)        => again(JobError(RoundQuorum.BusyKey, Seq(round.number.toString)).message(messages))
              case Refused(error) => again(error.message(messages))
              case AddedToReview  => again(messages("error.invalid"))
            }
          }
        )
      }
    }

  private def view(sessionUser: User, user: User, round: Round, to: Option[Int], notice: Option[String])(implicit
      request: Request[AnyContent]): play.twirl.api.Html =
    views.html.round.quorum(user, round, RoundQuorum.preview(round, to), Secured.administersRound(sessionUser, round), notice,
      Round.isPaused(round.getId))

  /** The round, if `sessionUser` may act on it in its own contest (`admin`: administers it; else one of `roles` there)
    * and sees other jurors' votes in it: `f` with the user in that contest; the 404 page for no round or a juror of
    * the open round (logged), the 403 page (logged) otherwise.
    */
  private def withRound(sessionUser: User, id: Long, roles: Set[String], admin: Boolean)(f: (User, Round) => Result)(
      implicit request: Request[AnyContent]): Result =
    Round.findById(id) match {
      case None => notFound(sessionUser)
      case Some(round) =>
        val user = Secured.inContest(sessionUser, round.contestId)
        val allowed =
          if (admin) Secured.administersRound(sessionUser, round)
          else contestPermission(roles, Some(round.contestId))(user)
        if (!allowed) onUnAuthorized(sessionUser, request, Secured.Denial.round(round, roles))
        else if (!RoundQuorumController.mayPreview(sessionUser, round)) {
          Secured.logDenial(sessionUser, request, Secured.Denial.round(round, roles))
          notFound(sessionUser)
        } else f(user, round)
    }

  private def notFound(user: User)(implicit request: Request[AnyContent]): Result =
    NotFound(views.html.errorPage(Some(user), "error.title", "error.round.not.found")(messagesApi.preferred(request), request))

  /** The N the page showed, the N chosen (0: every file to all jurors), the jury and the plan's outcome as shown. */
  private val changeForm: Form[(Int, Int, String, String)] = Form(tuple(
    "from" -> number(min = 0, max = 10000),
    "to" -> number(min = 0, max = 10000),
    "jury" -> nonEmptyText(maxLength = 20000),
    "outcome" -> nonEmptyText(maxLength = 200)
  ))
}

object RoundQuorumController {

  /** Whether `sessionUser` sees the other jurors' votes of `round` (the conflict-of-interest rule,
    * [[services.GalleryService.othersVotesVisible]]), read as the user in the round's own contest
    * ([[Secured.inContest]]), never in the session's: the jurors per file preview and POST answer 404 otherwise, the
    * statistics and the round form show "Change…" only then, and an admin who is a juror of the round the reason.
    */
  def mayPreview(sessionUser: User, round: Round): Boolean =
    services.GalleryService.othersVotesVisible(Secured.inContest(sessionUser, round.contestId), round)
}
