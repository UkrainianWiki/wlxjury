package security
package access

import api.ApiAuth
import controllers.SecuredController
import graphql.GraphQLSchema
import modules.AppModule
import org.specs2.mutable.Specification
import testkit.AppClasses

/** What the modules `api` (the REST endpoints and who calls them) and `graphql` (the schema and its queries) may hold:
  * no page and no wiring, so that a front end of its own can use them without the pages, and each one's API library in
  * its module only. The modules' class files are checked, which name what they use however it was imported.
  */
class ApiModulesSpec extends Specification {
  sequential

  /** The compiled pages, beside Twirl's own classes. */
  private val Pages = "views/html/"

  private val Tapir = "sttp/tapir/"
  private val Sangria = "sangria/"

  /** What each module uses of the web's packages; everything else of them is refused. */
  private val Allowed: Map[Class[_], Set[String]] = Map(
    ApiAuth.getClass -> Set("play/api/mvc/", "play/api/http/", Tapir),
    GraphQLSchema.getClass -> Set("play/api/mvc/", "play/api/http/", "play/api/routing/", Sangria)
  )

  private def refused(module: Class[_]) = AppClasses.WebPackages.toSet + Pages -- Allowed(module)

  private def naming(c: Class[_], packages: Set[String]) =
    AppClasses.naming(AppClasses.locationOf(c).get, packages.mkString("|").r)

  private def files(folder: String) =
    SourceScan.files(s"$folder/app", ".scala").map(_.path.stripPrefix(s"$folder/app/")).toSet

  "the module api" should {

    // Router.Routes in Api is a type alias, which leaves no trace in a class file
    "use no page, router, wiring, filter of Play's, server or Sangria" in {
      naming(ApiAuth.getClass, refused(ApiAuth.getClass)) must beEmpty
    }

    // a new one is a decision, not a way around a compile error
    "hold only the listed files" in {
      files("api") === Set("Api", "ApiAuth", "ApiFailure", "CallerRoutes", "DiagnosticsJson", "JsonFormat").map(n =>
        s"api/$n.scala")
    }
  }

  "the module graphql" should {

    "use no page, wiring, filter of Play's, server or Tapir" in {
      naming(GraphQLSchema.getClass, refused(GraphQLSchema.getClass)) must beEmpty
    }

    "hold only the listed files" in {
      files("graphql") === Set("GraphQLContext", "GraphQLController", "GraphQLSchema", "PlayJsonMarshalling",
        "QueryLimits", "RoundQueries").map(n => s"graphql/$n.scala")
    }
  }

  "the modules api and graphql" should {

    // the root has both libraries on its classpath, for the tests
    "be the only ones to use Tapir and Sangria" in {
      (naming(classOf[SecuredController], Set(Tapir, Sangria)) must beEmpty) and
        (naming(classOf[AppModule], Set(Tapir, Sangria)) must beEmpty)
    }

    "be read by the scan: each names its own library, and the pages and the root what both are refused" in {
      val both = refused(ApiAuth.getClass).intersect(refused(GraphQLSchema.getClass))
      (naming(ApiAuth.getClass, Set(Tapir)) must not(beEmpty)) and
        (naming(GraphQLSchema.getClass, Set(Sangria)) must not(beEmpty)) and
        (Seq(classOf[SecuredController], classOf[AppModule]).flatMap(naming(_, both).values.flatten).toSet must contain(
          allOf(Pages, "play/twirl/", "play/api/inject/", "play/core/", "play/filters/", "com/google/inject/")))
    }

    // a file that a merge of an older branch leaves there would compile in the root, past the rules above
    "leave only the router in the root" in {
      (SourceScan.rootsHaving("app/api") must contain(exactly("app", "api/app"))) and
        (SourceScan.files("app/api", ".scala").map(_.path).toSet ===
          files("api").map(f => s"app/$f") + "app/api/ApiRouter.scala") and
        (SourceScan.rootsHaving("app/graphql") must contain(exactly("services/app", "graphql/app")))
    }
  }
}
