package controllers

import db.scalikejdbc.{Round, User, WriteTx}
import modules.BlockingExecutionContext
import play.api.mvc.{AnyContent, ControllerComponents, EssentialAction, Request, Result}
import scalikejdbc.DB
import services.distribution.RoundImageCheckHandler
import services.jobs.{Job, JobScheduler, NewJob}
import views.ImageCheckSummary

import javax.inject.Inject

/** Queues `round_image_check` jobs ([[RoundImageCheckHandler]]), the repair of a round's file list (`round_image`)
  * from its votes: one round's, from its Matching files' first tab (design D, step 4, task 7; Round info before), or
  * every round's and the criteria rates', from the Rounds
  * page. Root only (the maintainer's decision of 2026-12-02: needed almost never, and an admin's button suggested the
  * round's files were broken); a contest's admin whose round's counts look wrong asks root. POSTs with the CSRF token
  * (the forms' `csrfField`); a repair already queued or running is not queued again (its dedupe key).
  */
class RoundImageCheckController @Inject() (
    cc: ControllerComponents,
    jobs: JobScheduler,
    blocking: BlockingExecutionContext
) extends SecuredController(cc) {

  /** "Repair the round's file list" on the round's Matching files (its first tab): root only (another account's request
    * is refused by the builder, logged on `security.authz`, before the round is looked up), in any phase; a missing
    * round is the 404 page. Back to the page that posted it (`from`, Matching files by default) with the Rounds page's
    * filter ([[RoundOrigin]]).
    */
  def checkRound(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(Set(User.ROOT_ROLE))) { user => implicit request =>
      Round.findById(id) match {
        case None =>
          NotFound(views.html.errorPage(Some(user), "error.title", "error.round.not.found")(
            messagesApi.preferred(request), request))
        case Some(round) =>
          queue(RoundImageCheckHandler.roundJob(round.getId, round.contestId, user), all = false,
            RoundOrigin.landingOf(request, round, RoundOrigin.Review))
      }
    }

  /** "Repair every round's file list" on the Rounds page: root only. */
  def checkAll(): EssentialAction =
    withAuthOn(blocking)(rolePermission(Set(User.ROOT_ROLE))) { user => implicit request =>
      queue(RoundImageCheckHandler.allJob(user), all = true, routes.RoundController.rounds(None).url)
    }

  /** Queues the job; its messages name one round's repair or every round's (`all`, the keys' `.all`). */
  private def queue(job: NewJob, all: Boolean, fallback: String)(implicit request: Request[AnyContent]): Result = {
    val messages = messagesApi.preferred(request)
    val back = Redirect(
      Secured.safeLocalPath(request.body.asFormUrlEncoded.flatMap(_.get("returnTo")).flatMap(_.headOption))
        .getOrElse(fallback))
    WriteTx.write(implicit session => jobs.enqueue(job)) match {
      case Right(queued) =>
        jobs.started(queued.id)
        back.flashing(
          "success" -> messages(ImageCheckSummary.key("round.images.check.queued", all), queued.id.toString))
      case Left(active: Job) =>
        back.flashing(
          "error" -> messages(ImageCheckSummary.key("round.images.check.running", all), active.id.toString))
    }
  }
}
