package controllers

import play.api.mvc.RequestHeader

/** Whether a request's client is on this server: the readiness check answers no other, and a server-only API token is
  * taken from no other ([[api.ApiAuth.fromServerItself]], which refuses a forwarded request too).
  */
object LoopbackClient {

  /** Literal loopback addresses only: never resolve a forwarded name. */
  def is(request: RequestHeader): Boolean = {
    val address = request.remoteAddress
    address.startsWith("127.") || address == "::1" || address == "0:0:0:0:0:0:0:1"
  }
}
