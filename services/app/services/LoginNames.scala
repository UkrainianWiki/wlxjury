package services

import db.scalikejdbc.User
import scalikejdbc.DBSession

/** The names an account signs in with and its session keeps. */
object LoginNames {

  /** The session's user name as users are looked up by: trimmed (ASCII) and lowercased. Not
    * [[ua.org.wikimedia.wlx.jury.LoginText]]: a session from before S3 is still resolved by its name,
    * which must name the same account as before; a sign-in stores a clean name.
    */
  def normalize(userName: String): String = userName.trim.toLowerCase

  /** The session's login name: one that names this account alone ([[User.byUserName]], as
    * `controllers.Secured.sessionUser` reads it), its email first, else its wiki account; None if neither
    * does (a wiki account two accounts have).
    */
  def of(user: User)(implicit session: DBSession): Option[String] =
    (Option(user.emailLo).filter(_.nonEmpty).toSeq ++ user.wikiAccount.map(_.trim).filter(_.nonEmpty))
      .find(name => User.byUserName(normalize(name)).exists(_.id == user.id))
}
