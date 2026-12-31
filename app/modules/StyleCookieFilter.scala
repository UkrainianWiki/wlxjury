package modules

import controllers.PageStyle
import controllers.{Style, StyleCookies}
import org.apache.pekko.stream.Materializer
import play.api.mvc.{EssentialAction, EssentialFilter}

import javax.inject.{Inject, Singleton}
import scala.concurrent.ExecutionContext

/** Writes the `style` cookie (docs/plans/2026-12-10-contest-themes.md, D10): the colour set a
  * signed-in page GET showed ([[PageStyle.Shown]], marked by `Secured`'s page builders), if the
  * request's cookie holds another value or none, so that the signed-out pages (the login page)
  * show the look this browser last showed signed in. A filter, not the builders, because the
  * cookie's `Secure` follows the session's setting ([[StyleCookies]]). A POST, a poll, a fragment,
  * a signed-out page and an invitation are never marked, and never write it; signing out keeps it.
  * A response a shared cache may keep gets no cookie ([[SessionLifetimeFilter.cacheableBySharedCache]]).
  */
@Singleton
class StyleCookieFilter @Inject() (cookies: StyleCookies)(implicit val mat: Materializer, ec: ExecutionContext)
    extends EssentialFilter {

  override def apply(next: EssentialAction): EssentialAction = EssentialAction { request =>
    next(request).map { result =>
      result.attrs.get(PageStyle.Shown)
        .filterNot(_ => SessionLifetimeFilter.cacheableBySharedCache(result))
        .fold(result)(cookies.update(request, result, _))
    }
  }
}
