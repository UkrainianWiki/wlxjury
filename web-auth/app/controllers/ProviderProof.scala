package controllers

import db.scalikejdbc.User
import play.api.mvc.{Result, Session}

/** A sign-in at a provider, a short time ago, by an identity of the session's own account. It stands in for the current
  * password where the account has none to use (its own profile's new email address or first password:
  * [[UserController.saveUser]]). A sign-in with Google or Wikimedia gives it, and so does the profile's
  * "Confirm with ..." ([[OAuthController.confirm]]); a password's doesn't, nor does linking an identity, which the
  * session alone may do.
  *
  * It is in the signed session, beside the account it is for: a sign-in replaces the whole session, and signing out or
  * expiry removes it ([[SessionLifetime.SignInKeys]]). It carries the account's session version, so every credential
  * change ends it, an unlinking included, also in the session that goes on with the new version.
  */
object ProviderProof {

  /** `<epoch seconds>:<auth_version>` */
  val SessionKey = "provider_proof"

  val ValidSeconds = 600L

  /** The message the callback of a confirmation goes back to the profile with. */
  val Confirmed = "profile.confirmed"

  def stamp(authVersion: Int): (String, String) = SessionKey -> s"${SessionLifetime.nowSeconds()}:$authVersion"

  /** Whether `session`, which acts as `user` (read with it), has a proof: at most [[ValidSeconds]] old, and of the
    * account's present version.
    */
  def valid(session: Session, user: User, now: Long = SessionLifetime.nowSeconds()): Boolean =
    session.get(SessionKey).map(_.split(":", -1)).exists {
      case Array(at, version) =>
        version.toIntOption.contains(user.authVersion) &&
          at.toLongOption.exists(t => t <= now && now - t <= ValidSeconds)
      case _ => false
    }

  /** `result`, the answer to a sign-in of `user` at a provider, with the proof in the session it starts. One that starts
    * none (an account being joined signs in no more) stays as it is: the browser's session may be another account's.
    */
  def ofSignIn(result: Result, user: User): Result =
    result.newSession.fold(result)(session => result.withSession(session + stamp(user.authVersion)))
}
