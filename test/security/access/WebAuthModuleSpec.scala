package security
package access

import controllers.Secured
import org.specs2.mutable.Specification
import testkit.AppClasses

/** What the module `web-auth` (who is signed in and who may do what) may hold: no page, route, filter of Play's or
  * API library, so that the APIs can use it without the pages. It reads requests and sessions, unlike `services`. The
  * module's class files are checked, which name what they use however it was imported.
  */
class WebAuthModuleSpec extends Specification {
  sequential

  /** What the module uses of the web's packages: requests, sessions, cookies and their configuration. */
  private val Allowed = Set("play/api/mvc/", "play/mvc/", "play/api/http/")

  /** Allowed to the request timing's filter alone, for its stop hook. */
  private val Injection = "play/api/inject/"

  private val Files =
    Set("LoopbackClient", "PageStyle", "ProviderProof", "Secured", "SessionLifetime", "ThemeCookies").map(n =>
      s"controllers/$n.scala") ++
      Set("BlockingExecutionContext", "RequestTiming", "SessionLifetimeFilter", "SessionUpgradeWindow",
        "SignInExecutionContext", "VoteExecutionContext").map(n => s"modules/$n.scala")

  private def naming(c: Class[_], packages: Iterable[String]) =
    AppClasses.naming(AppClasses.locationOf(c).get, packages.mkString("|").r)

  private val refused = AppClasses.WebPackages.toSet -- Allowed - Injection

  "the module web-auth" should {

    "use no page, router, filter of Play's, server, HTTP client or API library" in {
      naming(Secured.getClass, refused) must beEmpty
    }

    "use Play's injection in the request timing's filter only" in {
      naming(Secured.getClass, Seq(Injection)).keySet === Set("modules/RequestTimingFilter.class")
    }

    "be refused them: the classes above use them (the scan is not vacuous)" in {
      AppClasses.upperLocations.flatMap(AppClasses.naming(_, refused.mkString("|").r).values.flatten).toSet must contain(
        allOf("play/api/routing/",
          "play/core/", "play/filters/", "play/twirl/", "sttp/tapir/", "sangria/", "com/google/inject/"))
    }

    // a new one is a decision, not a way around a compile error
    "hold only the listed files" in {
      SourceScan.files("web-auth/app", ".scala").map(_.path.stripPrefix("web-auth/app/")).toSet === Files
    }
  }
}
