package controllers

import db.scalikejdbc.{Round, User}
import modules.BlockingExecutionContext
import play.api.data.Form
import play.api.data.Forms.{nonEmptyText, number, tuple}
import play.api.mvc.{AnyContent, ControllerComponents, EssentialAction, Request, Result}
import services.RoundService
import services.distribution.{RoundQuorum, RoundRebalanceHandler, RoundRebalanceService}
import services.jobs.JobError

import javax.inject.Inject

/** Changing a running or a stopped round's jurors per file (R5 PR 1, docs/plans/2026-11-30-round-quorum.md): the POST
  * of the preview's confirm, which queues a [[RoundRebalanceHandler]] quorum job. The preview (read-only, computed on
  * request: [[RoundQuorum.preview]]) is in place on "Jurors and voting" (docs/plans/2026-12-04-jurors-and-voting.md,
  * part 2: [[RoundReviewController.jurors]], `?perFile=`): done, the POST goes back to the page's section with its
  * message; refused, the page again with the preview of the round as it is now and the reason there, nothing changed.
  * The old preview's address (GET) sends to that section with the number chosen.
  *
  * Authorization (§5): the old address for the round's contest's admins and organizers, sent to the page whoever
  * they are to the round (the page then refuses an organizer, as it is for those who administer the round, and tells
  * an admin who judges the open round why there is no "Change…": it shows no figures), the POST for its admins and
  * root ([[Secured.administersRound]]), the round checked in its own contest ([[Secured.inContest]], the POST never
  * switching the session's contest); a juror and anyone else get the 403 page; the POST of a viewer who is a juror of
  * the open round (who sees only their own votes there, and the figures count others' votes) and a missing round get
  * the 404 page (the POST's logged). The POST carries the CSRF token; the GET writes nothing.
  */
class RoundQuorumController @Inject() (
    cc: ControllerComponents,
    rebalance: RoundRebalanceService,
    roundsService: RoundService,
    criteriaSwitch: services.CriteriaSwitch,
    blocking: BlockingExecutionContext
) extends Secured(cc)
    with play.api.i18n.I18nSupport {

  import RoundRebalanceService._
  import RoundJurorsController.{sharesChanged, sharesWillChange}
  import RoundJurorsPage.{Choice, Notice, Section}

  /** Who could open the old preview, in the round's contest: its admins and organizers. */
  private val ViewRoles: Set[String] = RoundReviewController.ViewRoles

  /** The old preview's address: to the page's jurors per file, the number chosen (`to`) as `perFile`, for everyone its
    * builder admits (the page says the rest; decided in part 2's fix wave).
    */
  def page(id: Long, to: Option[Int]): EssentialAction =
    withAuthOn(blocking)(rolePermission(ViewRoles, derived = true)) { sessionUser => implicit request =>
      withRound(sessionUser, id, ViewRoles, admin = false) { (_, round) =>
        SeeOther(RoundJurorsPage.choiceUrl(round, to.map("perFile" -> _.toString), None, request, Section.PerFile.anchor))
      }
    }

  /** Queues the change if the preview's figures still hold (`from`, `jury`, `outcome`); otherwise the page again with
    * the preview of the round as it is now. Done: the page at the jurors per file, with its message (and, when tasks
    * were added or removed, that each juror's share changed; queued, that it will change), keeping the Rounds page's
    * filter.
    */
  def change(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { sessionUser => implicit request =>
      withRound(sessionUser, id, User.ADMIN_ROLES, admin = true) { (user, round) =>
        val messages = messagesApi.preferred(request)
        changeForm.bindFromRequest().fold(
          _ => view(BadRequest, sessionUser, user, round, None, messages(RoundQuorum.InvalidKey)),
          { case (from, to, shownJury, shownOutcome) =>
            // the page again with the round as it is now: its N, so that the figures and the form's `from` are current
            // (a page built on the N the admin saw would be refused again; review of #261)
            def again(notice: String) =
              view(Conflict, sessionUser, user, Round.findById(round.getId).getOrElse(round), Some(Choice.PerFile(to)), notice)
            rebalance.quorum(round, from, to, user, shownJury, shownOutcome) match {
              case Queued(job) =>
                // the new number as the messages' choice pattern words it (0: all jurors), F37 of the workflow review
                val text =
                  if (job.isDone) {
                    val st = RoundRebalanceHandler.quorumStateOf(job)
                    messages("round.quorum.done", round.number, to, st.added, st.removed) +
                      sharesChanged(st.added + st.removed > 0)(messages)
                  } else messages("round.quorum.queued", round.number, to) + sharesWillChange(messages)
                Redirect(RoundJurorsPage.at(round, RoundOrigin.filterOf(request), Section.PerFile))
                  .flashing(RoundJurorsPage.succeeded(Section.PerFile.anchor, text): _*)
              case JuryChanged    => again(messages(RoundQuorum.StaleKey))
              case Busy(_)        => again(JobError(RoundQuorum.BusyKey, Seq(round.number.toString)).message(messages))
              case Refused(error) => again(error.message(messages))
              case AddedToReview  => again(messages("error.invalid"))
            }
          }
        )
      }
    }

  /** "Jurors and voting" again with `status`, the jurors per file's preview of `choice` and the refusal's `notice`
    * there, as `user` in the round's contest (never switching the session's).
    */
  private def view(status: Status, sessionUser: User, user: User, round: Round, choice: Option[Choice], notice: String)(
      implicit request: Request[AnyContent]): Result =
    RoundReviewController.jurorsPage(user, sessionUser, round, roundsService, rebalance, criteriaSwitch.enabled, choice,
      Some(Notice(Section.PerFile, notice)))(request, messagesApi.preferred(request))
      .fold[Result](notFound(sessionUser))(status(_))

  /** The round, if `sessionUser` may act on it in its own contest (`admin`, the POST: administers it and sees other
    * jurors' votes in it; else one of `roles` there): `f` with the user in that contest; the 404 page for no round or,
    * for the POST, a juror of the open round (logged), the 403 page (logged) otherwise.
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
        else if (admin && !RoundQuorumController.mayPreview(sessionUser, round)) {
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
    * ([[Secured.inContest]]), never in the session's: the POST answers 404 otherwise, the round form shows "Change…"
    * only then, and an admin who is a juror of the round the reason (on "Jurors and voting", `flow.RoundActions` from
    * `RoundActionFacts.ownVotesOnly`).
    */
  def mayPreview(sessionUser: User, round: Round): Boolean =
    services.GalleryService.othersVotesVisible(Secured.inContest(sessionUser, round.contestId), round)
}
