package controllers

import db.scalikejdbc.UserIdentity

/** The own profile's linked Google and Wikimedia accounts (linkedAccounts.scala.html,
  * [[OAuthController]]): the user's identities, each with Unlink, and the providers this host
  * offers to link another with, each link carrying `linkNonce` (M3: the link start accepts only
  * this page's). Shown only if there is either.
  *
  * @param root           whether the account is root, whose last way to sign in stays ([[LinkedAccountsCard.lastKey]])
  * @param usablePassword whether the account has a password it may use ([[db.scalikejdbc.User.usableHash]])
  */
final case class LinkedAccountsCard(identities: Seq[UserIdentity], providers: Seq[String], linkNonce: String,
    usablePassword: Boolean, root: Boolean) {

  def nonEmpty: Boolean = identities.nonEmpty || providers.nonEmpty

  /** The providers to show, in the sign-in page's order, then any linked one no longer offered. */
  def rows: Seq[String] = (providers ++ identities.map(_.provider)).distinct

  /** Whether the card warns at the identity's Unlink ([[LinkedAccountsCard.lastWayIn]]). */
  def last(identity: UserIdentity): Boolean =
    LinkedAccountsCard.lastWayIn(identity, identities, providers, usablePassword)

  /** Whether the card offers to unlink the identity: not root's last one. */
  def mayUnlink(identity: UserIdentity): Boolean = !(root && last(identity))

  /** What the card says at the account's last way to sign in, a message key. */
  def lastKey: String = LinkedAccountsCard.lastKey(root)
}

object LinkedAccountsCard {

  /** What is said of the account's last way to sign in, a message key: `root`'s can't be unlinked at all, since root is
    * never invited and gets no password link while passwords are off, so that nothing would let them back in.
    */
  def lastKey(root: Boolean): String = if (root) "oauth.unlink.last.root" else "oauth.unlink.last"

  /** Whether unlinking `identity`, one of the account's linked `identities`, leaves it no way to sign in: no other one of
    * a provider this host offers (`offered`), and no password it may use. The card's warning and the unlinking's own
    * check ([[OAuthController.unlink]]).
    */
  def lastWayIn(identity: UserIdentity, identities: Seq[UserIdentity], offered: Seq[String],
      usablePassword: Boolean): Boolean =
    !usablePassword && !identities.exists(other =>
      offered.contains(other.provider) &&
        (other.provider != identity.provider || other.subject != identity.subject))
}
