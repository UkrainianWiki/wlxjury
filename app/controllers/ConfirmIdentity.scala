package controllers

/** What the own profile shows instead of the current password's field where the account has no password to use
  * (editUser.scala.html): the "Confirm with ..." buttons, or, once confirmed ([[ProviderProof]]), the fields it lets
  * change.
  *
  * @param providers those to confirm with: offered on this host, with an identity of the account
  * @param linkFirst whether there is none only because no account is linked that this host offers to sign in with: the
  *                  page says to link one first
  * @param nonce     the page's, as the Link buttons' ([[OAuthController.confirm]])
  */
final case class ConfirmIdentity(providers: Seq[String], linkFirst: Boolean, nonce: String, confirmed: Boolean)
