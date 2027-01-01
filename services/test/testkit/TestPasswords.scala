package testkit

import at.favre.lib.crypto.bcrypt.BCrypt
import com.typesafe.config.ConfigFactory

import java.nio.charset.StandardCharsets.{US_ASCII, UTF_8}
import scala.collection.concurrent.TrieMap

/** The password hashes of fixture accounts, each made once per JVM.
  *
  * A fixture that creates an account only needs some valid hash of the password its spec signs in
  * with. Hashing it afresh for each account cost the suite about 30 s of CPU in one fork: 14,922
  * accounts at bcrypt cost 4 (plan 2026-11-30-test-framework-evaluation.md §12, "Where the run's
  * time goes"). These are made as the app's hasher makes them (`services.PasswordHasher`, in the
  * module `accounts-password`, which this one doesn't see), at the tests' configured cost, so a sign-in with the
  * password is accepted as it was, without a rehash (shown by `services.site.PasswordHasherSpec`).
  *
  * Not for a spec of hashing itself (a new salt per hash, a cost, a legacy hash's upgrade, a
  * changed password's hash): those call the app's hasher.
  */
object TestPasswords {

  /** The password fixture accounts sign in with. */
  val Secret = "secret"

  private val hashes = TrieMap.empty[String, String]

  /** A hash of `password`, made at its first use in the JVM: the same
    * hash, and salt, for every account given that password.
    */
  def hash(password: String): String = hashes.getOrElseUpdate(password, bcrypt(password))

  private lazy val cost = ConfigFactory.load().getInt("bcrypt.cost")

  private def bcrypt(password: String): String =
    new String(BCrypt.`with`(BCrypt.Version.VERSION_2B).hash(cost, password.trim.getBytes(UTF_8)), US_ASCII)

  /** The hash of [[Secret]]. */
  def secretHash: String = hash(Secret)
}
