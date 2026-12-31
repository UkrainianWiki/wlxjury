package services

/** The addresses of the pages that a mailed or shared link of an account opens: paths on this host, to which
  * [[UserService.linkUrl]] adds it. The pages are the application's (`controllers.RouteAccountLinks`).
  */
trait AccountLinks {

  /** The sign-in page. */
  def signIn: String

  /** The page of an invitation or a password link. */
  def invitation(token: String): String

  /** The page that confirms an email. */
  def emailConfirm(token: String): String
}
