package controllers

import db.scalikejdbc.{TxRunner, User}
import modules.BlockingExecutionContext
import play.api.i18n.Messages
import play.api.libs.json.{JsObject, Json}
import play.api.mvc.{AnyContent, ControllerComponents, EssentialAction, Request, RequestHeader, Result}
import services.jobs.{Job, JobJdbc, JobScheduler, JobStatus}
import services.jobs.{JobHandler, JobTitle}
import views.JobTitleText

import javax.inject.Inject

/** Status, Cancel and Retry of background jobs (services.jobs), for any job kind: the
  * admins of the job's contest only (a job without a contest: root).
  */
class JobController @Inject() (cc: ControllerComponents, jobs: JobScheduler, blocking: BlockingExecutionContext,
    tx: TxRunner) extends SecuredController(cc) {

  /** The job's status as JSON, polled by public/javascripts/job-status.js: a few primary
    * key lookups, so on Play's default dispatcher, not queued behind slow gallery pages on
    * the blocking one (measured: 494 ms mean there during a 10-admin run). Errors are JSON
    * too, and the poll never switches the session's contest.
    */
  def status(id: Long): EssentialAction =
    Action { request =>
      userFromRequest(request).fold[Result](Unauthorized(Json.obj("error" -> "unauthenticated"))) { user =>
        // the job and a queued one's position in one read; the permission check after it, on the job it read
        val read = tx.read { implicit s =>
          JobJdbc.findById(id).map(j => j -> Option.when(j.status == JobStatus.Queued)(JobJdbc.queuePosition(j.id)))
        }
        withJob(user, read.map(_._1), request, json = true)(job =>
          Ok(JobController.json(job, read.flatMap(_._2), jobs)(cc.messagesApi.preferred(request))))
      }
    }

  def cancel(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { user => implicit request =>
      withJob(user, tx.read(implicit s => JobJdbc.findById(id)), request) { job =>
        jobs.cancelOrRefuse(job.id, user.id) match {
          // what the cancelled job left, if its handler says (a reassign stopped part-way)
          case Right(cancelled) =>
            cancelled.flatMap(c => jobs.handler(c.kind).flatMap(_.cancelledNote(c))) match {
              case Some(note) => back(request, job).flashing("success" -> note.message(messagesApi.preferred(request)))
              case None       => back(request, job)
            }
          case Left(refused) =>
            back(request, job).flashing("error" -> messagesApi.preferred(request)(refused.messageKey, refused.args: _*))
        }
      }
    }

  def retry(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { user => implicit request =>
      withJob(user, tx.read(implicit s => JobJdbc.findById(id)), request) { job =>
        jobs.retry(job.id, by = user.id) match {
          case Right(_)      => back(request, job)
          case Left(refused) =>
            back(request, job).flashing("error" -> messagesApi.preferred(request)(refused.messageKey, refused.args: _*))
        }
      }
    }

  /** Runs `f` with the job (`found`: the action's read of it) if `user` administers its contest, checked in that contest
    * (one of the user's others than the session's, too); the session's contest stays as it is.
    * A job of a contest the user does not administer is answered exactly as a missing one,
    * so that its id says nothing of it; the denial is still logged ([[Secured.logDenial]]).
    */
  private def withJob(user: User, found: Option[Job], request: RequestHeader, json: Boolean = false)(
      f: Job => Result): Result =
    found match {
      case Some(job) if JobController.mayManage(user, job, jobs.handler(job.kind)) => f(job)
      case Some(job)                                                               =>
        Secured.logDenial(user, request, Secured.Denial(job.contestId, Some(s"job:${job.id}"), User.ADMIN_ROLES))
        notFound(user, request, json)
      case None => notFound(user, request, json)
    }

  /** No such job: JSON for the status poll, else the error page. */
  private def notFound(user: User, request: RequestHeader, json: Boolean): Result =
    if (json) Secured.jsonError(NOT_FOUND, "not_found", Some(user))(request)
    else NotFound(
      views.html.errorPage(Some(user), "error.title", "error.not.found")(cc.messagesApi.preferred(request), request))

  /** Back to the page the button was on (a local path only), else the contest's rounds. */
  private def back(request: Request[AnyContent], job: Job): Result = {
    val returnTo = Secured.safeLocalPath(
      request.body.asFormUrlEncoded.flatMap(_.get("returnTo")).flatMap(_.headOption)
    )
    Redirect(returnTo.getOrElse(routes.RoundController.rounds(job.contestId).url))
  }
}

object JobController {

  /** Whether `user` may see the job's status, Cancel and Retry: the job page's one rule ([[JobController]]'s `withJob`),
    * which a page showing a job's buttons asks too (Matching files' Disqualified tab, the Rounds page's job column), so that
    * the two never drift. The user administers the job's contest by a real Admin row, or by a live series grant that
    * reaches it for the account rules (CA17): [[Secured.realAdminOf]], never a merged role (contest series plan §3.3,
    * account-kind jobs); and the job's handler allows it ([[services.jobs.JobHandler.mayManage]]).
    */
  def mayManage(user: User, job: Job, handler: Option[JobHandler]): Boolean =
    allowed(user, job, handler, Secured.realAdminOf(user, job.contestId))

  /** Of `jobs`, the ids of those [[mayManage]] allows `user`, by the same rule: [[Secured.realAdminOf]] asked once per
    * contest of the jobs, not once per job (a series admin's reach is a read: the Rounds page's job column reads it once,
    * as #369 reads that page in a fixed number of statements; review of 2026-12-10).
    */
  def managed(user: User, jobs: Iterable[Job], handler: String => Option[JobHandler]): Set[Long] = {
    val admin = jobs.map(_.contestId).toSet[Option[Long]].map(c => c -> Secured.realAdminOf(user, c)).toMap
    jobs.filter(j => allowed(user, j, handler(j.kind), admin(j.contestId))).map(_.id).toSet
  }

  /** [[mayManage]]'s rule, with `realAdmin` [[Secured.realAdminOf]]'s answer for the job's contest. */
  private def allowed(user: User, job: Job, handler: Option[JobHandler], realAdmin: Boolean): Boolean =
    realAdmin && handler.forall(_.mayManage(job, user))

  /** `title` only for a job whose title names no round ([[services.jobs.JobTitle.Plain]]). `error` is the failure's message (a key and a log reference: [[services.jobs.JobError]]),
    * `errorKey` and `errorReference` the same as data; never an exception's text. `queuePosition`: a queued job's
    * ([[JobJdbc.queuePosition]]), read by the caller.
    */
  def json(job: Job, queuePosition: Option[Int], jobs: JobScheduler)(implicit messages: Messages): JsObject =
    Json.obj(
      "id" -> job.id,
      "kind" -> job.kind,
      // a title that names no round (an import, an account join); a round's job has none here: its page labels it
      // (snippets/jobStatus), and a poll every few seconds reads no round for it
      "title" -> (jobs.title(job) match {
        case plain: JobTitle.Plain => Some(JobTitleText(plain))
        case _: JobTitle.OfRound   => None
      }),
      "status" -> job.status,
      "active" -> job.isActive,
      "progressDone" -> job.progressDone,
      "progressTotal" -> job.progressTotal,
      "progressUnit" -> job.progressUnit,
      "error" -> job.failure.map(_.message),
      "errorKey" -> job.failure.map(_.key),
      "errorReference" -> job.failure.flatMap(_.reference),
      "queuePosition" -> queuePosition,
      "subjectType" -> job.subjectType,
      "subjectId" -> job.subjectId,
      "createdAt" -> job.createdAt.toString,
      "startedAt" -> job.startedAt.map(_.toString),
      "finishedAt" -> job.finishedAt.map(_.toString),
      "details" -> jobs.handler(job.kind).fold(JsObject.empty)(_.details(job)),
      // when the page's script asks again while the job is active (jobs.statusPollInterval; job-status.js, job-wait.js,
      // round-form-wait.js)
      "pollMs" -> jobs.settings.statusPollInterval.toMillis
    )
}
