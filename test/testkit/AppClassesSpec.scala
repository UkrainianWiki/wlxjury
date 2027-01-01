package testkit

import org.specs2.mutable.Specification
import security.SourceScan

/** [[AppClasses]] reads as many modules as the build has: a new module with an `app` folder that isn't added to its
  * list would be left out of the specs that read the app's classes without a failure of theirs.
  */
class AppClassesSpec extends Specification {
  sequential

  "the application's compiled classes" should {
    "be read from every module that keeps its sources in an app folder" in {
      val modules = SourceScan.roots.filter(r => r == "app" || r.endsWith("/app"))
      (modules must contain(
        allOf("app", "core/app", "services/app", "web-auth/app", "api/app", "graphql/app",
          "web/app", "accounts-password/app", "accounts-email/app"))) and (AppClasses.locations must haveSize(
        modules.size))
    }
  }
}
