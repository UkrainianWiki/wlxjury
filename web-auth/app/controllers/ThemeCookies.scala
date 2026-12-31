package controllers

import play.api.http.SessionConfiguration
import play.api.mvc.{Cookie, RequestHeader, Result}

import javax.inject.Inject
import scala.concurrent.duration._

/** Sets the [[Theme.CookieName]] cookie: `SameSite=Lax`, `Secure` when the session cookie is
  * (`play.http.session.secure`), path `/`, kept for a year (renewed whenever it is set).
  */
class ThemeCookies @Inject() (session: SessionConfiguration) {

  def cookie(theme: Theme): Cookie =
    Cookie(
      Theme.CookieName,
      theme.value,
      maxAge = Some(ThemeCookies.MaxAge.toSeconds.toInt),
      path = "/",
      secure = session.secure,
      httpOnly = false,
      sameSite = Some(Cookie.SameSite.Lax)
    )

  def set(result: Result, theme: Theme): Result = result.withCookies(cookie(theme))

  /** Whether the session cookie, and so this app's other cookies, are `Secure`. */
  def secure: Boolean = session.secure

  /** The result with the cookie of the user's stored mode, if they ever chose one. */
  def setStored(result: Result, stored: Option[String]): Result =
    stored.flatMap(Theme.find).fold(result)(set(result, _))
}

object ThemeCookies {

  /** The request's colour mode, from its cookie. */
  def of(request: RequestHeader): Theme =
    Theme.parse(request.cookies.get(Theme.CookieName).map(_.value))

  val MaxAge: FiniteDuration = 365.days

  /** For controllers built in tests without the injector: the default session config. */
  def default: ThemeCookies = new ThemeCookies(SessionConfiguration())
}
