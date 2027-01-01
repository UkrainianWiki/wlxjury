package views

import play.api.mvc.RequestHeader

/** Where a page's job controls (Retry, Cancel: `snippets/jobStatus`'s `returnTo`) send the browser back afterwards:
  * the page's own URL; for a page rendered by a POST (a refused form), `getUrl`, the URL of the page as a GET shows
  * it, since the POST's path answers no GET (the redirect would end on an error page).
  */
object ReturnTo {
  def here(getUrl: => String)(implicit request: RequestHeader): String =
    if (request.method == "GET") request.uri else getUrl
}
