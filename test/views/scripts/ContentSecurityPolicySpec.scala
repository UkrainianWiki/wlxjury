package views
package scripts

import modules.CspReportOnlyFilter
import org.specs2.mutable.Specification
import play.api.Configuration
import security.ProductionFilters

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import scala.jdk.CollectionConverters._

/** The production content security policy (conf/application.conf's `play.filters.csp`, as Play's
  * CSPFilter builds the header; the tests' own config runs without one): scripts from this host
  * and the inline ones by hash (InlineScriptHashesSpec), never 'unsafe-inline' or 'unsafe-eval';
  * styles from this host and inline for one more release (the own-gallery plan's G-7: no template
  * renders a style attribute since its step 1, and the same policy without 'unsafe-inline' is sent
  * as `Content-Security-Policy-Report-Only`, `modules.CspReportOnlyFilter`); fonts from this host
  * only, and images also as data: URIs, which Bootstrap 5's and Tom Select's CSS use for select arrows, checkbox ticks and btn-close;
  * requests to this host and the Commons API, for the category fields' suggestions; no
  * plugins, no `<base>` elsewhere, forms to this host only, and no framing.
  */
class ContentSecurityPolicySpec extends Specification {
  sequential

  private val csp = ProductionFilters.cspHeader

  private def directives: Seq[Seq[String]] = csp.split(";").toSeq.map(_.trim.split("\\s+").toSeq)

  private def directive(name: String): Seq[String] =
    directives.find(_.headOption.contains(name)).map(_.tail).getOrElse(Nil)

  "the production content security policy" should {
    "name each directive once (a browser ignores a repeated one)" in {
      val names = directives.map(_.head)
      names.distinct must_== names
    }

    "have exactly these directives: none of Play's own (reference.conf), none added unnoticed" in {
      directives.map(_.head) must containTheSameElementsAs(Seq("default-src", "script-src", "style-src", "img-src",
        "media-src", "connect-src", "object-src", "base-uri", "form-action", "frame-ancestors"))
    }

    "be sent by Play's CSPFilter, not the deprecated key, and use no nonce" in {
      val release = ProductionFilters.release
      release.getIsNull("play.filters.headers.contentSecurityPolicy") must beTrue
      release.getStringList("play.filters.enabled").asScala must contain("play.filters.csp.CSPFilter")
      release.getBoolean("play.filters.csp.reportOnly") must beFalse
      release.getBoolean("play.filters.csp.nonce.enabled") must beFalse
      csp must not(contain("nonce"))
      csp must not(contain("strict-dynamic"))
    }

    "be no wider than the policy before it moved to play.filters.csp (S7, P11)" in {
      // the policy as play.filters.headers.contentSecurityPolicy had it (B5); script-src's hashes
      // follow the inline scripts (InlineScriptHashesSpec)
      val before = Map(
        "default-src" -> Seq("'self'"),
        "style-src" -> Seq("'self'", "'unsafe-inline'"),
        "img-src" -> Seq("'self'", "data:", "https://*"),
        "media-src" -> Seq("'self'", "https://*"),
        "connect-src" -> Seq("'self'", "https://commons.wikimedia.org"),
        "object-src" -> Seq("'none'"),
        "base-uri" -> Seq("'self'"),
        "form-action" -> Seq("'self'"),
        "frame-ancestors" -> Seq("'none'")
      )
      forall(before.toSeq) { case (name, sources) =>
        directive(name).aka(name) must containTheSameElementsAs(sources)
      }
    }

    "default to this host only" in {
      directive("default-src") must_== Seq("'self'")
      directive("font-src") must beEmpty
    }

    "allow scripts from this host, and inline ones only by their hash" in {
      val scriptSrc = directive("script-src")
      scriptSrc must contain("'self'")
      scriptSrc must not(contain(beEqualTo("'unsafe-inline'")))
      scriptSrc must not(contain(beEqualTo("'unsafe-eval'")))
      scriptSrc must not(contain(beEqualTo("'unsafe-hashes'")))
      scriptSrc.filterNot(_ == "'self'") must contain(startWith("'sha256-")).forall
      csp must not(contain("unsafe-eval"))
    }

    "need no 'unsafe-eval' for this app's scripts: none calls eval, new Function or a string timer" in {
      // unitegallery looked its theme up with eval(name) until B5 (now window[name]); the
      // webjars' and Swagger UI's bundles are checked by the screenshots (--csp), which log
      // any violation
      val evalLike =
        """(?<![\w$.])eval\s*\(|\bnew\s+Function\b|(?<![\w$.])Function\s*\(|set(Timeout|Interval)\s*\(\s*["'`]""".r
      val files = new File("public/javascripts").listFiles().toSeq.filter(_.getName.endsWith(".js"))
      files must not(beEmpty)
      forall(files) { f =>
        val text = new String(Files.readAllBytes(f.toPath), StandardCharsets.UTF_8)
        evalLike.findFirstIn(text).aka(f.getName) must beNone
      }
    }

    "allow styles from this host and inline, until the release after the report-only one (G-7)" in {
      directive("style-src") must containTheSameElementsAs(Seq("'self'", "'unsafe-inline'"))
    }

    "allow images from data: URIs (Bootstrap's and Tom Select's inline SVGs)" in {
      directive("img-src") must contain("data:")
      directive("img-src") must contain("'self'")
      directive("img-src") must not(contain(beEqualTo("blob:")))
    }

    "allow requests to this host and the Commons API only (category-suggest.js)" in {
      directive("connect-src") must containTheSameElementsAs(Seq("'self'", "https://commons.wikimedia.org"))
    }

    "allow no plugins, no other base URL, forms to this host only, and no framing" in {
      directive("object-src") must_== Seq("'none'")
      directive("base-uri") must_== Seq("'self'")
      directive("form-action") must_== Seq("'self'")
      directive("frame-ancestors") must_== Seq("'none'")
    }
  }

  "the production report-only policy (G-7 step 2)" should {
    def reportOnly(config: Configuration) =
      CspReportOnlyFilter.config(config).map(c => c.reportOnly -> c.directives.map(d => d.name -> d.value).toMap)

    "be sent after the enforced one, by modules.CspReportOnlyFilter" in {
      val filters = ProductionFilters.release.getStringList("play.filters.enabled").asScala.toSeq
      filters.indexOf("modules.CspReportOnlyFilter") must_== filters.indexOf("play.filters.csp.CSPFilter") + 1
    }

    "be the enforced policy with style-src from this host and one hash, reported, not enforced" in {
      // the hash: the <style> of Swagger UI's top bar logo (/api/docs), the one inline style element of any page;
      // the browser tests' guards.spec.js fail on a violation there
      val enforced = directives.map(d => d.head -> d.tail.mkString(" ")).toMap
      reportOnly(Configuration(ProductionFilters.release)) must
        beSome(true -> enforced.updated("style-src", "'self' 'sha256-RL3ie0nH+Lzz2YNqQN83mnU0J1ot4QL7b99vMdIX99w='"))
    }

    "allow no inline style but by hash: no 'unsafe-inline', 'unsafe-hashes' or nonce" in {
      val styleSrc = reportOnly(Configuration(ProductionFilters.release)).flatMap(_._2.get("style-src")).toSeq
        .flatMap(_.split("\\s+"))
      (styleSrc must contain("'self'")) and
        (styleSrc.filterNot(_ == "'self'") must contain(beMatching("'sha256-[A-Za-z0-9+/]{43}='")).forall)
    }

    "replace only the directives it names, and send nothing when it names none" in {
      val base = Configuration(ProductionFilters.release)
      val none = Configuration(ProductionFilters.release.withoutPath("wlxjury.headers.cspReportOnly"))
      val other = Configuration.from(Map("wlxjury.headers.cspReportOnly.img-src" -> "'self'")).withFallback(none)
      val empty =
        Configuration.from(Map("wlxjury.headers.cspReportOnly" -> Map.empty[String, String])).withFallback(none)
      (reportOnly(other).map(_._2) must beSome(directives.map(d => d.head -> d.tail.mkString(" ")).toMap
        .updated("img-src", "'self'"))) and
        (reportOnly(none) must beNone) and (reportOnly(empty) must beNone) and (reportOnly(base) must beSome)
    }

    "name no report-to or report-uri: reports go nowhere but the browser's own event" in {
      val names = reportOnly(Configuration(ProductionFilters.release)).toSeq.flatMap(_._2.keys)
      (names must not(contain(beEqualTo("report-to")))) and (names must not(contain(beEqualTo("report-uri"))))
    }
  }
}
