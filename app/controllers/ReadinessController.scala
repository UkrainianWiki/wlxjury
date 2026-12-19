package controllers

import db.scalikejdbc.VoteMoveIndexes
import modules.BlockingExecutionContext
import play.api.Logger
import play.api.libs.json.{JsObject, JsString, Json}
import play.api.mvc.{AbstractController, Action, AnyContent, ControllerComponents, RequestHeader}
import services.ReadinessCheck
import services.imports.CommonsLogin

import javax.inject.Inject
import scala.concurrent.Future
import scala.util.control.NonFatal

class ReadinessController @Inject() (
    cc: ControllerComponents,
    check: ReadinessCheck,
    commons: CommonsLogin,
    ec: BlockingExecutionContext
) extends AbstractController(cc) {
  private val identity = {
    val stream = getClass.getClassLoader.getResourceAsStream("wlxjury-build.json")
    require(stream != null, "Missing packaged release identity")
    try Json.parse(stream).as[JsObject]
    finally stream.close()
  }

  def ready: Action[AnyContent] = Action.async { request =>
    // Only the deployment tool on the server asks. Requests through Apache carry the
    // client in X-Forwarded-For, which Play resolves for its trusted local proxy, so
    // they get no build details and cost no DB query.
    if (!ReadinessController.isLocal(request)) Future.successful(NotFound)
    else Future {
      // No JDBC URLs, credentials, or exception messages in this response.
      try {
        val expected = (identity \ "schemaVersion").as[String]
        val isolation = check.isolation()
        val isolated = isolation == ReadinessCheck.RequiredIsolation
        if (!isolated)
          ReadinessController.logger.error(
            s"readiness: the database pool runs at $isolation, not ${ReadinessCheck.RequiredIsolation}: " +
              "set db.default.hikaricp.transactionIsolation = TRANSACTION_READ_COMMITTED")
        // "commons": the Commons login's last state, for the post-deploy check; it never makes
        // the app unready (imports work anonymously) and names no account
        // on the build's schema: the indexes the vote moves name in their statements (a schema without one fails
        // every move); the refusal names them in the log, never in the answer
        val missing =
          if (isolated && check.schemaVersion().contains(expected)) Some(check.missingMoveIndexes()) else None
        missing.filter(_.nonEmpty).foreach(m =>
          ReadinessController.logger.error(s"readiness: ${VoteMoveIndexes.missingText(m)}"))
        if (missing.exists(_.isEmpty))
          Ok(identity + ("commons" -> JsString(commons.state))).withHeaders(CACHE_CONTROL -> "no-store")
        else ServiceUnavailable(Json.obj("status" -> "unavailable")).withHeaders(CACHE_CONTROL -> "no-store")
      } catch {
        case NonFatal(_) =>
          ServiceUnavailable(Json.obj("status" -> "unavailable")).withHeaders(CACHE_CONTROL -> "no-store")
      }
    }(ec)
  }
}

object ReadinessController {
  private val logger = Logger("readiness")

  /** Literal loopback addresses only: never resolve a forwarded name. */
  def isLocal(request: RequestHeader): Boolean = {
    val address = request.remoteAddress
    address.startsWith("127.") || address == "::1" || address == "0:0:0:0:0:0:0:1"
  }
}
