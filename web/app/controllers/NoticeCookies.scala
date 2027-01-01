package controllers

import db.scalikejdbc.User
import play.api.mvc.{Cookie, RequestHeader, Result}
import scalikejdbc.DBSession
import services.AccountNotices
import services.AccountNotices.Notice

/** What this browser keeps of an account's notices ([[AccountNotices]]): which the owner dismissed (a cookie), and
  * whether there are any to see (a session flag).
  */
object NoticeCookies {

  /** The session flag set at sign-in while the account has notices to see. */
  val SessionKey = "accountNotices"

  /** The cookie of the newest notice dismissed in this browser: `<accountId>.<changeId>`. */
  val CookieName = "wlx_notices_seen"

  /** The newest notice id dismissed in this browser by `accountId` (0: none). */
  def seenUpTo(request: RequestHeader, accountId: Long): Long =
    request.cookies.get(CookieName).map(_.value).flatMap { v =>
      v.split('.') match {
        case Array(id, change) if id == accountId.toString => change.toLongOption
        case _                                             => None
      }
    }.getOrElse(0L)

  /** The account's notices not dismissed in this browser. */
  def pendingFor(request: RequestHeader, user: User)(implicit session: DBSession): Seq[Notice] =
    user.id.fold(Seq.empty[Notice])(id => AccountNotices.pending(id, seenUpTo(request, id)))

  /** `result` with the notices up to `changeId` dismissed in this browser, the session flag gone;
    * the cookie `Secure` as the session's is (`secure`).
    */
  def dismissed(result: Result, accountId: Long, changeId: Long, secure: Boolean)(
      implicit request: RequestHeader): Result =
    result
      .withCookies(Cookie(CookieName, s"$accountId.$changeId", maxAge = Some(AccountNotices.ShownDays * 86400),
        path = "/",
        secure = secure, httpOnly = true, sameSite = Some(Cookie.SameSite.Lax)))
      .removingFromSession(SessionKey)
}
