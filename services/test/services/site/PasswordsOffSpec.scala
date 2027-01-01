package services
package site

import org.specs2.mutable.Specification
import testkit.{ExamplesAtOnce, TestPasswords}

/** [[Passwords.Off]], in place of the hasher where the installation's passwords are switched off. */
class PasswordsOffSpec extends Specification with ExamplesAtOnce {

  override protected def parallelReason: String = "pure: an example that takes turns has an instance of its own"

  private val off = new Passwords.Off(maxInFlight = 1)

  "without passwords" should {

    "every password be refused, the right one too" in {
      val right = Some(TestPasswords.secretHash)
      (off.check(right, TestPasswords.Secret) === Passwords.Rejected) and
        (off.check(None, TestPasswords.Secret) === Passwords.Rejected)
    }

    "a hash be an error, never something to store" in {
      off.hash("a-new-password") must throwAn[IllegalStateException]
    }

    "no more sign-ins be in flight than with passwords" in {
      val off = new Passwords.Off(maxInFlight = 2)
      val first = Seq.fill(3)(off.admit())
      off.leave()
      (first === Seq(true, true, false)) and (off.admit() must beTrue) and (off.admit() must beFalse)
    }
  }
}
