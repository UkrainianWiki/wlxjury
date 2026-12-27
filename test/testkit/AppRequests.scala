package testkit

import play.api.Application
import play.api.http.Writeable
import play.api.mvc.{Request, RequestHeader, Result}

import scala.concurrent.Future

/** The spec's own `route`, for a helper object that sends a request on its behalf (testing practices §2.4a): Play's
  * `route` goes through the spec's `call`, so a [[ScopedAppDbSpec]]'s refusal of a request sent while the example's
  * thread holds a connection ([[AppCallCheck]]) covers a helper's request as it covers the spec's. [[AppDbSpecBase]]
  * gives it as an implicit; a helper's method that sends takes it (`(implicit requests: AppRequests)`) and sends
  * with [[AppRequests.route]], never with Play's `Helpers.route` or `Helpers.call`, which no spec's check sees (the
  * wart `warts.NoHelpersRequest` refuses them in the tests). It takes the spec itself, not any of Play's
  * `RouteInvokers`, so that no `AppRequests` sends through Play's `Helpers`.
  */
final class AppRequests private[testkit] (spec: AppDbSpecBase) {

  /** `request` through the spec's `route`. */
  def route[T](app: Application, request: Request[T])(implicit w: Writeable[T]): Option[Future[Result]] =
    spec.route(app, request)

  /** `rh` with `body` through the spec's `route`. */
  def route[T](app: Application, rh: RequestHeader, body: T)(implicit w: Writeable[T]): Option[Future[Result]] =
    spec.route(app, rh, body)
}

object AppRequests {

  /** `request` through the spec's `route` ([[AppRequests]]): a helper imports it in place of Play's `Helpers.route`. */
  def route[T](app: Application, request: Request[T])(implicit w: Writeable[T],
      requests: AppRequests): Option[Future[Result]] =
    requests.route(app, request)

  /** `rh` with `body` through the spec's `route` ([[AppRequests]]). */
  def route[T](app: Application, rh: RequestHeader, body: T)(implicit w: Writeable[T],
      requests: AppRequests): Option[Future[Result]] =
    requests.route(app, rh, body)
}
