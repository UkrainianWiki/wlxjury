package services

import db.scalikejdbc.{PasswordUse, PoolTxRunner, User}

/** The sign-in with a password. */
object PasswordSignIn {

  /** The user with the login (an email, else a wiki account) and password, if they match
    * ([[Passwords.check]]). A legacy SHA-1 hash, or a bcrypt hash of a lower cost, is
    * replaced by a new bcrypt hash on success, unless the password was changed meanwhile. A
    * legacy hash never matches after its grace period (P8, [[User.legacyGraceOver]]), nor does any
    * where the account may use no password (`passwords`): refused as a wrong one, checked as one.
    * Throws [[Passwords.Busy]] if no turn to check comes before `deadline`.
    */
  def login(username: String, password: String, passwords: PasswordUse, hasher: Passwords,
      deadline: Long): Option[User] = {
    // the account and its usable hash in one read, before the check (slow by design: outside the read)
    val (user, hash) = PoolTxRunner.read { implicit s =>
      val user = User.byUserName(username, underscoresAsSpaces = true)
      (user, user.flatMap(User.usableHash(_, passwords)))
    }
    hasher.check(hash, password, deadline) match {
      case Passwords.Accepted(rehash) =>
        for (u <- user; stored <- hash) yield rehash.fold(u)(User.upgradeHash(u, stored, _)())
      case Passwords.Rejected => None
    }
  }
}
