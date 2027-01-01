package db.scalikejdbc
package user

import com.typesafe.config.{ConfigFactory, ConfigResolveOptions}
import org.specs2.mutable.Specification
import play.api.Configuration
import testkit.ExamplesAtOnce

import java.io.File

/** `wlxjury.auth.passwords` ([[PasswordUse.from]]): on when absent; a value other than on and off, a misspelt key
  * beside it, or off with nobody able to sign in another way fails the start.
  */
class PasswordUseConfigSpec extends Specification with ExamplesAtOnce {

  override protected def parallelReason: String = "pure: each example reads a configuration of its own"

  private def read(hocon: String, provider: Boolean = true): PasswordUse =
    PasswordUse.from(Configuration(ConfigFactory.parseString(hocon)), provider)

  "the installation's password switch" should {

    "be on when absent, and read on and off" in {
      (read("") === PasswordUse.On) and (read("", provider = false) === PasswordUse.On) and
        (read("wlxjury.auth.passwords = on") === PasswordUse.On) and
        (read("wlxjury.auth.passwords = off") === PasswordUse.Off) and
        (read("""wlxjury.auth.passwords = "off"""") === PasswordUse.Off)
    }

    "refuse any other value, naming the key" in {
      Seq("ON", "true", "no", "\"\"").map(value =>
        read(s"wlxjury.auth.passwords = $value") must throwAn[IllegalArgumentException](message =
          "wlxjury\\.auth\\.passwords"))
        .reduce(_ and _)
    }

    "take the mail's switch beside it" in {
      read("wlxjury.auth { passwords = off, mail = off }") === PasswordUse.Off
    }

    "refuse another key under wlxjury.auth, naming it" in {
      (read("wlxjury.auth.password = off") must throwAn[IllegalArgumentException](message = "auth: password ")) and
        (read("wlxjury.auth.mails = off") must throwAn[IllegalArgumentException](message = "auth: mails ")) and
        (read("wlxjury.auth { passwords = on, extra = null }") must throwAn[IllegalArgumentException](message =
          "auth: extra "))
    }

    "refuse off without a provider, and take on" in {
      (read("wlxjury.auth.passwords = off", provider = false) must throwAn[IllegalArgumentException](message =
        "wlxjury\\.auth\\.passwords")) and
        (read("wlxjury.auth.passwords = on", provider = false) === PasswordUse.On)
    }

    "be on in the application's own configuration" in {
      PasswordUse.from(
        Configuration(ConfigFactory.parseFile(new File("conf/application.conf")).withOnlyPath("wlxjury.auth")
          .resolve(ConfigResolveOptions.noSystem)),
        providerConfigured = false) === PasswordUse.On
    }
  }
}
