package testkit

import org.specs2.mutable.Specification

import java.nio.file.Path

/** What a spec in a module's own `test` folder may use. The compiler keeps the classes above the module, the root's
  * harness and `security.SourceScan` out; the wiring of an application is found by name at run time, so a spec that
  * starts one would pass in the root's run and fail in the module's own (`services/testOnly`): it belongs in `test/`.
  * The same file in two modules' folders is refused by `security.SourceScan`.
  */
class ModuleTestsSpec extends Specification with ExamplesAtOnce {

  protected def parallelReason: String = "reads class files"

  /** How the application is started, as class files name it (a fake server with a few routes of its own,
    * `play.core.server.Server.withRouter`, is not it). Play's helpers make the default application themselves, so a
    * spec that uses one names the helper alone.
    */
  private val Starts =
    ("""play/api/inject/guice/GuiceApplication\w+|play/api/ApplicationLoader|router/Routes|""" +
      """play/api/test/(?:With(?:Application|Server|Browser)|TestServer)\w*""").r

  private val rootsOwn: Path = AppClasses.locationOf(getClass).get.toRealPath()

  "a module's own specs and their helpers" should {

    "start no application" in {
      val modules = ClassRefs.testClassesDirs.filterNot(_ == rootsOwn)
      val starting = modules.flatMap(AppClasses.naming(_, Starts))
      (modules must not(beEmpty)) and (starting must beEmpty)
    }

    "be refused it: the root's do (the scan is not vacuous)" in {
      AppClasses.naming(rootsOwn, Starts).values.flatten.toSet must
        contain("play/api/inject/guice/GuiceApplicationBuilder")
    }
  }
}
