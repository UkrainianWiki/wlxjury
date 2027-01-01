package api

import play.api.mvc.{EssentialAction, RequestHeader, Result}

/** A group of API routes that are not Tapir's, mounted by [[ApiRouter]]: its handlers take the caller,
  * so they run only after [[ApiAuth.caller]] found one ([[ApiRouter.guarded]]). A handler still
  * judges what the caller may do (a token's scope, a resource's contest).
  */
trait CallerRoutes {

  /** The handler of each request the group serves (its path below `/api`), given the request's caller. */
  def callerRoutes: PartialFunction[RequestHeader, ApiAuth.Caller => EssentialAction]

  /** The answer to such a request without a caller: a 401. */
  def noCaller: Result

  /** The answer when the caller couldn't be resolved (a database error): a server error, logged. */
  def callerUnavailable(e: Throwable): Result
}
