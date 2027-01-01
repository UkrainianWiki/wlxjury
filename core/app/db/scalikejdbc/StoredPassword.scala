package db.scalikejdbc

/** What `users.password` can hold beside a bcrypt hash, as the queries read it. How a password is hashed and checked is
  * `services.PasswordHasher`'s.
  */
object StoredPassword {

  private val LegacyHash = "[0-9a-f]{40}".r

  /** Whether `stored` is a legacy hash (the unsalted SHA-1 of the password, as hex). */
  def isLegacy(stored: String): Boolean = LegacyHash.matches(stored)

  /** What replaces a legacy hash after its grace period (P8, V81): neither bcrypt nor SHA-1, so
    * it never matches (`PasswordHasher.check`); the owner sets a new password through a link.
    */
  val RetiredLegacy = "!retired-legacy-sha1"
}
