package controllers

import db.scalikejdbc.{AccountChangeJdbc, ContestJuryJdbc, TxRunner}
import play.api.i18n.I18nSupport
import play.api.mvc.{ControllerComponents, EssentialAction, Result}
import services.AccountChangeLog

import javax.inject.Inject

/** The contest's "Account changes" page (V96, the maintainer's decision of 2026-11-12): what the
  * contest's admins and root changed in other people's accounts in it. Only for the contest's
  * admins and root: it holds email addresses. Organizers, jurors and admins of other contests are
  * denied (403, logged on `security.authz`), the session's contest never switched by it but for
  * a page GET as every page ([[SecuredController.withAuth]]).
  */
class AccountChangeController @Inject() (cc: ControllerComponents, tx: TxRunner) extends SecuredController(cc)
    with I18nSupport {

  /** A page of the contest's entries, the newest first ([[AccountChangeLog.PageSize]] a page; a
    * page past the last shows the last). A contest that doesn't exist (for root) is not found.
    */
  def changes(contestId: Long, page: Int = 1): EssentialAction =
    withAuth(accountAdminPermission(Some(contestId))) { user => implicit request =>
      val size = AccountChangeLog.PageSize
      // the contest and the page's count and rows, with their accounts, in one read
      tx.read { implicit s =>
        ContestJuryJdbc.findById(contestId).map { contest =>
          // and the contest's series' grants, revocations and start-year changes (contest series plan §3.3)
          val series = contest.seriesId
          val total = AccountChangeJdbc.countByContest(contestId, series)
          val pages = math.max(1L, (total + size - 1) / size).toInt
          val shown = math.min(math.max(page, 1), pages)
          (contest, shown, pages,
            AccountChangeLog.rows(AccountChangeJdbc.findByContest(contestId, size, (shown - 1) * size, series)))
        }
      }.fold[Result](
        NotFound(views.html.errorPage(Some(user), "error.title", "error.contest.not.found"))
      ) { case (contest, shown, pages, rows) =>
        // email addresses: never kept by a cache
        Ok(views.html.accountChanges(user, contest, contestId, rows, shown, pages)).withHeaders(
          CACHE_CONTROL -> "no-store")
      }
    }
}
