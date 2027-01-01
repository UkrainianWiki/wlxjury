package testkit

import db.scalikejdbc.{PasswordUse, User}
import services.{PasswordHasher, PasswordSignIn, Passwords}

/** [[PasswordSignIn.login]] with the JVM's hasher, for a spec that asks whose password signs in now. */
object PasswordSignIns {

  /** What the application binds for `passwords` (`modules.AppModule`): the JVM's hasher, or none. */
  def hasherFor(passwords: PasswordUse): Passwords =
    if (passwords.installation) PasswordHasher.default
    else new Passwords.Off(PasswordHasher.default.settings.maxQueued)

  def login(username: String, password: String, passwords: PasswordUse = PasswordUse.On): Option[User] = {
    val hasher = hasherFor(passwords)
    PasswordSignIn.login(username, password, passwords, hasher, hasher.deadline())
  }
}
