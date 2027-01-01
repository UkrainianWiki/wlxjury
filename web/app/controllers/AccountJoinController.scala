package controllers

import db.scalikejdbc.{AccountJoinJdbc, ContestJuryJdbc, TxRunner, User}
import modules.BlockingExecutionContext
import play.api.i18n.I18nSupport
import play.api.mvc.{AnyContent, ControllerComponents, EssentialAction, Request, Result}
import scalikejdbc.DBSession
import services.jobs.Job
import services.jobs.{JobJdbc, JobScheduler}
import services.{AccountJoin, AccountJoinHandler, SendMail}
import ua.org.wikimedia.wlx.jury.ContestJury

import javax.inject.Inject

/** Joining accounts (the account join plan's J-2): the preview (`GET /admin/accounts/join`, the
  * accounts as `account`, repeated: a pair or a duplicates group, and the kept account as `kept`
  * once the performer chose it, J2: none preselected), the start (a form POST with the CSRF
  * token, one joined account into the kept one; a group is N−1 such joins, one at a time), and the
  * join's page (`GET /admin/accounts/join/:jobId`: its progress, result, Cancel and Retry).
  *
  * Who: root, or (from a contest, `contestId`) an admin of it who is an admin of every contest each
  * account is in or worked in ([[AccountJoin.mayPerform]]); everyone else gets the 403 page (logged
  * on `security.authz`), an account that doesn't exist or was retired the 404. Without `contestId`:
  * root only. Entry points: the duplicates report's "Join…" and the Edit user panel's "Join the
  * two accounts". Nothing is mailed unless the performer ticks "Tell both owners by email".
  */
class AccountJoinController @Inject() (cc: ControllerComponents, jobs: JobScheduler, blocking: BlockingExecutionContext,
    tx: TxRunner, mail: SendMail)
    extends SecuredController(cc)
    with I18nSupport {

  /** The preview: the accounts (2 to [[AccountJoin.MaxAccounts]]), and with `kept` the preview of
    * joining each other one into it.
    */
  def preview(contestId: Option[Long]): EssentialAction =
    // the builder first in the body (RouteAuthSpec): root without a contest, else its admins and root
    withAuthOn(blocking)(contestId.fold[Secured.DescribedPermission](rolePermission(Set(User.ROOT_ROLE)))(c =>
      accountAdminPermission(Some(c)))) { user => implicit request =>
      val ids = request.queryString.getOrElse("account", Nil).map(_.trim.toLongOption)
      val kept = request.getQueryString("kept").filter(_.trim.nonEmpty).map(_.trim.toLongOption)
      // the accounts, the user's rule over them and the page's previews in one read
      withAccounts(user, contestId, ids, kept)((contest, accounts, keptId) =>
        implicit s => pageReads(user, contest, accounts, keptId, Map.empty)) { (contest, accounts, keptId, reads) =>
        pageResult(user, contest, accounts, keptId, reads, None)
      }
    }

  /** Starts joining `joined` into `kept` (form fields; `account` repeated: the page's accounts, to
    * show it again), if the preview is still `signature`; `notify`: "Tell both owners by email".
    * Then the join's page; refused or changed, the preview again with why.
    */
  def start(contestId: Option[Long]): EssentialAction =
    withAuthOn(blocking)(contestId.fold[Secured.DescribedPermission](rolePermission(Set(User.ROOT_ROLE)))(c =>
      accountAdminPermission(Some(c)))) { user => implicit request =>
      val form = request.body.asFormUrlEncoded.getOrElse(Map.empty)
      def one(name: String) = form.get(name).flatMap(_.headOption).map(_.trim)
      val keptId = one("kept").flatMap(_.toLongOption)
      val joinedId = one("joined").flatMap(_.toLongOption)
      val ids = (form.getOrElse("account", Nil).map(_.trim.toLongOption) ++ Seq(keptId, joinedId)).distinct
      (keptId, joinedId) match {
        case (Some(k), Some(j)) if k != j =>
          withAccounts(user, contestId, ids, Some(Some(k)))((_, _, _) => _ => ()) { (contest, accounts, _, _) =>
            AccountJoin.start(user, contestId, k, j, one("signature").getOrElse(""),
              one("notify").contains("true") && !mail.switchedOff,
              jobs) match {
              case AccountJoin.Started(job)        => Redirect(routes.AccountJoinController.job(job.id))
              case AccountJoin.Refused(p, changed) =>
                page(user, contest, accounts, Some(k), Map(j -> p),
                  Some(if (changed) "account.join.changed" else "account.join.refused"))
              case AccountJoin.Gone       => notFound(user)
              case AccountJoin.NotAllowed => denied(user, request, contestId, Seq(k, j))
            }
          }
        case _ => BadRequest(views.html.errorPage(Some(user), "error.title", "error.bad.request"))
      }
    }

  /** The join's page: who joins whom, its progress and outcome, Cancel (before its first round) and
    * Retry; for who may manage it (the job's contest's admins under the performer's rule, root).
    */
  def job(jobId: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { user => implicit request =>
      // the action's read: the join's job, its two accounts and its contest; the permission is checked after it, on the
      // job it read (its rule reads on its own), and the accounts are shown only when it allows
      tx.read { implicit s =>
        JobJdbc.findById(jobId).filter(_.kind == AccountJoinJdbc.Kind).map { job =>
          val p = AccountJoinHandler.paramsOf(job)
          (job, User.findByIds(Seq(p.keptId, p.joinedId)).flatMap(u => u.id.map(_ -> u)).toMap,
            p.contestId.flatMap(ContestJuryJdbc.findById(_)))
        }
      } match {
        case Some((job, accounts, contest)) if mayManage(user, job) =>
          val p = AccountJoinHandler.paramsOf(job)
          Ok(views.html.accountJoinJob(user, job, accounts.get(p.keptId), accounts.get(p.joinedId),
            AccountJoinHandler.stateOf(job), contest))
            .withHeaders(CACHE_CONTROL -> "no-store")
        case Some((job, _, _)) =>
          Secured.logDenial(user, request, Secured.Denial(job.contestId, Some(s"job:${job.id}"), User.ADMIN_ROLES))
          notFound(user)
        case None => notFound(user)
      }
    }

  /** Root abandons a failed join after its first round step ([[AccountJoin.abandon]]): the job
    * cancelled, both accounts released, what moved left with the kept account. Back to its page.
    */
  def abandon(jobId: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(Set(User.ROOT_ROLE))) { user => implicit request =>
      AccountJoin.abandon(user, jobId) match {
        case Right(job)                                          => Redirect(routes.AccountJoinController.job(job.id))
        case Left(AccountJoin.AbandonRefused("error.not.found")) => notFound(user)
        case Left(refused)                                       =>
          Redirect(routes.AccountJoinController.job(jobId)).flashing(
            "error" -> messagesApi.preferred(request)(refused.key))
      }
    }

  private def mayManage(user: User, job: Job): Boolean = {
    // a real Admin row, or a live series grant that reaches the contest (CA17), never a merged role
    val inJobContest = job.contestId.fold(user)(Secured.inContestReal(user, _))
    contestPermission(User.ADMIN_ROLES, job.contestId, accountReach = true)(inJobContest) &&
      jobs.handler(job.kind).forall(_.mayManage(job, user))
  }

  private def notFound(user: User)(implicit request: Request[AnyContent]): Result =
    NotFound(views.html.errorPage(Some(user), "error.title", "error.not.found"))

  private def denied(user: User, request: Request[AnyContent], contestId: Option[Long], ids: Seq[Long]): Result =
    onUnAuthorized(user, request,
      Secured.Denial(contestId, Some(s"accounts:${ids.distinct.sorted.mkString(",")}"),
        Set(User.ADMIN_ROLE), Some("not_an_admin_of_every_contest")))

  /** Runs `f` with the contest, the accounts (2 to MaxAccounts, ascending, none retired), the
    * kept one (one of them) and what `more` reads with them, if the ids parse, exist and the user
    * may join them: `more` reads in the same read, only then.
    */
  private def withAccounts[A](user: User, contestId: Option[Long], ids: Seq[Option[Long]],
      kept: Option[Option[Long]])(more: (Option[ContestJury], Seq[User], Option[Long]) => DBSession => A)(
      f: (Option[ContestJury], Seq[User], Option[Long], A) => Result)(implicit request: Request[AnyContent]): Result = {
    val distinct = ids.flatten.distinct.sorted
    if (ids.exists(_.isEmpty) || kept.exists(
        _.isEmpty) || distinct.size < 2 || distinct.size > AccountJoin.MaxAccounts ||
        kept.flatten.exists(k => !distinct.contains(k)))
      BadRequest(views.html.errorPage(Some(user), "error.title", "error.bad.request"))
    else {
      // the contest, the accounts, the user's rule over them and, if it allows, what `more` reads, in
      // one read
      val (contest, accounts, allowed, read) = tx.read { implicit s =>
        val contest = contestId.flatMap(ContestJuryJdbc.findById(_))
        val accounts = User.findByIds(distinct).filter(_.deletedAt.isEmpty).sortBy(_.getId)
        val allowed = AccountJoin.mayPerform(user, accounts)
        val read = Option.when(!(contestId.nonEmpty && contest.isEmpty) && accounts.size == distinct.size && allowed)(
          more(contest, accounts, kept.flatten)(s)
        )
        (contest, accounts, allowed, read)
      }
      if (contestId.nonEmpty && contest.isEmpty)
        NotFound(views.html.errorPage(Some(user), "error.title", "error.contest.not.found"))
      else if (accounts.size != distinct.size) notFound(user)
      else if (!allowed) denied(user, request, contestId, distinct)
      else f(contest, accounts, kept.flatten, read.get)
    }
  }

  /** The page: the accounts with the kept-account choice, and with `kept` each other one's preview
    * (`shown`: previews computed already, by the start). The start's refusal reads it after the
    * start's transaction, in a read of its own.
    */
  private def page(user: User, contest: Option[ContestJury], accounts: Seq[User], kept: Option[Long],
      shown: Map[Long, AccountJoin.Preview], message: Option[String])(implicit request: Request[AnyContent]): Result =
    pageResult(user, contest, accounts, kept, tx.read(implicit s => pageReads(user, contest, accounts, kept, shown)),
      message)

  /** What the page reads: the verified owners, the accounts that may be kept and the previews not
    * computed yet.
    */
  private def pageReads(user: User, contest: Option[ContestJury], accounts: Seq[User], kept: Option[Long],
      shown: Map[Long, AccountJoin.Preview])(implicit session: DBSession): AccountJoinController.PageReads = {
    val contestId = contest.flatMap(_.id)
    val verified = accounts.map(_.getId).filter(AccountJoinJdbc.ownerVerifiedEmail(_)).toSet
    val keepable = if (verified.isEmpty) accounts.map(_.getId).toSet else verified
    val previews = kept.filter(keepable).flatMap(k => accounts.find(_.id.contains(k))).toSeq.flatMap { k =>
      accounts.filterNot(_.id == k.id).map(j => shown.getOrElse(j.getId, AccountJoin.preview(user, k, j, contestId)))
    }
    AccountJoinController.PageReads(verified, keepable, previews)
  }

  private def pageResult(user: User, contest: Option[ContestJury], accounts: Seq[User], kept: Option[Long],
      reads: AccountJoinController.PageReads, message: Option[String])(
      implicit request: Request[AnyContent]): Result = {
    val AccountJoinController.PageReads(verified, keepable, previews) = reads
    val result =
      Ok(views.html.accountJoin(user, contest, accounts, keepable, verified, kept.filter(keepable), previews, message,
        mailOn = !mail.switchedOff))
        .withHeaders(CACHE_CONTROL -> "no-store")
    if (message.nonEmpty) result.copy(header = result.header.copy(status = CONFLICT)) else result
  }
}

object AccountJoinController {

  /** The join page's reads ([[AccountJoinController]]'s `pageReads`). */
  private final case class PageReads(verified: Set[Long], keepable: Set[Long], previews: Seq[AccountJoin.Preview])

  /** The preview's address for the accounts `ids`, from `contestId` (None: root's, outside a contest). */
  def previewUrl(contestId: Option[Long], ids: Seq[Long]): String = {
    val base = routes.AccountJoinController.preview(contestId).url
    val query = ids.distinct.map(id => s"account=$id").mkString("&")
    base + (if (base.contains('?')) "&" else "?") + query
  }
}
