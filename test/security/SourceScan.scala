package security

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.util.regex.Matcher
import scala.jdk.CollectionConverters._
import scala.util.matching.Regex

/** The sources the guard specs (docs/security/secure-coding.md §21, G*) scan: a file's
  * path, with `/`, and its text. Twirl comments (`@* *@`) are dropped, and so are Scala/JS
  * comments if asked, so that a comment naming a sink is not a hit.
  */
object SourceScan {

  final case class Source(path: String, text: String) {
    def lineOf(offset: Int): Int = text.substring(0, offset).count(_ == '\n') + 1
  }

  /** The system property with the build's source folders, comma-separated and relative to the
    * repository: `build.sbt` sets it for the test JVMs from the application's project and every project
    * it depends on, so a new module is scanned without being named here.
    */
  val RootsProperty = "wlxjury.source-roots"

  /** The same for the folders with the tests' sources. */
  val TestRootsProperty = "wlxjury.test-roots"

  /** The folders the system property `name` lists as `value`; without it a guard would pass by scanning nothing, so
    * that is an error.
    */
  def rootsOf(name: String, value: Option[String]): Seq[String] = {
    val listed = value.toList.flatMap(_.split(',')).map(_.trim).filter(_.nonEmpty)
    if (listed.isEmpty) throw new IllegalStateException(s"No folders in -D$name: build.sbt sets it for the test JVMs")
    listed
  }

  /** The source folders of the application and its modules: `app`, `core/app`, `services/app`,
    * `web-auth/app`, `api/app`, `graphql/app`, `web/app`, `accounts-password/app`, `accounts-email/app`,
    * `flow/src/main/scala`.
    */
  lazy val roots: Seq[String] = rootsOf(RootsProperty, sys.props.get(RootsProperty))

  /** The folders with the tests' sources: `test`, and a module's own (`flow/src/test/scala`). */
  lazy val testRoots: Seq[String] = rootsOf(TestRootsProperty, sys.props.get(TestRootsProperty))

  /** The files under `root` with these extensions, their text as it is.
    *
    * `app` is the sources of all modules ([[roots]]), `app/x` the folder `x` of each module that keeps its
    * sources in an `app` folder. `test` and `test/x` are the same for the tests' sources ([[testRoots]]), those of
    * the modules with a `test` folder. Any other `root` (`public/javascripts`) is that folder. A path in
    * a module's `app` or `test` folder starts at `app/` or `test/` (`core/app/db/X.scala` is `app/db/X.scala`), so a
    * guard's allowlist stays right when a file moves to another module; other paths are the repository's.
    */
  def read(root: String, extensions: String*): Seq[Source] = root.takeWhile(_ != '/') match {
    case App   => readIn(roots, root, extensions)
    case Tests => readIn(testRoots.filter(isIn(Tests)), root, extensions)
    case _     => readFolder(root, extensions)
  }

  /** [[read]] with the comments blanked ([[stripComments]]). */
  def files(root: String, extensions: String*): Seq[Source] =
    read(root, extensions: _*).map(s => s.copy(text = stripComments(s.text)))

  /** The application's routes files as written, comments included: `conf/routes` and, in the order of its `->` lines,
    * the files it includes (`web.Routes` is `web.routes`), in the `conf` of the root or of a module. A guard that read
    * `conf/routes` alone would pass without seeing the routes of the others.
    */
  lazy val routes: Seq[Source] =
    routesIn(Paths.get(""), roots.filter(isIn(App)).map(_.stripSuffix(App) + "conf"))

  /** [[routes]] of the repository at `base`, its `conf` folders relative to it; an included file in none of them, or in
    * two, is an error.
    */
  private[security] def routesIn(base: Path, confs: Seq[String]): Seq[Source] = {
    def withIncluded(file: String): Seq[Source] = {
      val text = new String(Files.readAllBytes(base.resolve(file)), UTF_8)
      val included = text.linesIterator.map(_.trim.split("""\s+""")).collect {
        case Array("->", _, GeneratedRouter(name), _*) =>
          confs.map(c => s"$c/$name.routes").filter(f => Files.isRegularFile(base.resolve(f))) match {
            case Seq(one) => one
            case found    => throw new IllegalStateException(
                s"$file includes $name.Routes, whose file is ${if (found.isEmpty) "in none of " + confs.mkString(", ")
                  else found.mkString(" and ")}")
          }
      }.toSeq
      Source(file, text) +: included.flatMap(withIncluded)
    }
    withIncluded("conf/routes")
  }

  /** The router that Play generates from a file `<name>.routes`. */
  private val GeneratedRouter = """([\w.]+)\.Routes""".r

  /** The lines of [[routes]], comments included. */
  def routesLines: Seq[String] = routes.flatMap(_.text.linesIterator)

  private val App = "app"
  private val Tests = "test"

  /** The files of the root project's own `app`, of any type, below it (`modules/AppModule.scala`). */
  def rootFiles: Seq[String] = readFolder(App, Seq("")).map(_.path.stripPrefix(App + "/"))

  /** The module folders ([[roots]]) that keep Scala files in `folder`, a folder of `app` (`app/services`). */
  def rootsHaving(folder: String): Seq[String] =
    roots.filter(isIn(App)).filter { r =>
      val path = r + folder.stripPrefix(App)
      Files.isDirectory(Paths.get(path)) && readFolder(path, Seq(".scala")).nonEmpty
    }

  /** [[read]] of `app` or `test`, or of a folder of it, over the given module folders. */
  private[security] def readIn(roots: Seq[String], root: String, extensions: Seq[String]): Seq[Source] = {
    roots.filter(r => readFolder(r, Seq(".scala")).isEmpty).foreach { r =>
      throw new IllegalStateException(s"No Scala file in the source folder $r (-D$RootsProperty, -D$TestRootsProperty)")
    }
    val top = root.takeWhile(_ != '/')
    val folder = root.stripPrefix(top)
    val (apps, others) = roots.partition(isIn(top))
    val having = apps.filter(r => Files.isDirectory(Paths.get(r + folder)))
    if (having.isEmpty) throw new IllegalStateException(s"No module has the folder $root")
    // each source as the guards see it, with the file it is
    val inApps = having.flatMap { r =>
      readFolder(r + folder, extensions).map(s => s.copy(path = s.path.stripPrefix(r.stripSuffix(top))) -> s.path)
    }
    val elsewhere = if (folder.isEmpty) others.flatMap(readFolder(_, extensions)).map(s => s -> s.path) else Nil
    val sources = inApps ++ elsewhere
    val twice = sources.groupBy(_._1.path).values.filter(_.size > 1).map(_.map(_._2).mkString(" and ")).toSeq.sorted
    if (twice.nonEmpty)
      throw new IllegalStateException(s"The same path in two modules: ${twice.mkString("; ")}")
    sources.map(_._1).sortBy(_.path)
  }

  /** Whether the module folder `root` is an `app` or a `test` folder (`top`). */
  private def isIn(top: String)(root: String): Boolean = root == top || root.endsWith("/" + top)

  /** Folders outside a module's `app`: a read of `app/controllers` or `app/views` leaves them out, so only `flow`,
    * which has neither, may be one.
    */
  private[security] def outsideApp(roots: Seq[String]): Seq[String] =
    roots.filterNot(r => isIn(App)(r) || r == "flow/src/main/scala")

  /** Folders with tests outside a module's `test`, which a read of `test` leaves out: only `flow`'s may be one. */
  private[security] def outsideTest(roots: Seq[String]): Seq[String] =
    roots.filterNot(r => isIn(Tests)(r) || r == "flow/src/test/scala")

  private def readFolder(folder: String, extensions: Seq[String]): Seq[Source] = {
    val walk = Files.walk(Paths.get(folder))
    try
      walk.iterator.asScala
        .filter(p => Files.isRegularFile(p) && extensions.exists(e => p.toString.endsWith(e)))
        .toList
        .map((p: Path) => Source(p.toString.replace('\\', '/'), new String(Files.readAllBytes(p), UTF_8)))
        .sortBy(_.path)
    finally walk.close()
  }

  /** Twirl `@* *@`, block `/* */` and line `//` comments (not `://` in URLs), as blanks of the
    * same line count, so offsets still give the right line.
    *
    * A text scan, not a parser: a `//` inside a string literal (`"a //b"`) starts a "comment" too,
    * so the rest of that line is blanked and a sink after it is not seen. Accepted: the guard specs
    * back review, they do not replace it.
    */
  def stripComments(text: String): String = {
    def blank(s: String) = s.map(c => if (c == '\n') '\n' else ' ')
    val noBlocks =
      """(?s)@\*.*?\*@|/\*.*?\*/""".r.replaceAllIn(text, m => Matcher.quoteReplacement(blank(m.matched)))
    """(?m)(?<![:"'\\])//.*$""".r.replaceAllIn(noBlocks, m => Matcher.quoteReplacement(blank(m.matched)))
  }

  /** The text of the call starting at `from` (after its opening parenthesis), up to its closing
    * one (parentheses counted, those in strings included) or 600 characters.
    */
  def callText(text: String, from: Int): String = {
    var depth = 1
    var i = from
    while (i < text.length && depth > 0 && i - from < 600) {
      text.charAt(i) match {
        case '(' => depth += 1
        case ')' => depth -= 1
        case _   =>
      }
      i += 1
    }
    text.substring(from, i)
  }

  /** The files (path relative to the project) where `pattern` matches, and their lines. */
  def hits(sources: Seq[Source], pattern: Regex): Map[String, Seq[Int]] =
    sources
      .map(s => s.path -> pattern.findAllMatchIn(s.text).map(m => s.lineOf(m.start)).toList)
      .filter(_._2.nonEmpty)
      .toMap
}
