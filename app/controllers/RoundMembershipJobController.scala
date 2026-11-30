package controllers

import db.scalikejdbc.User
import modules.BlockingExecutionContext
import play.api.mvc.{ControllerComponents, EssentialAction}
import services.distribution.{RoundMembershipHandler, RoundMembershipService}
import services.jobs.JobJdbc

import javax.inject.Inject

/** Root's Abandon of a source edit (R4, `round_membership`) that failed after saving its change and can't be retried
  * (the maintainer's decision of 2026-11-30, docs/plans/2026-11-30-round-membership-apply.md):
  * [[RoundMembershipService.abandon]]. Root only, a POST with CSRF and a reason; the Rounds page offers it to root
  * beside such a job's status. Admins keep "Cancel only before the change is saved".
  */
class RoundMembershipJobController @Inject() (cc: ControllerComponents, service: RoundMembershipService,
    blocking: BlockingExecutionContext) extends Secured(cc) {

  def abandon(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(Set(User.ROOT_ROLE))) { user => implicit request =>
      val form = request.body.asFormUrlEncoded.getOrElse(Map.empty)
      def field(name: String) = form.get(name).flatMap(_.headOption)
      val job = JobJdbc.findById(id).filter(_.kind == RoundMembershipHandler.Kind)
      val back = Redirect(Secured.safeLocalPath(field("returnTo"))
        .getOrElse(routes.RoundController.rounds(job.flatMap(_.contestId)).url))
      job match {
        case None =>
          NotFound(views.html.errorPage(Some(user), "error.title", "error.not.found")(messagesApi.preferred(request), request))
        case Some(j) =>
          service.abandon(user, j.id, field("reason").getOrElse("")) match {
            case RoundMembershipService.Started(_) =>
              back.flashing("success" -> messagesApi.preferred(request)(RoundMembershipHandler.AbandonedKey))
            case RoundMembershipService.Refused(key, args) =>
              back.flashing("error" -> messagesApi.preferred(request)(key, args: _*))
          }
      }
    }
}
