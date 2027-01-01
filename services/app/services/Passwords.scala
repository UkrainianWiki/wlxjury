package services

import play.api.data.validation.{Constraint, Invalid, Valid, ValidationError, ValidationResult}

import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicInteger

/** Hashing and checking passwords, as the sign-in and the account pages ask for it: [[PasswordHasher]], or
  * [[Passwords.Off]] where the installation's passwords are switched off. There is one for the application, bound in
  * `modules.AppModule`, since its turns are the limit on how many hashes are computed at once.
  */
trait Passwords {
  import Passwords._

  /** When a sign-in starting now stops waiting for a turn to check its password. */
  def deadline(): Long

  /** The hash of the (trimmed) password, to store. Waits for a turn until `deadline`, then fails with [[Busy]]. */
  def hash(password: String, deadline: Long = this.deadline()): String

  /** Whether `password` matches the stored value. An implementation takes as long to refuse a password whatever the
    * account, so that the time says nothing of it. Waits for a turn until `deadline`, then fails with [[Busy]].
    */
  def check(stored: Option[String], password: String, deadline: Long = this.deadline()): Verdict

  /** Sign-ins and password settings in flight (queued or running) at most. */
  protected def maxInFlight: Int

  private val inFlight = new AtomicInteger

  /** Whether one more may start ([[maxInFlight]]); each admitted one calls [[leave]] when done. */
  final def admit(): Boolean =
    if (inFlight.incrementAndGet() <= maxInFlight) true
    else {
      inFlight.decrementAndGet()
      false
    }

  final def leave(): Unit = inFlight.decrementAndGet(): Unit
}

object Passwords {

  /** A new password's limit in UTF-8 bytes, bcrypt's ([[newPassword]]). */
  val MaxBytes = 72

  /** How a password is compared and stored: without surrounding spaces. */
  def normalize(password: String): String = password.trim

  /** The check of a new password (sign-up, a profile, an admin's edit form): not blank, and
    * at most [[MaxBytes]] UTF-8 bytes after trimming.
    */
  def newPasswordError(password: String): Option[String] = {
    val normalized = normalize(password)
    if (normalized.isEmpty) Some("password.empty")
    else if (normalized.getBytes(UTF_8).length > MaxBytes) Some("password.too.long")
    else None
  }

  /** [[newPasswordError]] as a form constraint. */
  val newPassword: Constraint[String] = Constraint[String]("constraint.password") { password =>
    newPasswordError(password).fold[ValidationResult](Valid)(key =>
      Invalid(ValidationError(key, MaxBytes)))
  }

  /** The result of [[Passwords.check]]. */
  sealed trait Verdict
  case object Rejected extends Verdict

  /** The password matches; `rehash` is the new hash to store in place of the checked one
    * (a legacy hash, or a bcrypt hash of a lower cost than the configured one).
    */
  final case class Accepted(rehash: Option[String]) extends Verdict

  /** No turn to compute a hash before the deadline: too many sign-ins at once. */
  final class Busy extends RuntimeException("too many password checks at once", null, false, false)

  /** The installation's passwords are switched off ([[db.scalikejdbc.PasswordUse.installation]]): every password is
    * refused, at once for every account, and none is hashed. The pages refuse a new password before they ask for its
    * hash, so `hash` is an error. The limit in flight stays (`bcrypt.maxQueued`): a sign-in still reads the database.
    */
  final class Off(protected val maxInFlight: Int) extends Passwords {
    def deadline(): Long = System.nanoTime()
    def hash(password: String, deadline: Long): String =
      throw new IllegalStateException("a password's hash asked for while passwords are switched off")
    def check(stored: Option[String], password: String, deadline: Long): Verdict = Rejected
  }
}
