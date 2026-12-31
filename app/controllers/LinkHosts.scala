package controllers

import play.api.mvc.RequestHeader
import services.LinkHost

/** The host a request came to, for the links made while serving it; `UserService.linkUrl` decides whether a link
  * may point there.
  */
object LinkHosts {
  def of(request: RequestHeader): LinkHost = LinkHost(Some(request.host))
}
