package testkit

import org.specs2.mutable.Specification
import security.SourceScan

import java.nio.file.{Files, Paths}

/** What [[ClassRefs]] reads as the test classes: those of every module, or the specs that scan them
  * ([[SerialGroupSpec]], [[ExamplesAtOnceSpec]]) would pass over the ones left out.
  */
class ClassRefsSpec extends Specification with ExamplesAtOnce {

  protected def parallelReason: String = "reads class files and system properties, and a new temporary folder"

  import ClassRefs._

  /** This spec's own folder of classes. */
  private val testkitClasses =
    Paths.get(getClass.getProtectionDomain.getCodeSource.getLocation.toURI).resolve("testkit")

  "the compiled test classes" should {

    "be of every module that keeps its tests in a test folder" in {
      val modules = SourceScan.testRoots.filter(r => r == "test" || r.endsWith("/test"))
      (modules must not(beEmpty)) and (testClassesDirs must haveSize(modules.size))
    }

    "be refused without the build's list, or when it leaves out the folder of these classes" in {
      val own = testClassesDirs.head
      forall(Seq(None, Some(""), Some("conf"))) { property =>
        testClassesDirsOf(property, own) must throwAn[IllegalStateException](message = TestClassesProperty)
      }
    }

    "be refused for a folder without a class" in {
      val empty = Files.createTempDirectory("class-refs")
      readAll(Seq(testkitClasses, empty)) must
        throwAn[IllegalStateException](message = "No class in .*class-refs")
    }

    "be refused when two folders have the same class" in {
      readAll(Seq(testkitClasses, testkitClasses)) must throwAn[IllegalStateException](
        message = "In two modules: .*testkit/ClassRefsSpec")
    }
  }
}
