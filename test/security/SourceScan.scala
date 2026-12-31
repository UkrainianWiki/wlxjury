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

  /** The folders `property` lists; without it a guard would pass by scanning nothing, so that is an error. */
  def rootsOf(property: Option[String]): Seq[String] = {
    val listed = property.toList.flatMap(_.split(',')).map(_.trim).filter(_.nonEmpty)
    if (listed.isEmpty)
      throw new IllegalStateException(s"No source folders in -D$RootsProperty: build.sbt sets it for the test JVMs")
    listed
  }

  /** The source folders of the application and its modules: `app`, `core/app`, `services/app`,
    * `web-auth/app`, `api/app`, `graphql/app`, `flow/src/main/scala`.
    */
  lazy val roots: Seq[String] = rootsOf(sys.props.get(RootsProperty))

  /** The files under `root` with these extensions, their text as it is.
    *
    * `app` is the sources of all modules ([[roots]]), `app/x` the folder `x` of each module that keeps its
    * sources in an `app` folder; any other `root` (`test`, `public/javascripts`) is that folder. A path in
    * a module's `app` folder starts at `app/` (`core/app/db/X.scala` is `app/db/X.scala`), so a guard's
    * allowlist stays right when a file moves to another module; other paths are the repository's.
    */
  def read(root: String, extensions: String*): Seq[Source] =
    if (root == App || root.startsWith(App + "/")) readIn(roots, root, extensions) else readFolder(root, extensions)

  /** [[read]] with the comments blanked ([[stripComments]]). */
  def files(root: String, extensions: String*): Seq[Source] =
    read(root, extensions: _*).map(s => s.copy(text = stripComments(s.text)))

  private val App = "app"

  /** The module folders ([[roots]]) that keep Scala files in `folder`, a folder of `app` (`app/services`). */
  def rootsHaving(folder: String): Seq[String] =
    roots.filter(isApp).filter { r =>
      val path = r + folder.stripPrefix(App)
      Files.isDirectory(Paths.get(path)) && readFolder(path, Seq(".scala")).nonEmpty
    }

  /** [[read]] of `app` or a folder of it over the given module folders. */
  private[security] def readIn(roots: Seq[String], root: String, extensions: Seq[String]): Seq[Source] = {
    roots.filter(r => readFolder(r, Seq(".scala")).isEmpty).foreach { r =>
      throw new IllegalStateException(s"No Scala file in the source folder $r (-D$RootsProperty)")
    }
    val folder = root.stripPrefix(App)
    val (apps, others) = roots.partition(isApp)
    val having = apps.filter(r => Files.isDirectory(Paths.get(r + folder)))
    if (having.isEmpty) throw new IllegalStateException(s"No module has the folder $root")
    // each source as the guards see it, with the file it is
    val inApps = having.flatMap { r =>
      readFolder(r + folder, extensions).map(s => s.copy(path = s.path.stripPrefix(r.stripSuffix(App))) -> s.path)
    }
    val elsewhere = if (folder.isEmpty) others.flatMap(readFolder(_, extensions)).map(s => s -> s.path) else Nil
    val sources = inApps ++ elsewhere
    val twice = sources.groupBy(_._1.path).values.filter(_.size > 1).map(_.map(_._2).mkString(" and ")).toSeq.sorted
    if (twice.nonEmpty)
      throw new IllegalStateException(s"The same path in two modules: ${twice.mkString("; ")}")
    sources.map(_._1).sortBy(_.path)
  }

  private def isApp(root: String): Boolean = root == App || root.endsWith("/" + App)

  /** Folders outside a module's `app`: a read of `app/controllers` or `app/views` leaves them out, so only `flow`,
    * which has neither, may be one.
    */
  private[security] def outsideApp(roots: Seq[String]): Seq[String] =
    roots.filterNot(r => isApp(r) || r == "flow/src/main/scala")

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
