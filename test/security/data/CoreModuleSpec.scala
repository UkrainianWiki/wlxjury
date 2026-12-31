package security
package data

import org.specs2.mutable.Specification

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}
import scala.util.matching.Regex

/** What the module `core` (the database layer and the domain) may hold: no request, page, HTTP client or web server,
  * and of the application's upper packages only the values that a row stores. The build keeps most of it out by the
  * module's libraries; Play's library brings the rest onto its classpath, which is what the first rule is for. And
  * the module's move away from `app/` must not turn off `ci.yml`'s choice of the pull requests that run the query
  * plans, whose paths a moved file leaves without a word.
  */
class CoreModuleSpec extends Specification {
  sequential

  private lazy val core = SourceScan.files("core/app", ".scala")

  /** Packages `core` doesn't name, in an import or in full. */
  private val Web: Regex =
    ("""\bplay\.api\.(?:mvc|routing|http|libs\.ws|cache|inject)\b""" +
      """|\bplay\.api\.(?:libs\.)?\{[^}]*\b(?:mvc|routing|http|ws|cache|inject)\b""" +
      """|\borg\.apache\.pekko\b|\bat\.favre\b|\bplay\.mvc\b""" +
      """|\bjava\.net\.(?:http\b|URL\b|HttpURLConnection\b|URLConnection\b)""" +
      """|(?m:^)\s*import\s+(?:_root_\.)?(?:views|modules|api|graphql)\.""").r

  /** scalawiki, but for the values of its `dto` packages: its bots are HTTP clients. */
  private val WikiClient: Regex = """\borg\.scalawiki\.(?!dto\b|wlx\.dto\b)""".r

  /** The files of the application's upper packages that the domain and the DAOs read (the module's plan, decision 2):
    * a new one is a decision, not a way around a compile error.
    */
  private val Values =
    Set("FeatureFlag", "Greeting", "Style", "Theme", "TileLoading").map(n => s"controllers/$n.scala") ++
      Set("SourceName", "StoredAuthors", "WikiTitle").map(n => s"services/imports/$n.scala") ++
      Set("JobStatus", "RoundJobKinds").map(n => s"services/jobs/$n.scala")

  private val Group: Regex = """([^(]*)\(([^()]*)\)(.*)""".r

  private def planted(text: String) = Seq(SourceScan.Source("core/app/db/T.scala", text))

  "the module core" should {

    "name no request, page, HTTP client, server or bcrypt, nor scalawiki's client" in {
      (SourceScan.hits(core, Web) must beEmpty) and (SourceScan.hits(core, WikiClient) must beEmpty)
    }

    "be refused each of them (the scan is not vacuous)" in {
      (forall(Seq("import play.api.mvc.Request", "import play.api.{mvc, Logger}",
        "import play.api.{\n  Logger,\n  mvc => m\n}", "import play.api.mvc.{Request => R}", "import java.net.URL",
        "import play.api.libs.ws.WSClient",
        "import org.apache.pekko.actor.ActorSystem", "import views.html.main", "  import _root_.modules.AppModule",
        "import at.favre.lib.crypto.bcrypt.BCrypt"))(
        t => SourceScan.hits(planted(t), Web) must not(beEmpty))) and
        (forall(
          Seq("import org.scalawiki.MwBot", "import org.scalawiki.wlx.query.MonumentQuery",
            "import org.scalawiki.{dto, MwBot}")
        )(t =>
          SourceScan.hits(planted(t), WikiClient) must not(beEmpty))) and
        (forall(Seq("import play.api.libs.json.Json", "import play.api.Logger"))(t =>
          SourceScan.hits(planted(t), Web) must beEmpty)) and
        (forall(Seq("import org.scalawiki.dto.Page", "import org.scalawiki.wlx.dto.Monument"))(t =>
          SourceScan.hits(planted(t), WikiClient) must beEmpty))
    }

    "hold the domain, the database layer and only the listed values of the upper packages" in {
      val files = core.map(_.path.stripPrefix("core/app/"))
      val (own, upper) = files.partition(f => f.startsWith("db/") || f.startsWith("ua/org/wikimedia/wlx/jury/"))
      (own must not(beEmpty)) and (upper.toSet === Values)
    }
  }

  "ci.yml's paths that run the query plans" should {

    /** The alternatives of `^(a|b(c|d)|…)$`, split at the top level. */
    def alternatives(pattern: String): Seq[String] = {
      val inner = pattern.stripPrefix("^(").stripSuffix(")")
      inner.foldLeft((List(""), 0)) { case ((done, depth), c) =>
        if (c == '|' && depth == 0) ("" :: done, depth)
        else ((done.head + c) :: done.tail, if (c == '(') depth + 1 else if (c == ')') depth - 1 else depth)
      }._1.reverse
    }

    /** `a/(B|C)\.scala$` as `a/B\.scala$` and `a/C\.scala$`: a file that moves is missed beside one that stays. */
    def named(path: String): Seq[String] = path match {
      case Group(before, inner, after) => inner.split('|').toSeq.flatMap(i => named(before + i + after))
      case _                           => Seq(path)
    }

    "each be of files that exist, every named one, core's DAOs among them" in {
      val workflow = new String(Files.readAllBytes(Paths.get(".github/workflows/ci.yml")), UTF_8)
      val pattern = """PATHS: >-\s+(\S+)""".r.findFirstMatchIn(workflow).map(_.group(1)).getOrElse("")
      val paths = alternatives(pattern).flatMap(named)
      def matches(path: String): Boolean = {
        val folder = Paths.get(path.takeWhile(!"(\\[.".contains(_)).reverse.dropWhile(_ != '/').reverse)
        Files.isDirectory(folder) && {
          val walk = Files.walk(folder)
          try
            walk.anyMatch(f => Files.isRegularFile(f) && s"^$path".r.findFirstIn(f.toString.replace('\\', '/')).nonEmpty)
          finally walk.close()
        }
      }
      (paths must contain(allOf("core/app/db/scalikejdbc/",
        "core/app/ua/org/wikimedia/wlx/jury/CriteriaRate\\.scala$"))) and (paths.filterNot(matches) must beEmpty)
    }
  }
}
