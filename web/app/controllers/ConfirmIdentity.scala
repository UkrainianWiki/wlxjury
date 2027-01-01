package controllers

import db.scalikejdbc.User

/** What the own profile shows instead of the current password's field where the account has no password to use
  * (editUser.scala.html): the "Confirm with ..." buttons, or, once confirmed ([[ProviderProof]]), the fields it lets
  * change.
  *
  * @param providers those to confirm with: offered on this host, with an identity of the account
  * @param linkFirst where there is none only because no account is linked that this host offers to sign in with: what
  *                  the page says to do first, a message key ([[ConfirmIdentity.linkFirst]])
  * @param nonce     the page's, as the Link buttons' ([[OAuthController.confirm]])
  */
final case class ConfirmIdentity(providers: Seq[String], linkFirst: Option[String], nonce: String, confirmed: Boolean)

object ConfirmIdentity {

  /** To link an account, or, where the account may not link one ([[OAuthController.linkRefusal]]), why. */
  def linkFirst(user: User, mailOn: Boolean): String =
    OAuthController.linkRefusal(user).fold("profile.confirm.link.first") { case (key, _) =>
      OAuthController.refusalKey(key, mailOn)
    }
}
