package controllers

import db.scalikejdbc.{User, WriteTx}
import modules.BlockingExecutionContext
import play.api.mvc.{ControllerComponents, EssentialAction}
import services.imports.FirstUploadBackfillHandler
import services.jobs.JobScheduler

import javax.inject.Inject

/** The global first-upload metadata backfill is available only to root. */
class FirstUploadBackfillController @Inject() (cc: ControllerComponents, jobs: JobScheduler,
    blocking: BlockingExecutionContext)
    extends SecuredController(cc) {
  def start(): EssentialAction = withAuthOn(blocking)(rolePermission(Set(User.ROOT_ROLE))) { user => implicit request =>
    val messages = messagesApi.preferred(request)
    val back =
      Redirect(Secured.safeLocalPath(request.body.asFormUrlEncoded.flatMap(_.get("returnTo")).flatMap(_.headOption))
        .getOrElse(routes.RoundController.rounds(None).url))
    WriteTx.write(implicit session => jobs.enqueue(FirstUploadBackfillHandler.newJob(user))) match {
      case Right(job) =>
        jobs.started(job.id)
        back.flashing("success" -> messages("uploads.backfill.queued", job.id.toString))
      case Left(job) => back.flashing("error" -> messages("uploads.backfill.running", job.id.toString))
    }
  }
}
