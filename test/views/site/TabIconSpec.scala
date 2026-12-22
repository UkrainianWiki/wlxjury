package views
package site

import org.specs2.mutable.Specification

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

/** The tab icon (public/images/favicon.svg) repeats the vote text colours of theme.css as hex,
  * since a file the browser draws outside the page can't read the variables
  * (docs/ui/practices.md 3.2): a change of `--wlx-selected` or `--wlx-rejected` in either mode
  * fails here until the icon follows (and its PNGs are drawn again, browser-test/favicon.mjs).
  */
class TabIconSpec extends Specification {
  sequential

  private def read(path: String) = new String(Files.readAllBytes(Paths.get(path)), UTF_8)

  private val theme = read("public/stylesheets/theme.css")
  private val svg = read("public/images/favicon.svg")

  /** The body of the first rule whose selector starts with `selector`. */
  private def block(css: String, selector: String): String = {
    val start = css.indexOf(selector)
    start must be_>=(0)
    val open = css.indexOf('{', start)
    css.substring(open + 1, css.indexOf('}', open))
  }

  private def themeColour(mode: String, name: String): String = {
    val body = block(theme, if (mode == "light") ":root, [data-bs-theme=light]" else "[data-bs-theme=dark]")
    s"""--$name:\\s*(#[0-9a-fA-F]{6});""".r.findFirstMatchIn(body).map(_.group(1).toLowerCase)
      .getOrElse(sys.error(s"no --$name in theme.css's $mode block"))
  }

  /** The stroke of `.c` (the ✓) or `.x` (the ✗): outside the media query (light), or inside it. */
  private def iconColour(mode: String, cls: String): String = {
    val media = svg.indexOf("@media (prefers-color-scheme: dark)")
    media must be_>=(0)
    val css = if (mode == "light") svg.substring(0, media) else svg.substring(media)
    s"""\\.$cls \\{ stroke: (#[0-9a-fA-F]{6}); \\}""".r.findFirstMatchIn(css).map(_.group(1).toLowerCase)
      .getOrElse(sys.error(s"no .$cls stroke in favicon.svg ($mode)"))
  }

  "the tab icon" should {
    "draw the ✓ and ✗ in theme.css's --wlx-selected and --wlx-rejected, in light and dark mode" in {
      foreach(Seq("light", "dark")) { mode =>
        iconColour(mode, "c") aka s"$mode ✓" must_== themeColour(mode, "wlx-selected")
        iconColour(mode, "x") aka s"$mode ✗" must_== themeColour(mode, "wlx-rejected")
      }
    }

    "be served at /favicon.ico by the assets' fixed-file action" in {
      AppRoutes.actionFor("GET", "/favicon.ico") must beSome("controllers.Assets.at")
    }
  }
}
