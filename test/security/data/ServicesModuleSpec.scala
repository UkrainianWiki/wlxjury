package security
package data

import org.specs2.mutable.Specification
import services.UserService
import testkit.AppClasses

import java.nio.file.Path

/** What the module `services` (the business rules, jobs and imports) may hold: no request, page, route or wiring, and
  * of the application's upper packages only the values that its rules use or make. Play's library brings `play.api.mvc`
  * onto the module's classpath, so the build alone doesn't keep requests out: the module's
  * class files are checked, which name what they use however it was imported.
  */
class ServicesModuleSpec extends Specification {
  sequential

  private lazy val services = SourceScan.files("services/app", ".scala")

  /** The files of the upper packages: a new one is a decision, not a way around a compile error. */
  private val Values =
    Set("Global", "JurorCounts", "ListOrder", "RateDistribution", "RoundQuery", "RoundStat", "VoteFilter")
      .map(n => s"controllers/$n.scala") ++ Set("graphql/ImageCursor.scala") ++
      Set("JobTitleText", "RoundLabel").map(n => s"views/$n.scala")

  private def namingWeb(classes: Path) = AppClasses.naming(classes, AppClasses.WebPackages.mkString("|").r)

  "the module services" should {

    "use no request, page, route, wiring or API library" in {
      namingWeb(AppClasses.locationOf(classOf[UserService]).get) must beEmpty
    }

    "be refused them: the classes above use them (the scan is not vacuous)" in {
      val upper = AppClasses.upperLocations.map(namingWeb).reduce(_ ++ _)
      (upper.get("controllers/SecuredController.class") must beSome[Set[String]].which(_.contains("play/api/mvc/"))) and
        (upper.values.flatten.toSet must contain(allOf("play/api/routing/", "play/api/http/", "play/api/inject/",
          "play/core/", "play/filters/", "play/twirl/", "sttp/tapir/", "sangria/", "com/google/inject/")))
    }

    "hold the services, the distribution's filters and only the listed values of the upper packages" in {
      val files = services.map(_.path.stripPrefix("services/app/"))
      val (own, upper) = files.partition(f => f.startsWith("services/") || f.startsWith("ua/org/wikimedia/wlx/jury/cmd/"))
      (own must not(beEmpty)) and (upper.toSet === Values)
    }

    // a file that a merge of an older branch leaves there would compile in the root, past the rules above
    "leave no services or domain in the root" in {
      (SourceScan.rootsHaving("app/services") must contain(exactly("core/app", "services/app", "accounts-password/app",
        "accounts-email/app"))) and
        (SourceScan.rootsHaving("app/ua") must contain(exactly("core/app", "services/app")))
    }
  }
}
