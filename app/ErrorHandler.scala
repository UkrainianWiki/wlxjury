import api.ApiFailure
import controllers.Secured
import controllers.{FormFileParser, routes}
import db.scalikejdbc.User
import modules.ResponseSecurityHeaders
import play.api.http.DefaultHttpErrorHandler
import play.api.http.HeaderNames
import play.api.http.Status.{BAD_REQUEST, NOT_FOUND, REQUEST_ENTITY_TOO_LARGE, SERVICE_UNAVAILABLE}
import play.api.i18n._
import play.api.libs.json.Json
import play.api.mvc.Results._
import play.api.mvc._
import play.api.{Configuration, Environment, Logging}

import java.net.URI
import javax.inject.Inject
import scala.concurrent._
import scala.util.Try

/** Errors outside the controllers' own pages: a page with a message from conf/messages,
  * never the error's text (a client error's message or an exception's), and for a server
  * error the reference of its log line. Under `/api/` the same as the API's JSON
  * ([[ApiFailure]]): e.g. a body over the parser's limit, `{"error": "payload_too_large"}`.
  *
  * Every answer has the security headers and the content security policy
  * ([[ResponseSecurityHeaders]]): Play's server calls `onServerError` for an exception that leaves
  * the filters, and `onClientError` for a request it can't parse, outside them.
  */
class ErrorHandler @Inject() (
    environment: Environment,
    configuration: Configuration,
    val langs: Langs,
    val messagesApi: MessagesApi
) extends DefaultHttpErrorHandler(environment, configuration, sourceMapper = None, router = None)
    with I18nSupport
    with Logging {

  private val securityHeaders = new ResponseSecurityHeaders(configuration)

  override def onClientError(
      unparsed: RequestHeader,
      statusCode: Int,
      message: String
  ): Future[Result] = {
    val request = ErrorHandler.withCookieCells(unparsed)
    implicit val impReq: RequestHeader = request
    val line = s"client_error method=${request.method} path=${Secured.logPath(request.path)} status=$statusCode " +
      s"message=${Secured.logValue(message)}"
    if (statusCode == NOT_FOUND) logger.debug(line) else logger.warn(line)
    // the round form's save, and a distributed round's source edit's preview, which takes the same CSV file
    val roundForm = request.path == routes.RoundController.saveRound().path ||
      ErrorHandler.isSourcePreviewPost(request)
    val messageKey = statusCode match {
      case NOT_FOUND   => "error.not.found"
      case BAD_REQUEST => "error.bad.request"
      // the round form's CSV file over its 10 MB (review F42)
      case REQUEST_ENTITY_TOO_LARGE if roundForm && message == FormFileParser.FileTooLarge =>
        ErrorHandler.RoundFileTooLargeKey
      // the round form over its limits (R6a): a long list belongs in a CSV file, not the list box
      case REQUEST_ENTITY_TOO_LARGE if roundForm => ErrorHandler.RoundFormTooLargeKey
      // its CSV file refused while others are read (controllers.FormFileParser.MaxInFlight): try again
      case SERVICE_UNAVAILABLE if roundForm => ErrorHandler.RoundFormBusyKey
      case _                                => "error.client"
    }
    Future.successful(securityHeaders(request,
      if (ApiFailure.isApiRequest(request))
        Status(statusCode)(Json.obj("error" -> ApiFailure.clientErrorBody(statusCode).error))
      else {
        // the round form's own refusals: a link back to the form it came from (review F43), named by its page
        val back = if (roundForm) ErrorHandler.formBack(request) else None
        Status(statusCode)(views.html.errorPage(sessionUser(request), "error.title", messageKey, Seq(statusCode),
          back = back, backKey = back.fold(ErrorHandler.NewRoundBackKey)(ErrorHandler.formBackKey)))
      }
    ))
  }

  override def onServerError(unparsed: RequestHeader, exception: Throwable): Future[Result] = {
    val request = ErrorHandler.withCookieCells(unparsed)
    implicit val impReq: RequestHeader = request
    val reference = Secured.newReference()
    // the line first, from the signed session's ids: the user's lookup needs a connection, which
    // a server error (e.g. an exhausted pool) may make wait
    logger.error(
      s"server_error ref=$reference method=${request.method} path=${Secured.logPath(request.path)} " +
        Secured.accountFields(request, None),
      exception)
    val user = sessionUser(request)
    Future.successful(securityHeaders(request,
      if (ApiFailure.isApiRequest(request))
        InternalServerError(Json.obj("error" -> ApiFailure.serverError(reference).body.error, "reference" -> reference))
      else
        InternalServerError(
          views.html.errorPage(user, "error.title", "error.server", Seq(reference),
            Some(reference),
            Some(Secured.referenceTime()))
        )
    ))
  }

  /** The signed-in user for the page's navigation, if the database can tell. */
  private def sessionUser(request: RequestHeader): Option[User] =
    Try(Secured.sessionUserOf(request))
      .toOption
      .flatten
}

object ErrorHandler {

  /** The round form's body over its limits (R6a, controllers.FormFileParser): say to upload the list as CSV. */
  val RoundFormTooLargeKey = "round.form.too.large"

  /** The round form's CSV file refused while others are read (controllers.FormFileParser): try again. */
  val RoundFormBusyKey = "round.form.busy"

  /** The round form's CSV file over its 10 MB (controllers.FormFileParser.MaxFileBytes, review F42). */
  val RoundFileTooLargeKey = "round.form.file.too.large"

  /** A distributed round's source edit's preview POST (`/admin/rounds/<id>/source/preview`): multipart, as the round
    * form's save, with the same limits (controllers.FormFileParser) and pages.
    */
  def isSourcePreviewPost(request: RequestHeader): Boolean =
    request.method == "POST" && SourcePreviewPath.matches(request.path)

  private val SourcePreviewPath = "/admin/rounds/[0-9]{1,18}/source/preview".r

  /** The round form's pages: a round's File rules, `…/rounds/<id>/rules`, and Add round, `…/rounds/new`. */
  private val RoundFormPath = "/admin/rounds/(?:[0-9]{1,18}/rules|new)".r

  /** The link back to Add round (`…/rounds/new`), the error page's default. */
  val NewRoundBackKey = "error.back.form"

  /** The link back to a round's File rules (`…/rounds/<id>/rules`), its tab's own "Back to File rules". */
  val RulesBackKey = "round.back.form"

  /** The words of the link back to `back` ([[formBack]]'s path): File rules' for a round's, Add round's otherwise. */
  def formBackKey(back: String): String =
    if (back.takeWhile(_ != '?').endsWith("/rules")) RulesBackKey else NewRoundBackKey

  /** The round form a refused save came from, by its `Referer`: only a same-host File rules or Add round page (also for
    * the source preview's POST, posted by File rules' Which files since the source edit page was retired), as a path and
    * query (no host, no other path), for the error page's link back (review F43).
    */
  def formBack(request: RequestHeader): Option[String] = {
    val formPath: String => Boolean = RoundFormPath.matches(_)
    request.headers.get(HeaderNames.REFERER)
      .flatMap(r => Try(new URI(r)).toOption)
      .filter(u => Option(u.getHost).exists(_.equalsIgnoreCase(request.domain)))
      .filter(u => Option(u.getRawPath).exists(formPath))
      .map(u => u.getRawPath + Option(u.getRawQuery).fold("")("?" + _))
  }

  /** `request`, with no cookies, session or flash where Play's server has none to give: a request
    * it can't parse (e.g. a malformed URI) reaches `onClientError` without them, and the page's
    * messages (the language cookie) and navigation would fail on it, leaving the client no answer.
    */
  def withCookieCells(request: RequestHeader): RequestHeader = {
    import play.api.mvc.request.{Cell, RequestAttrKey}
    val withCookies =
      if (request.attrs.contains(RequestAttrKey.Cookies)) request
      else request.addAttr(RequestAttrKey.Cookies, Cell(Cookies(Seq.empty)))
    val withSession =
      if (withCookies.attrs.contains(RequestAttrKey.Session)) withCookies
      else withCookies.addAttr(RequestAttrKey.Session, Cell(Session()))
    if (withSession.attrs.contains(RequestAttrKey.Flash)) withSession
    else withSession.addAttr(RequestAttrKey.Flash, Cell(Flash()))
  }
}
