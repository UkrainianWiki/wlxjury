package controllers

import db.scalikejdbc.{Round, TxRunner, User}
import modules.BlockingExecutionContext
import play.api.mvc.{ControllerComponents, EssentialAction}
import services.distribution.{
  RoundDistributionHandler,
  RoundMembershipHandler,
  RoundMembershipService,
  RoundQuorum,
  RoundRebalanceHandler
}
import services.jobs.JobJdbc
import views.RoundLabel

import javax.inject.Inject

/** Root's Abandon of a source edit (R4, `round_membership`) that failed after saving its change and can't be retried
  * (the maintainer's decision of 2026-11-30, docs/plans/2026-11-30-round-membership-apply.md):
  * [[RoundMembershipService.abandon]]. Root only, a POST with CSRF and a reason; the Rounds page offers it to root
  * beside such a job's status. Admins keep "Cancel only before the change is saved". R5: a quorum change (a
  * `round_rebalance` job of action `quorum`) failed after saving the new N, the same way. Back to the page it was
  * pressed on: the round header's (round/menu) by its origin (`from`, [[RoundOrigin.landing]]: that page of the job's
  * round, as filtered, on Matching files the tab it was pressed on), the Rounds page's by its `returnTo`, else the Rounds page.
  */
class RoundMembershipJobController @Inject() (cc: ControllerComponents, service: RoundMembershipService,
    blocking: BlockingExecutionContext, tx: TxRunner) extends SecuredController(cc) {

  def abandon(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(Set(User.ROOT_ROLE))) { user => implicit request =>
      val form = request.body.asFormUrlEncoded.getOrElse(Map.empty)
      def field(name: String) = form.get(name).flatMap(_.headOption)
      // the job and its round (for an origin's page and a refusal's labels) in one read, before the abandon's transaction
      val (job, round) = tx.read { implicit s =>
        val job = JobJdbc.findById(id).filter(j =>
          j.kind == RoundMembershipHandler.Kind ||
            j.kind == RoundRebalanceHandler.Kind && RoundRebalanceHandler.isQuorum(j))
        (job,
          job.filter(_.subjectType.contains(RoundDistributionHandler.SubjectType)).flatMap(_.subjectId)
            .flatMap(Round.findById(_)))
      }
      val fromHeader = for (origin <- RoundOrigin.of(request); r <- round) yield RoundOrigin.landing(origin, r, request)
      val back = Redirect(fromHeader.orElse(Secured.safeLocalPath(field("returnTo")))
        .getOrElse(routes.RoundController.rounds(job.flatMap(_.contestId)).url))
      job match {
        case None =>
          NotFound(
            views.html.errorPage(Some(user), "error.title", "error.not.found")(messagesApi.preferred(request), request))
        case Some(j) =>
          service.abandon(user, j.id, field("reason").getOrElse("")) match {
            case RoundMembershipService.Started(_) =>
              back.flashing("success" -> messagesApi.preferred(request)(
                if (j.kind == RoundMembershipHandler.Kind) RoundMembershipHandler.AbandonedKey
                else RoundQuorum.AbandonedKey))
            case RoundMembershipService.Refused(key, args) =>
              val messages = messagesApi.preferred(request)
              back.flashing("error" -> messages(key, RoundLabel.relabel(key, args, round.toSeq)(messages): _*))
          }
      }
    }
}
