package security
package data

import org.specs2.mutable.Specification

import java.nio.file.{Files, Paths}
import scala.util.matching.Regex

/** What the module `services` (the business rules, jobs and imports) may hold: no request, page, route or wiring, and
  * of the application's upper packages only the values that its rules use or make. Play's library brings `play.api.mvc`
  * onto the module's classpath, so the build alone doesn't keep requests out.
  */
class ServicesModuleSpec extends Specification {
  sequential

  private lazy val services = SourceScan.files("services/app", ".scala")

  /** Packages `services` doesn't name, in an import or in full. */
  private val Web: Regex =
    ("""\bplay\.api\.(?:mvc|routing|http|libs\.ws|cache|inject)\b""" +
      """|\bplay\.api\.(?:libs\.)?\{[^}]*\b(?:mvc|routing|http|ws|cache|inject)\b""" +
      """|\bplay\.(?:mvc|filters|twirl)\b|\bviews\.html\b|\bviews\.\{[^}]*\bhtml\b""" +
      """|\bcontrollers\.(?:routes|Secured)\b|\bcontrollers\.\{[^}]*\b(?:routes|Secured)\b""" +
      """|\bsttp\.tapir\b|\bsangria\.|\bcom\.google\.inject\b""" +
      """|(?m:^)\s*import\s+(?:_root_\.)?(?:modules|api)\.""").r

  /** The files of the upper packages: a new one is a decision, not a way around a compile error. */
  private val Values =
    Set("Global", "JurorCounts", "ListOrder", "RateDistribution", "RoundStat", "VoteFilter")
      .map(n => s"controllers/$n.scala") ++ Set("graphql/ImageCursor.scala") ++
      Set("JobTitleText", "RoundLabel").map(n => s"views/$n.scala")

  private def planted(text: String) = Seq(SourceScan.Source("services/app/services/T.scala", text))

  "the module services" should {

    "name no request, page, route, wiring or API library" in {
      SourceScan.hits(services, Web) must beEmpty
    }

    "be refused each of them (the scan is not vacuous)" in {
      forall(Seq("import play.api.mvc.RequestHeader", "import play.api.{mvc, Logger}",
        "import play.api.{\n  Logger,\n  mvc => m\n}", "import play.api.libs.ws.WSClient",
        "import play.api.inject.ApplicationLifecycle", "import play.filters.hosts.AllowedHostsConfig",
        "import play.twirl.api.Html", "import views.html.main", "import views.{RoundLabel, html}",
        "import controllers.routes", "import controllers.{ListOrder, routes}", "import controllers.Secured",
        "import modules.AppModule", "  import _root_.api.Api", "import sttp.tapir.Endpoint",
        "import sangria.schema.Schema",
        "import com.google.inject.AbstractModule"))(
        t => SourceScan.hits(planted(t), Web) must not(beEmpty)) and
        forall(Seq("import play.api.libs.json.Json", "import play.api.libs.mailer.MailerClient",
          "import play.api.{Configuration, Logger}", "import views.RoundLabel", "import controllers.Style",
          "import javax.inject.Inject"))(
          t => SourceScan.hits(planted(t), Web) must beEmpty)
    }

    "hold the services, the distribution's filters and only the listed values of the upper packages" in {
      val files = services.map(_.path.stripPrefix("services/app/"))
      val (own, upper) = files.partition(f => f.startsWith("services/") || f.startsWith("ua/org/wikimedia/wlx/jury/cmd/"))
      (own must not(beEmpty)) and (upper.toSet === Values)
    }

    // a file that a merge of an older branch leaves there would compile in the root, past the rules above
    "leave no app/services in the root" in {
      Files.exists(Paths.get("app/services")) must beFalse
    }
  }
}
