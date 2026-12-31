package security

import org.specs2.mutable.Specification
import testkit.ExamplesAtOnce

import java.io.File
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import scala.util.Using

/** [[SourceScan]] over the modules' source folders, on folders of its own and on this build's. */
class SourceScanSpec extends Specification with ExamplesAtOnce {

  protected def parallelReason: String = "reads files only, those it writes in a new temporary folder each"

  import SourceScan._

  /** A read of the application's or the tests' sources past [[SourceScan]], of the root's folder or one module's;
    * `test/resources` is not a source.
    */
  private val OwnWalk =
    ("""(?:Paths\.get|Path\.of|getPath|new File|fromFile)\(\s*s?"(?:\./)?(?:[\w-]+(?:/|"\s*,\s*"))?""" +
      """(?:app["/]|test(?:/(?!resources\b)|"(?!\s*,\s*"resources")))""").r

  /** A read of a routes file past [[SourceScan.routes]]. */
  private val OwnRoutes =
    ("""(?:Paths\.get|Path\.of|getPath|new File|fromFile)\(\s*s?"(?:\./)?(?:[\w-]+(?:/|"\s*,\s*"))?""" +
      """conf(?:/|"\s*,\s*")(?:[\w$.]+\.)?routes\"""").r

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

  private def scalaFiles(folder: String): Int =
    Using.resource(Files.walk(Paths.get(folder)))(_.filter(_.toString.endsWith(".scala")).count().toInt)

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
        rootsOf(RootsProperty, property) must throwAn[IllegalStateException](message = "wlxjury.source-roots")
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

  "the sources of the tests" should {

    val tests = rootsWith("test" -> Seq("a/ASpec.scala"), "core/test" -> Seq("b/BSpec.scala", "a/CSpec.scala"))

    "be every module's files for \"test\", their paths starting at test/" in {
      (readIn(tests, "test", Seq(".scala")).map(_.path) === Seq("test/a/ASpec.scala", "test/a/CSpec.scala",
        "test/b/BSpec.scala")) and
        (readIn(tests, "test/a", Seq(".scala")).map(_.path) === Seq("test/a/ASpec.scala", "test/a/CSpec.scala"))
    }

    "be refused for the same test/ path in two modules, and for a module's folder without a Scala file" in {
      val same = rootsWith("test" -> Seq("a/ASpec.scala"), "core/test" -> Seq("a/ASpec.scala"))
      val empty = rootsWith("empty/test" -> Nil).head
      (readIn(same, "test", Seq(".scala")) must throwAn[IllegalStateException].like {
        case e => forall(same)(r => e.getMessage must contain(r + "/a/ASpec.scala"))
      }) and (readIn(tests :+ empty, "test", Seq(".scala")) must throwAn[IllegalStateException].like {
        case e => e.getMessage must contain(empty)
      })
    }

    "be refused without the build's list" in {
      rootsOf(TestRootsProperty, None) must throwAn[IllegalStateException](message = "wlxjury.test-roots")
    }

    "be in each module's test folder, or a read of test would leave the module out" in {
      (outsideTest(Seq("test", "core/test", "flow/src/test/scala")) must beEmpty) and
        (outsideTest(Seq("web/src/test/scala", "mytest")) === Seq("web/src/test/scala", "mytest")) and
        (outsideTest(testRoots) must beEmpty) and (testRoots must contain(allOf("test", "flow/src/test/scala")))
    }

    "be read whole in this build: as many files as its test folders have" in {
      val folders = testRoots.filterNot(_.startsWith("flow/"))
      SourceScan.read("test", ".scala").size === folders.map(scalaFiles).sum
    }

    // the build compiles only the folders it knows: specs in another one would neither run nor be scanned
    "be every test folder of the repository's top folders that has a Scala file" in {
      val inModules = new File(".").listFiles().toSeq.filter(_.isDirectory).map(d => s"${d.getName}/test")
        .filter(f => Files.isDirectory(Paths.get(f)) && scalaFiles(f) > 0)
      inModules.filterNot(testRoots.contains) must beEmpty
    }
  }

  "the routes files" should {

    /** A repository with these files, and [[SourceScan.routesIn]] of it, with the confs of the root and two modules. */
    def routesWith(files: (String, String)*): Seq[Source] = {
      val base = Files.createTempDirectory("routes")
      files.foreach { case (path, text) =>
        val file = base.resolve(path)
        Files.createDirectories(file.getParent)
        Files.write(file, text.getBytes(UTF_8))
      }
      routesIn(base, Seq("conf", "web/conf", "api/conf"))
    }

    "be conf/routes and the files it includes, in any module, each as deep as it goes" in {
      val files = routesWith("conf/routes" -> "# all\n->  /api  api.ApiRouter\n->  /  web.Routes\n",
        "web/conf/web.routes" -> "GET  /a  controllers.A.a\n->  /my  my.pages.Routes\n",
        "conf/my.pages.routes" -> "GET  /b  controllers.B.b\n", "conf/other.routes" -> "GET  /c  controllers.C.c\n")
      (files.map(_.path) === Seq("conf/routes", "web/conf/web.routes", "conf/my.pages.routes")) and
        (files.head.text must startWith("# all\n"))
    }

    "be refused when an included file is in no module or in two" in {
      val root = "conf/routes" -> "->  /  web.Routes\n"
      (routesWith(root) must throwAn[IllegalStateException](message = "in none of conf, web/conf, api/conf")) and
        (routesWith(root, "web/conf/web.routes" -> "", "api/conf/web.routes" -> "") must
          throwAn[IllegalStateException](message = "web/conf/web.routes and api/conf/web.routes"))
    }

    "be read by no other spec by path" in {
      val refused = Seq("""Paths.get("conf/routes")""", """new File("conf/web.routes")""",
        """Paths.get("web/conf/web.routes")""", """Paths.get("conf", "routes")""")
      val passed = Seq("""new File("conf/application.conf")""", """Paths.get("conf/db/migration/default")""")
      (hits(SourceScan.files("test", ".scala").filterNot(_.path.contains("/SourceScan")), OwnRoutes) must beEmpty) and
        forall(refused)(r => OwnRoutes.findFirstIn(r) must beSome) and
        forall(passed)(r => OwnRoutes.findFirstIn(r) must beNone)
    }
  }

  "a scan" should {
    "keep the text as it is (read), or without its comments (files)" in {
      val folder = rootsWith("plain" -> Seq("A.scala")).head
      (SourceScan.read(folder, ".scala").map(_.text) === Seq("object X // a comment\n")) and
        (SourceScan.files(folder, ".scala").map(_.text) === Seq("object X " + " " * "// a comment".length + "\n"))
    }

    "be the only reader of the application's and the tests' sources in the tests" in {
      hits(SourceScan.files("test", ".scala").filterNot(_.path.contains("/SourceScan")), OwnWalk) must beEmpty
    }

    "refuse such a reader of any folder of either, and pass one of test/resources" in {
      val refused = Seq("""new File("app")""", """Paths.get("app/views")""", """Path.of( "test")""",
        """new File("test/db/X.scala")""", """Paths.get("test", "db")""", """new File("core/app/db")""",
        """Paths.get("services/test/db/X.scala")""", """Paths.get("core", "test")""", """Paths.get("./test")""",
        """Source.fromFile("test/X.scala")""", """Paths.get(s"test/$name")""")
      val passed = Seq("""new File("test/resources/application.conf")""", """Paths.get("test", "resources", "plans")""",
        """new File("testing")""", """new File("conf/application.conf")""",
        """Paths.get("browser-test/tests")""", """new File("flow/src/main/scala")""")
      forall(refused)(r => OwnWalk.findFirstIn(r) must beSome) and
        forall(passed)(r => OwnWalk.findFirstIn(r) must beNone)
    }
  }
}
