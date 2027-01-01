package security
package access

import api.ApiAuth
import controllers.SecuredController
import graphql.GraphQLSchema
import org.specs2.mutable.Specification
import testkit.AppClasses

import java.nio.file.{Files, Path}
import java.util.regex.Pattern
import scala.jdk.CollectionConverters._

/** What the module `web` (the pages, their controllers and routes) may use, and what the root keeps: the pages know
  * nothing of the APIs, as these nothing of the pages ([[ApiModulesSpec]]), and the root holds how the application is
  * put together. The module's class files are checked, which name what they use however it was imported.
  */
class WebModuleSpec extends Specification {
  sequential

  private val ApiLibraries = Set("sttp/tapir/", "sangria/")

  /** The application's wiring: its modules, filters and startup tasks, the error handlers and the APIs' mount. */
  private val RootFiles = Set("ErrorHandler.scala", "CsrfErrorHandler.scala", "api/ApiRouter.scala") ++
    Set("AllowedHostsModule", "AppModule", "AppSecurityHeadersFilter", "CommonsLoginStartupCheck", "CsrfModule",
      "CspReportOnlyFilter", "DatabaseMigrations", "JobSchedulerProvider", "LegacyPasswordRetirementTask",
      "LogSdtErrLoader", "PasswordUseStartupReport", "RoundCountsTask", "StyleCookieFilter").map(n =>
      s"modules/$n.scala")

  private def location(c: Class[_]): Path = AppClasses.locationOf(c).get

  // the longest first: api/ApiAuth would otherwise be found as api/Api
  private def naming(c: Class[_], names: Set[String]) =
    AppClasses.naming(location(c), names.toSeq.sortBy(-_.length).mkString("|").r)

  /** The top classes of a module, by internal name (`api/ApiAuth`). */
  private def classesOf(c: Class[_]): Set[String] = {
    val dir = location(c)
    val walk = Files.walk(dir)
    try
      walk.iterator.asScala.map(f => dir.relativize(f).toString.replace('\\', '/'))
        .filter(_.endsWith(".class")).map(_.stripSuffix(".class").takeWhile(_ != '$')).toSet
    finally walk.close()
  }

  // not Play's own packages, play/api/…
  private def asNames(classes: Set[String]) = classes.map(c => s"(?<!play/)${Pattern.quote(c)}")

  private lazy val apis = classesOf(ApiAuth.getClass) ++ classesOf(GraphQLSchema.getClass)

  "the module web" should {

    "use no API library, and nothing of the modules api and graphql" in {
      naming(classOf[SecuredController], ApiLibraries ++ asNames(apis)) must beEmpty
    }

    "be read by the scan: it names Twirl and requests, and the modules api and graphql what it is refused" in {
      (naming(classOf[SecuredController], Set("play/twirl/", "play/api/mvc/")).values.flatten.toSet must contain(
        exactly("play/twirl/", "play/api/mvc/"))) and
        (apis must contain(allOf("api/Api", "api/ApiAuth", "graphql/GraphQLSchema"))) and
        (naming(GraphQLSchema.getClass, asNames(apis)).values.flatten.toSet must contain(
          allOf("api/ApiAuth", "graphql/GraphQLSchema")))
    }
  }

  "the root" should {

    // a file that a merge of an older branch leaves in app/controllers or app/views would compile in the root, and a
    // new one is a decision
    "hold only the application's wiring" in {
      SourceScan.rootFiles.toSet === RootFiles
    }
  }
}
