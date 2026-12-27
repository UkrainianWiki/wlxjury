package testkit

import play.api.Application
import play.api.http.HttpEntity
import play.api.mvc.{AnyContentAsEmpty, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import play.api.test.Helpers._
import testkit.AppRequests.route

import scala.collection.concurrent.TrieMap
import scala.concurrent.Future

/** The pages a [[ReadOnlyFixtureSpec]]'s examples load, each loaded once (testing practices §2.1b): the first GET of an
  * address with a session and headers routes it through the app and keeps its answer whole (its status, headers,
  * session, flash and body); the same GET again, in that example or another, is given that answer. Its examples
  * write nothing (the spec's write check), so a page loaded again would answer the same. Kept in the spec's fixture:
  * a fixture built again starts with none.
  *
  * The key is the address, the session and the headers only, so a request it can't tell apart is refused: a GET
  * with a body's method, a flash or cookies (Play's `withFlash` and `withCookies` set the request's attributes, not
  * its headers), an app other than the first one asked, and a load while the example's Wikimedia is faked
  * (`readAppFaking`: a page could read the fakes, which the key does not hold).
  *
  * The CSRF token is added here, as the specs' own `withCSRFToken` does, and a kept page carries the first load's
  * token in its forms: harmless, since no kept page is posted from (a POST is the spec's own request).
  */
final class PageLoads {

  private val loaded = TrieMap.empty[(String, Map[String, String], Seq[(String, String)]), Result]

  /** The app of the first load: every load is through it. */
  @volatile private var through: Option[Application] = None

  /** The answer to `request`, loaded through `app` the first time it is asked for. */
  def apply(app: Application, request: FakeRequest[AnyContentAsEmpty.type])(implicit
      requests: AppRequests): Future[Result] = {
    require(request.method == GET, s"a page is loaded by a GET, not ${request.method} ${request.uri}")
    require(request.flash.isEmpty && request.cookies.isEmpty,
      s"GET ${request.uri} with a flash or cookies: not part of the key, load it with route")
    require(!SharedWikimedia.fakingHere,
      s"GET ${request.uri} with Wikimedia faked (readAppFaking): not part of the key, load it with route")
    require(through.forall(_ eq app), s"GET ${request.uri} through another app than the first load's")
    through = Some(app)
    val key = (request.uri, request.session.data, request.headers.headers.sortBy(_._1))
    Future.successful(loaded.getOrElseUpdate(key, {
        val answer = route(app, request.withCSRFToken).getOrElse(sys.error(s"no route for GET ${request.uri}"))
        val result = await(answer)
        result.copy(body = HttpEntity.Strict(contentAsBytes(answer)(defaultAwaitTimeout, app.materializer),
          result.body.contentType))
      }))
  }
}
