package modules

import controllers.{Secured, SessionLifetime}
import db.scalikejdbc.{PoolTxRunner, User}
import org.apache.pekko.stream.Materializer
import play.api.Logger
import play.api.http.HeaderNames.CACHE_CONTROL
import play.api.mvc._
import play.api.mvc.request.{Cell, RequestAttrKey}
import services.LoginNames

import java.util.Locale
import javax.inject.{Inject, Singleton}
import scala.concurrent.ExecutionContext

/** The session's lifetime on every request (security batch S3; [[SessionLifetime]]), before any
  * other filter, so that the CSRF filter and the actions see the session as it is here:
  *
  *  - a signed-in session past its absolute or idle limit loses its sign-in keys
  *    ([[SessionLifetime.SignInKeys]]) for this request and in the browser (logged
  *    `session_expired`);
  *  - a session from before S3 (no [[SessionLifetime.IssuedAt]] or [[SessionLifetime.LastSeen]])
  *    is upgraded in place, but only within the upgrade window (V80, `session_upgrade_window`:
  *    30 days from the S3 deploy, read once, [[SessionUpgradeWindow]]): if it still resolves by
  *    S2's rules (its name, version 0 or the version and account it has), it gets the account's
  *    id and version and both times as now; otherwise it loses its sign-in. After the window such
  *    a cookie is signed out (`old_cookie_expired`), so a replayed copy of an old cookie, which
  *    would be upgraded afresh on every request, does not live forever. Only these requests read
  *    the database here;
  *  - [[SessionLifetime.LastSeen]] is refreshed once it is [[SessionLifetime.Settings.touchEvery]]
  *    old, so that a busy session sets a cookie every few minutes, not on every response.
  *
  * An upgrade or a refresh is written to the browser only by a page the browser opens or a POST
  * ([[Secured.isPageRequest]]): a thumbnail, a poll or a fragment loaded alongside, which may
  * answer after a sign-out or a password change in this browser, must not put the session it
  * started with back; it runs with the session as sent. A sign-out for the limits is written by
  * every response.
  *
  * The session cookie leaves without Max-Age (Play's `session.maxAge` is unset: a browser-session
  * cookie) unless "Keep me signed in" was checked ([[SessionLifetime.Keep]]): then this filter
  * writes it, the same cookie with Max-Age ([[SessionLifetime.maxAgeSeconds]]). A response a
  * shared cache may keep never gets a session cookie from here (as Play's CSRF filter).
  *
  * The account's version (a sign-out everywhere, a password change, root's "end sessions") is
  * checked by [[Secured.sessionUserOf]], as before, with no extra query here.
  */
@Singleton
class SessionLifetimeFilter(
    sessionBaker: SessionCookieBaker,
    settings: SessionLifetime.Settings,
    now: () => Long,
    upgradeWindow: SessionUpgradeWindow
)(implicit val mat: Materializer, ec: ExecutionContext)
    extends EssentialFilter {

  @Inject() def this(sessionBaker: SessionCookieBaker)(implicit mat: Materializer, ec: ExecutionContext) =
    this(sessionBaker, SessionLifetime.default, () => SessionLifetime.nowSeconds(), new SessionUpgradeWindow())

  private val logger = Logger("security.auth")

  override def apply(next: EssentialAction): EssentialAction = EssentialAction { request =>
    val session = request.session
    val at = now()
    // signed out: only a sign-in's new session may need this filter's cookie
    if (session.get(Secured.UserName).isEmpty) next(request).map(respond(_, None, at))
    else {
      // an upgrade or a refresh goes to the browser only from a page or a POST
      val writes = Secured.isPageRequest(request) || request.method == "POST"
      // None: a pre-S3 cookie while the window can't be read (a database hiccup): run the request
      // with the session as sent, neither upgraded nor signed out (sessionUserOf still checks it)
      val checked: Option[Either[String, Session]] =
        SessionLifetime.expiry(session, at, settings) match {
          case Some(reason)                                   => Some(Left(reason))
          case None if !SessionLifetime.needsUpgrade(session) => Some(Right(session))
          case None                                           =>
            upgradeWindow.state(at) match {
              case SessionUpgradeWindow.Unknown => None
              case SessionUpgradeWindow.Closed  => Some(Left("old_cookie_expired"))
              case SessionUpgradeWindow.Open    => Some(upgraded(session, at, writes).toRight("old_cookie_unmatched"))
            }
        }
      checked match {
        case None               => next(request).map(respond(_, None, at))
        case Some(Left(reason)) =>
          logger.info(s"session_expired reason=$reason accountId=${session.get(Secured.AccountId).getOrElse("none")}")
          val signedOut = session -- SessionLifetime.SignInKeys
          next(withSession(request, signedOut)).map(respond(_, Some(signedOut), at))
        case Some(Right(live)) =>
          val touched =
            if (SessionLifetime.needsTouch(live, at, settings)) live + (SessionLifetime.LastSeen -> at.toString)
            else live
          // a script's request runs with the session as the browser has it (which still passes
          // Secured.sessionUserOf: a pre-S3 one resolves as before), so that nothing in it (the CSRF
          // filter adding its token, say) writes the upgrade or the refresh either
          if (touched == session || !writes) next(request).map(respond(_, None, at))
          else next(withSession(request, touched)).map(respond(_, Some(touched), at))
      }
    }
  }

  /** A session from before S3 with the account's id and version and both times as now, if it
    * still resolves by S2's rules ([[Secured.sessionMatches]], by its exact name); else None.
    */
  private def upgraded(session: Session, at: Long, logged: Boolean): Option[Session] =
    for {
      name <- session.get(Secured.UserName)
      user <- PoolTxRunner.read(implicit s => User.byUserName(LoginNames.normalize(name)))
      if Secured.sessionMatches(user, session.get(Secured.AuthVersion), session.get(Secured.AccountId))
    } yield {
      if (logged) logger.info(s"session_upgraded accountId=${user.getId}")
      session +
        (Secured.AccountId -> user.getId.toString) +
        (Secured.AuthVersion -> user.authVersion.toString) +
        (SessionLifetime.IssuedAt -> session.get(SessionLifetime.IssuedAt).getOrElse(at.toString)) +
        (SessionLifetime.LastSeen -> at.toString)
    }

  private def withSession(request: RequestHeader, session: Session): RequestHeader =
    request.addAttr(RequestAttrKey.Session, Cell(session))

  /** The response with its session: the action's own if it set one, else `changed` (an
    * upgrade, a refresh, a sign-in taken out); a persistent one as this filter's cookie.
    */
  private def respond(result: Result, changed: Option[Session], at: Long): Result =
    if (cacheableBySharedCache(result)) result
    else
      result.newSession.orElse(changed) match {
        case Some(s) if s.get(Secured.UserName).nonEmpty && SessionLifetime.keep(s) =>
          val cookie = sessionBaker.encodeAsCookie(s).copy(maxAge = Some(SessionLifetime.maxAgeSeconds(s, at, settings)))
          result.copy(newSession = None).withCookies(cookie)
        case Some(s) => result.withSession(s)
        case None    => result
      }

  private def cacheableBySharedCache(result: Result): Boolean = SessionLifetimeFilter.cacheableBySharedCache(result)
}

object SessionLifetimeFilter {

  /** A Cache-Control without no-store, no-cache or private (Play's CSRF filter's rule): a response
    * that sets no cookie of this app's (the session's, the colour set's, [[StyleCookieFilter]]).
    */
  def cacheableBySharedCache(result: Result): Boolean =
    result.header.headers.get(CACHE_CONTROL).exists { value =>
      val directives = value.toLowerCase(Locale.ROOT).split(",").map(_.trim)
      !directives.exists(d => d == "no-store" || d == "no-cache" || d == "private" || d.startsWith("private="))
    }
}
