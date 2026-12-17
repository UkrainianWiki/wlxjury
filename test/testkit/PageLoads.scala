package testkit

import play.api.Application
import play.api.http.HttpEntity
import play.api.mvc.{AnyContentAsEmpty, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import play.api.test.Helpers._

import scala.collection.concurrent.TrieMap
import scala.concurrent.Future

/** The pages a [[ReadOnlyFixtureSpec]]'s examples load, each loaded once (testing practices §2.1b): the first GET of an
  * address with a session and headers routes it through the app and keeps its answer whole (its status, headers,
  * session, flash and body); the same GET again, in that example or another, is given that answer. Its examples
  * write nothing (the spec's write check), so a page loaded again would answer the same. Kept in the spec's fixture:
  * a fixture built again starts with none.
  *
  * A GET only, without a body; its CSRF token added here, as the specs' own `withCSRFToken` does (a token is not
  * part of what a page answers: the test configuration's filter is off).
  */
final class PageLoads {

  private val loaded = TrieMap.empty[(String, Map[String, String], Seq[(String, String)]), Result]

  /** The answer to `request`, loaded through `app` the first time it is asked for. */
  def apply(app: Application, request: FakeRequest[AnyContentAsEmpty.type]): Future[Result] = {
    require(request.method == GET, s"a page is loaded by a GET, not ${request.method} ${request.uri}")
    val key = (request.uri, request.session.data, request.headers.headers.sortBy(_._1))
    Future.successful(loaded.getOrElseUpdate(key, {
        val answer = route(app, request.withCSRFToken).getOrElse(sys.error(s"no route for GET ${request.uri}"))
        val result = await(answer)
        result.copy(body = HttpEntity.Strict(contentAsBytes(answer)(defaultAwaitTimeout, app.materializer),
          result.body.contentType))
      }))
  }
}
