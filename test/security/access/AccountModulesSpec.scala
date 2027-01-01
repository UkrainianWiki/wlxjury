package security
package access

import modules.AppModule
import org.specs2.mutable.Specification
import services.{PasswordHasher, SMTPOrWikiMail}
import testkit.AppClasses

import java.nio.file.Path

/** What only the modules `accounts-password` and `accounts-email` may use, and who may use them: an installation
  * without passwords, mail or Google is one whose wiring, in the root, doesn't bind them, so nothing else may name
  * their classes. The class files are checked, which name what they use however it was imported.
  */
class AccountModulesSpec extends Specification {
  sequential

  private val Bcrypt = "at/favre/"

  /** play-mailer, what it sends with, and the sender of jakarta.mail, which `core` has for parsing addresses. */
  private val Mailers = Seq("play/api/libs/mailer/", "org/apache/commons/mail/", "javax/mail/Transport")

  private val Passwords = Set("services/PasswordHasher")
  private val Email = Set("services/SMTPOrWikiMail", "services/SendMailSMTP", "services/oauth/GoogleProvider",
    "services/oauth/GoogleIdTokens")

  private def location(c: Class[_]): Path = AppClasses.locationOf(c).get

  private val password = location(classOf[PasswordHasher])
  private val email = location(classOf[SMTPOrWikiMail])
  private val root = location(classOf[AppModule])

  /** The application's folders of classes, of all modules, where one names any of `names`. */
  private def foldersNaming(names: Iterable[String]): Seq[Path] =
    AppClasses.locations.filter(AppClasses.naming(_, names.mkString("|").r).nonEmpty)

  /** The files of the root that name any of `names`. */
  private def rootNaming(names: Iterable[String]): Set[String] =
    AppClasses.naming(root, names.mkString("|").r).keySet.map(_.takeWhile(c => c != '$' && c != '.'))

  "bcrypt" should {
    "be used by accounts-password alone" in { foldersNaming(Seq(Bcrypt)) === Seq(password) }
  }

  "what sends mail" should {
    "be used by accounts-email alone" in { foldersNaming(Mailers) === Seq(email) }
  }

  "the modules" should {

    "be two, each with the sources it is for and no other" in {
      def sources(module: String) =
        SourceScan.files(s"$module/app", ".scala").map(_.path.stripPrefix(s"$module/app/")).toSet
      (password !== email) and
        (sources("accounts-password") === Set("services/PasswordHasher.scala")) and
        (sources("accounts-email") === Set("services/SendMailSMTP.scala", "services/oauth/GoogleProvider.scala",
          "services/oauth/GoogleIdTokens.scala"))
    }

    "be known to the root alone, and there to its bindings alone" in {
      (foldersNaming(Passwords).toSet === Set(password, root)) and (foldersNaming(Email).toSet === Set(email, root)) and
        (rootNaming(Passwords ++ Email) === Set("modules/AppModule"))
    }

    "use no request, page, route or wiring" in {
      Seq(password, email).flatMap(AppClasses.naming(_, AppClasses.WebPackages.mkString("|").r)) must beEmpty
    }
  }
}
