package controllers

import modules.BlockingExecutionContext
import org.intracer.wmua.ScreenProfile
import play.api.libs.json.Json
import play.api.mvc.{ControllerComponents, EssentialAction}
import services.ScreenProfiles

import javax.inject.Inject

/** A juror's gallery reports the account's coarse screen profile ([[ScreenProfile]], the own-gallery plan §3.5) by
  * script (`screen-profile.js`), when it differs from the stored one.
  */
class ScreenProfileController @Inject() (cc: ControllerComponents, blocking: BlockingExecutionContext,
    profiles: ScreenProfiles)
    extends Secured(cc) {

  /** Stores the signed-in account's profile, its own row only (no account is named in the request), from the form
    * fields `density` (1, 2 or 3) and `width` (phone, laptop or large): 204. Any signed-in user, root or without a
    * contest too; the session's contest stays as it is. Anything else stores nothing: a JSON 400. The CSRF token comes
    * in the `Csrf-Token` header, as from every script.
    */
  def report(): EssentialAction = withAuthJsonOn(blocking)(_ => true) { user => request =>
    val form = request.body.asFormUrlEncoded.getOrElse(Map.empty)
    def field(name: String) = form.get(name).flatMap(_.headOption).getOrElse("")
    ScreenProfile.parse(field("density"), field("width")).fold(
      Secured.jsonError(BAD_REQUEST, "invalid_screen_profile", Some(user))(request)) {
      profile =>
        profiles.report(user.getId, profile)
        NoContent
    }
  }
}
