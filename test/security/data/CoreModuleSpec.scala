package security
package data

import controllers.SecuredController
import db.scalikejdbc.User
import org.specs2.mutable.Specification
import services.{PasswordHasher, UserService}
import testkit.AppClasses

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

  /** What `core`'s classes don't use, as class files name it: the web's packages, any of Pekko, bcrypt, the JDK's HTTP
    * clients, and scalawiki but for the values of its `dto` packages (its bots are HTTP clients).
    */
  private val Refused: Regex =
    (AppClasses.WebPackages ++ Seq("org/apache/pekko/", "at/favre/", "java/net/http/",
      """java/net/(?:URL|HttpURLConnection|URLConnection)\b""",
      """org/scalawiki/(?!dto/|wlx/dto/)[\w/]+""")).mkString("|").r

  private def naming(c: Class[_]) = AppClasses.naming(AppClasses.locationOf(c).get, Refused)

  /** The files of the application's upper packages that the domain and the DAOs read (the module's plan, decision 2):
    * a new one is a decision, not a way around a compile error.
    */
  private val Values =
    Set("FeatureFlag", "Greeting", "Style", "Theme", "TileLoading").map(n => s"controllers/$n.scala") ++
      Set("SourceName", "StoredAuthors", "WikiTitle").map(n => s"services/imports/$n.scala") ++
      Set("JobStatus", "RoundJobKinds").map(n => s"services/jobs/$n.scala")

  private val Group: Regex = """([^(]*)\(([^()]*)\)(.*)""".r

  "the module core" should {

    "use no request, page, HTTP client, server or bcrypt, nor scalawiki's client" in {
      naming(classOf[User]) must beEmpty
    }

    "be refused them: the modules above use them (the scan is not vacuous)" in {
      val above = Seq[Class[_]](classOf[UserService], classOf[SecuredController], classOf[PasswordHasher])
        .flatMap(naming(_).values.flatten).toSet
      above must contain(allOf("play/api/mvc/", "play/twirl/", "org/apache/pekko/", "at/favre/",
        "org/scalawiki/MwBot"))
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

    "each be of files that exist, every named one, core's DAOs and the distribution among them" in {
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
        "core/app/ua/org/wikimedia/wlx/jury/CriteriaRate\\.scala$",
        "services/app/services/RoundService\\.scala$", "services/app/services/distribution/"))) and (paths.filterNot(
        matches) must beEmpty)
    }
  }
}
