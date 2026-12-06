package controllers

import db.scalikejdbc.{Round, RoundConflicts, RoundImageJdbc, User}
import modules.BlockingExecutionContext
import play.api.data.Form
import play.api.data.Forms.{longNumber, optional, seq, text, tuple}
import play.api.i18n.Messages
import play.api.mvc.{AnyContent, ControllerComponents, EssentialAction, Request, RequestHeader, Result}
import services.distribution.RoundDistributionHandler

import javax.inject.Inject

/** A round's conflicts of interest (docs/plans/2026-11-02-round-images-two-step.md, §7 and
  * P1b): disqualify and requalify ([[RoundConflicts]]), the forms of Matching files' Disqualified tab
  * (`…/files?tab=dq`, design D step 4: [[RoundReviewController.files]], `round/files/disqualified`), which lists the
  * files in the round that are conflicts now (the re-check), the disqualified ones with their reason and whether they
  * still match, and the history. Its old page, `…/conflicts`, redirects there ([[RetiredRoundPages.conflicts]]).
  *
  * The forms: the round's contest's admins and root, the round checked in its own contest ([[Secured.inContest]]),
  * 404 if there is none; POSTs with the CSRF token, never switching the session's contest; refused while the round is
  * open to its jurors (W7) or being distributed, or while a change of its files or jurors per file is half applied (its
  * Retry would undo them; decision Q2). The tab shows them only where `flow.RoundActions` offers them; a POST that
  * arrives anyway (a stale tab, a crafted request) is refused here with the reason. Every outcome lands on the tab with
  * the Rounds page's filter the form posted.
  */
class RoundConflictsController @Inject() (
    cc: ControllerComponents,
    blocking: BlockingExecutionContext
) extends Secured(cc)
    with play.api.i18n.I18nSupport {

  /** Who may disqualify and requalify: the round's contest's admins, and root. */
  private def mayEdit(user: User, round: Round): Boolean =
    contestPermission(User.ADMIN_ROLES, Some(round.contestId))(user)

  /** "Disqualify" of the files ticked (`pageId[]`): those still conflicts of interest. */
  def disqualify(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { sessionUser => implicit request =>
      withRound(sessionUser, id, User.ADMIN_ROLES, mayEdit) { (user, round) =>
        val messages = messagesApi.preferred(request)
        withFiles(round, messages) { (pageIds, _) =>
          RoundConflicts.disqualify(round.getId, user, RoundDistributionHandler.dedupeKey(round.getId),
            only = Some(pageIds.toSet)) match {
            // ticked, but none a conflict of interest any more (a stale tab): nothing changed, and why
            case RoundConflicts.Outcome.Disqualified(Nil) =>
              back(round).flashing("error" -> messages("coi.disqualify.stale", round.number))
            case RoundConflicts.Outcome.Disqualified(files) =>
              back(round).flashing("success" -> messages("coi.disqualified", files.size, round.number))
            case refused => refusal(round, refused)(messages)
          }
        }
      }
    }

  /** "Requalify" of the files ticked (`pageId[]`), with a reason (`reason`, a code). */
  def requalify(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { sessionUser => implicit request =>
      withRound(sessionUser, id, User.ADMIN_ROLES, mayEdit) { (user, round) =>
        val messages = messagesApi.preferred(request)
        withFiles(round, messages) {
          case (_, None) => back(round).flashing("error" -> messages("coi.requalify.reason.missing"))
          case (pageIds, Some(code)) =>
            RoundConflicts.requalify(round.getId, pageIds, code, user, RoundDistributionHandler.dedupeKey(round.getId)) match {
              // ticked, but none disqualified any more (requalified meanwhile): nothing changed, and why
              case RoundConflicts.Outcome.Requalified(Nil) =>
                back(round).flashing("error" -> messages("coi.requalify.stale", round.number))
              case RoundConflicts.Outcome.Requalified(files) =>
                back(round).flashing("success" -> messages("coi.requalified", files.size, round.number))
              case refused => refusal(round, refused)(messages)
            }
        }
      }
    }

  /** The forms' fields, bound by [[filesForm]]: `f` with the files ticked (at least one, at most
    * [[RoundConflictsController.MaxFiles]]: more is refused, never cut) and the reason, if it is
    * one of the codes; otherwise back to the page with the error.
    */
  private def withFiles(round: Round, messages: Messages)(f: (Seq[Long], Option[String]) => Result)(implicit
      request: Request[AnyContent]
  ): Result =
    filesForm.bindFromRequest().fold(
      errors => {
        val tooMany = errors.errors("pageId").exists(_.message == "coi.too.many.selected")
        val reason  = errors.errors("reason").nonEmpty && errors.errors("pageId").isEmpty
        back(round).flashing("error" ->
          (if (tooMany) messages("coi.too.many.selected", RoundConflictsController.MaxFiles)
           else if (reason) messages("coi.requalify.reason.missing")
           else messages("error.invalid")))
      },
      {
        case (Nil, _)            => back(round).flashing("error" -> messages("coi.none.selected"))
        case (pageIds, reason)   => f(pageIds.distinct, reason)
      }
    )

  /** The round, checked in its own contest by `allowed` (root needs no membership): `f` with
    * the user in that contest; 404 for no round, 403 (logged, naming `roles`) otherwise.
    */
  private def withRound(user: User, id: Long, roles: Set[String], allowed: (User, Round) => Boolean)(
      f: (User, Round) => Result)(implicit request: Request[AnyContent]): Result =
    Round.findById(id) match {
      case None =>
        NotFound(views.html.errorPage(Some(user), "error.title", "error.round.not.found")(messagesApi.preferred(request), request))
      case Some(round) =>
        val inRound = Secured.inContest(user, round.contestId)
        if (allowed(inRound, round)) f(inRound, round)
        else onUnAuthorized(user, request, Secured.Denial.round(round, roles))
    }

  private def refusal(round: Round, outcome: RoundConflicts.Outcome)(messages: Messages)(implicit
      request: RequestHeader
  ): Result = {
    val text = outcome match {
      case RoundConflicts.Outcome.Open         => messages("coi.action.open", round.number)
      case RoundConflicts.Outcome.Frozen       => messages("coi.disqualify.frozen", round.number)
      // being set up (a round in review has no job running): not "its images are being distributed"
      case RoundConflicts.Outcome.Distributing if round.distributing => messages("coi.action.setup", round.number)
      case RoundConflicts.Outcome.Distributing => messages("coi.action.busy", round.number)
      // its Retry would undo the action (decision Q2): the half-applied message, its Retry first
      case RoundConflicts.Outcome.HalfApplied(key) => messages(key, round.number)
      case _                                   => messages("error.round.not.found")
    }
    back(round).flashing("error" -> text)
  }

  /** Back to Matching files' Disqualified tab, with the Rounds page's filter its forms posted (hidden fields); no
    * origin (the tab takes none).
    */
  private def back(round: Round)(implicit request: RequestHeader): Result =
    Redirect(RoundOrigin.filterOf(request).addTo(routes.RoundReviewController.files(round.getId, RoundImageJdbc.Status.Dq).url))

  /** The ticked files (`pageId[]`, page ids) and requalify's reason (one of the codes;
    * disqualify sends none), as typed form fields (secure-coding §1).
    */
  private val filesForm: Form[(Seq[Long], Option[String])] = Form(tuple(
    "pageId" -> seq(longNumber).verifying("coi.too.many.selected", _.distinct.size <= RoundConflictsController.MaxFiles),
    "reason" -> optional(text.verifying("coi.requalify.reason.missing", RoundConflicts.RequalifyReason.All.contains _))
  ))
}

object RoundConflictsController {

  /** Files per action: a round's conflicts are tens, not thousands. */
  val MaxFiles = 2000
}
