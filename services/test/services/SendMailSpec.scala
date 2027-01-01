package services

import com.typesafe.config.{ConfigFactory, ConfigResolveOptions}
import db.scalikejdbc.User
import org.specs2.mutable.Specification
import play.api.Configuration
import testkit.ExamplesAtOnce

import java.io.File

/** `wlxjury.auth.mail` ([[SendMail.isOn]]), and the mailer of an installation without mail. */
class SendMailSpec extends Specification with ExamplesAtOnce {

  override protected def parallelReason: String = "pure: each example reads a configuration of its own"

  private def read(hocon: String): Boolean = SendMail.isOn(Configuration(ConfigFactory.parseString(hocon)))

  "the installation's mail switch" should {

    "be on when absent, and read on and off" in {
      (read("") must beTrue) and (read("wlxjury.auth.mail = on") must beTrue) and
        (read("wlxjury.auth.mail = off") must beFalse) and (read("""wlxjury.auth.mail = "off"""") must beFalse)
    }

    "refuse any other value, naming the key" in {
      Seq("OFF", "false", "no", "\"\"").map(value =>
        read(s"wlxjury.auth.mail = $value") must throwAn[IllegalArgumentException](message = "wlxjury\\.auth\\.mail"))
        .reduce(_ and _)
    }

    "be on in the application's own configuration" in {
      SendMail.isOn(Configuration(ConfigFactory.parseFile(new File("conf/application.conf"))
        .withOnlyPath("wlxjury.auth").resolve(ConfigResolveOptions.noSystem))) must beTrue
    }
  }

  "the mailer of an installation without mail" should {
    "say that it is off, and fail where it is asked to send" in {
      val person = User("Person", "person@example.org")
      (SendMail.Off.switchedOff must beTrue) and
        (SendMail.Off.sendMail(person, person, "subject", "text") must throwAn[IllegalStateException])
    }
  }
}
