package security

import org.specs2.mutable.Specification
import testkit.ExamplesAtOnce

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

/** [[SourceScan]] over the modules' source folders, on folders of its own and on this build's. */
class SourceScanSpec extends Specification with ExamplesAtOnce {

  protected def parallelReason: String = "reads files only, those it writes in a new temporary folder each"

  import SourceScan._

  /** Folders under a new temporary one, each with its files (their paths in it), as roots. */
  private def rootsWith(folders: (String, Seq[String])*): Seq[String] = {
    val base = Files.createTempDirectory("source-scan")
    folders.map { case (folder, files) =>
      val root = Files.createDirectories(base.resolve(folder))
      files.foreach { f =>
        val file: Path = root.resolve(f)
        Files.createDirectories(file.getParent)
        Files.write(file, "object X // a comment\n".getBytes(UTF_8))
      }
      root.toString.replace('\\', '/')
    }
  }

  private lazy val roots3 = rootsWith("app" -> Seq("a/A.scala"), "core/app" -> Seq("b/B.scala"),
    "flow/src/main/scala" -> Seq("F.scala"))

  "the sources of the modules" should {

    "be every root's files for \"app\", a module's paths starting at app/" in {
      readIn(roots3, "app", Seq(".scala")).map(_.path) must contain(
        exactly("app/a/A.scala", "app/b/B.scala", roots3.last + "/F.scala"))
    }

    "be a folder of app/ in each module that has it" in {
      readIn(roots3, "app/b", Seq(".scala")).map(_.path) === Seq("app/b/B.scala")
    }

    "be refused for a folder of app/ that no module has" in {
      readIn(roots3, "app/none", Seq(".scala")) must throwAn[IllegalStateException](message = "app/none")
    }

    "be refused for a root without a Scala file, naming it" in {
      val empty = rootsWith("empty/app" -> Nil).head
      readIn(roots3 :+ empty, "app", Seq(".scala")) must throwAn[IllegalStateException].like {
        case e => e.getMessage must contain(empty)
      }
    }

    "be refused for the same app/ path in two modules, naming both files" in {
      val same = rootsWith("app" -> Seq("a/A.scala"), "core/app" -> Seq("a/A.scala"))
      readIn(same, "app", Seq(".scala")) must throwAn[IllegalStateException].like {
        case e => forall(same)(r => e.getMessage must contain(r + "/a/A.scala"))
      }
    }

    "be refused without the build's list" in {
      forall(Seq(None, Some(""), Some(" "))) { property =>
        rootsOf(property) must throwAn[IllegalStateException](message = "wlxjury.source-roots")
      }
    }

    "be in each module's app folder, or a read of app/controllers or app/views would leave the module out" in {
      (outsideApp(Seq("app", "core/app", "flow/src/main/scala")) must beEmpty) and
        (outsideApp(Seq("web/src/main/scala", "myapp", "core/app-2.13")) ===
          Seq("web/src/main/scala", "myapp", "core/app-2.13")) and
        (outsideApp(roots) must beEmpty)
    }

    "include the application's and flow's folders in this build" in {
      roots must contain(allOf("app", "flow/src/main/scala"))
    }
  }

  "a scan" should {
    "keep the text as it is (read), or without its comments (files)" in {
      val folder = rootsWith("plain" -> Seq("A.scala")).head
      (SourceScan.read(folder, ".scala").map(_.text) === Seq("object X // a comment\n")) and
        (SourceScan.files(folder, ".scala").map(_.text) === Seq("object X " + " " * "// a comment".length + "\n"))
    }

    "be the only reader of the application's sources in the tests" in {
      val ownWalk = """(?:Paths\.get|new File|Path\.of)\(\s*"app(?:["/])""".r
      hits(SourceScan.files("test", ".scala").filterNot(_.path.contains("/SourceScan")), ownWalk) must beEmpty
    }
  }
}
