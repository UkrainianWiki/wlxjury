package controllers

import db.scalikejdbc.{Round, RoundConflicts, User}
import modules.BlockingExecutionContext
import play.api.data.Form
import play.api.data.Forms.{boolean, longNumber, optional, seq, text, tuple}
import play.api.i18n.Messages
import play.api.mvc.{AnyContent, ControllerComponents, EssentialAction, Request, Result}
import services.distribution.{RoundConflictsHandler, RoundConflictsService}
import services.jobs.{Job, JobError}

import javax.inject.Inject

/** A round's conflicts of interest (docs/plans/2026-11-02-round-images-two-step.md, §7 and
  * P1b): disqualify and requalify, the forms of Matching files' Disqualified tab
  * (`…/files?tab=dq`, design D step 4: [[RoundReviewController.files]], `round/files/disqualified`), which lists the
  * files in the round that are conflicts now (the re-check), the disqualified ones with their reason and whether they
  * still match, and the history. Its old page, `…/conflicts`, redirects there ([[RetiredRoundPages.conflicts]]).
  *
  * A press writes no file: it posts a rule (the people ticked or every conflict; a page's ticked files or those whose
  * conflict has ended: docs/plans/2026-12-06-disqualify-open-round.md, part 2). [[RoundConflictsService.queue]] turns
  * the rule into the files under the round's lock and queues a `round_conflicts` job of them (part 1), which disqualifies
  * or requalifies them a window at a time, holding the round; the tab shows its status. The forms: the round's contest's
  * admins and root, the round checked in its own contest ([[Secured.inContest]]), 404 if there is none; POSTs with the CSRF token, never switching the
  * session's contest; on a round open to its jurors as on a stopped one (part 3: the job pauses an open round for its
  * jurors and reopens it, said after "queued"); refused while the round is being set up, held by a job of its key or
  * frozen for another round's, while a change of its files or jurors per file is half applied (its Retry would undo
  * them; decision Q2), and to an admin who judges the open round (as a source change is), in the tab's words
  * ([[RoundConflictsService.pressed]]). The tab shows them only where `flow.RoundActions` offers them; a POST that
  * arrives anyway (a stale tab, a crafted request) is refused here with the reason. Every outcome lands on the tab at
  * the pages of its tables and with the Rounds page's filter the form posted.
  */
class RoundConflictsController @Inject() (
    cc: ControllerComponents,
    blocking: BlockingExecutionContext,
    conflicts: RoundConflictsService
) extends Secured(cc)
    with play.api.i18n.I18nSupport {

  /** Who may disqualify and requalify: the round's contest's admins, and root. */
  private def mayEdit(user: User, round: Round): Boolean =
    contestPermission(User.ADMIN_ROLES, Some(round.contestId))(user)

  /** "Disqualify the files of the ticked people": a job of their files that are conflicts of interest now (`person[]`,
    * the people's account ids), or of every conflict of interest of the round now (`all`); one of the two, never a
    * file's id (the tab ticks people, not files: docs/plans/2026-12-06-disqualify-open-round.md, part 2).
    */
  def disqualify(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { sessionUser => implicit request =>
      withRound(sessionUser, id, User.ADMIN_ROLES, mayEdit) { (user, round) =>
        val messages = messagesApi.preferred(request)
        disqualifyForm.bindFromRequest().fold(
          _ => back(round).flashing("error" -> messages("error.invalid")),
          {
            case (people, all, pageIds) if pageIds.nonEmpty || (all && people.nonEmpty) =>
              back(round).flashing("error" -> messages("error.invalid"))
            case (Nil, false, _) => back(round).flashing("error" -> messages("coi.people.none.selected"))
            case (people, all, _) =>
              val selection =
                if (all) RoundConflictsService.Selection.All else RoundConflictsService.Selection.People(people.distinct)
              answer(round, conflicts.queue(user, round, RoundConflictsHandler.Action.Disqualify, selection, None,
                RoundConflictsHandler.Source.Tab), "coi.disqualified")(messages)
          }
        )
      }
    }

  /** "Requalify" of the files ticked on a page of the tab (`pageId[]`, at most [[RoundConflicts.PageSize]]: more is
    * refused whole, never cut), with a reason (`reason`, a code): a job of those disqualified now; or "Requalify the
    * files whose conflict has ended" (`ended`, no file's id): a job of the files disqualified as conflicts of interest
    * whose author is no one's now, with the reason `conflict_ended`.
    */
  def requalify(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { sessionUser => implicit request =>
      withRound(sessionUser, id, User.ADMIN_ROLES, mayEdit) { (user, round) =>
        val messages = messagesApi.preferred(request)
        def queue(selection: RoundConflictsService.Selection, reason: String) =
          answer(round, conflicts.queue(user, round, RoundConflictsHandler.Action.Requalify, selection, Some(reason),
            RoundConflictsHandler.Source.Tab), "coi.requalified")(messages)
        requalifyForm.bindFromRequest().fold(
          errors => {
            val reason = errors.errors("reason").nonEmpty && errors.errors("pageId").isEmpty
            back(round).flashing("error" -> messages(if (reason) "coi.requalify.reason.missing" else "error.invalid"))
          },
          {
            case (pageIds, true, _) if pageIds.nonEmpty => back(round).flashing("error" -> messages("error.invalid"))
            case (_, true, _)          => queue(RoundConflictsService.Selection.Ended, RoundConflicts.RequalifyReason.ConflictEnded)
            case (Nil, _, _)           => back(round).flashing("error" -> messages("coi.none.selected"))
            case (_, _, None)          => back(round).flashing("error" -> messages("coi.requalify.reason.missing"))
            case (pageIds, _, Some(r)) => queue(RoundConflictsService.Selection.Pages(pageIds.distinct), r)
          }
        )
      }
    }

  /** Back to the tab: the job queued, said with `queuedKey` (its files, the round), or why not (a refusal in the tab's
    * words, nothing left to do: a stale tab), each a message key.
    */
  private def answer(round: Round, queued: Either[JobError, Job], queuedKey: String)(messages: Messages)(implicit
      request: Request[AnyContent]): Result =
    queued match {
      case Right(job)  => back(round).flashing("success" -> (messages(queuedKey, RoundConflictsHandler.askedOf(job), views.RoundLabel.of(round)(messages)) +
        RoundConflictsService.pausedNote(round)(messages)))
      case Left(error) => back(round).flashing("error" -> refusal(round, error)(messages))
    }

  /** A refusal of the round's own checks (`RoundConflictsService.queue`: being set up, busy, nothing left to change),
    * its only argument the round's number, names the round as its tab's heading and the reason in the buttons' place
    * do (`views.RoundLabel`); any other error as it is.
    */
  private def refusal(round: Round, error: JobError)(messages: Messages): String =
    if (error.args == Seq(round.number.toString)) messages(error.key, views.RoundLabel.of(round)(messages))
    else error.message(messages)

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

  /** Back to Matching files' Disqualified tab, at the pages of its two tables and with the Rounds page's filter its
    * forms posted (hidden fields: [[DisqualifiedTab.TabPages]], the filter); no origin (the tab takes none).
    */
  private def back(round: Round)(implicit request: Request[AnyContent]): Result =
    Redirect(DisqualifiedTab.urlOf(round, RoundOrigin.filterOf(request), DisqualifiedTab.TabPages.of(name =>
      DisqualifiedTab.TabPages.form(name).bindFromRequest().fold(_ => None, identity))))

  /** Disqualify's rule, as typed form fields (secure-coding §1): the people ticked (`person[]`, account ids) or `all`;
    * a file's id (`pageId[]`) only to refuse it.
    */
  private val disqualifyForm: Form[(Seq[Long], Boolean, Seq[Long])] = Form(tuple(
    "person" -> seq(longNumber),
    "all"    -> boolean,
    "pageId" -> seq(longNumber)
  ))

  /** Requalify's rule: the files ticked on a page (`pageId[]`, page ids, at most a page's) with a reason (one of the
    * codes), or `ended`.
    */
  private val requalifyForm: Form[(Seq[Long], Boolean, Option[String])] = Form(tuple(
    "pageId" -> seq(longNumber).verifying("error.invalid", _.size <= RoundConflicts.PageSize),
    "ended"  -> boolean,
    "reason" -> optional(text.verifying("coi.requalify.reason.missing", RoundConflicts.RequalifyReason.All.contains _))
  ))
}
