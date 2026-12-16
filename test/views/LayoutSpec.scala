package views

import com.typesafe.config.ConfigFactory
import play.api.i18n.{Lang, Messages}
import play.api.test.{FakeRequest, Helpers}
import play.twirl.api.Html
import testkit.AppSpec

import java.io.File

/** The shared page shell (layout.scala.html): frameworks served from this host (webjars),
  * main.css after them, and titles localised once, as every shell wraps it.
  */
class LayoutSpec extends AppSpec {

  private implicit val request: FakeRequest[_] = FakeRequest("GET", "/")
  private implicit val messages: Messages =
    Helpers.stubMessagesApi(Map("en" -> Map("users" -> "Users", "gallery" -> "Gallery"))).preferred(Seq(Lang("en")))

  private def page(html: Html) = contentAsString(html)
  // a script or stylesheet from another host (images and links to Commons are fine)
  private val external = """(?s).*<(script|link)[^>]*(src|href)="(https?:)?//.*"""
  private val webjar = """(?:src|href)="/webjars/([^"]+)"""".r

  "the layout" should {
    val html = page(views.html.layout("A title")(Html("<script>var head;</script>"))(Html("<p>body</p>")))

    "load no script or stylesheet from another host" in {
      html must not(beMatching(external))
    }

    "serve Bootstrap, Bootstrap Icons and jQuery from their webjars on the classpath" in {
      val files = webjar.findAllMatchIn(html).map(_.group(1)).toList
      files must containAllOf(Seq(
        "bootstrap/5.3.8/css/bootstrap.min.css",
        "bootstrap-icons/1.13.1/font/bootstrap-icons.min.css",
        "jquery/3.7.1/jquery.min.js",
        "bootstrap/5.3.8/js/bootstrap.bundle.min.js"
      ))
      forall(files) { f =>
        getClass.getClassLoader.getResource("META-INF/resources/webjars/" + f) must not(beNull)
        AppRoutes.actionFor("GET", "/webjars/" + f) must beSome("controllers.WebJars.at")
      }
    }

    "load main.css after the framework's CSS and the shell's own head after both" in {
      val bootstrap = html.indexOf("bootstrap.min.css")
      val main      = html.indexOf("stylesheets/main.css")
      bootstrap must be_>=(0)
      main must be_>(bootstrap)
      html.indexOf("var head;") must be_>(main)
    }

    "load the Codex tokens, then their mapping, then theme.css, between Bootstrap and main.css" in {
      val bootstrap = html.indexOf("bootstrap.min.css")
      val tokens    = html.indexOf("stylesheets/vendor/codex/")
      val codex     = html.indexOf("codex-theme.css")
      val theme     = html.indexOf("stylesheets/theme.css")
      val main      = html.indexOf("stylesheets/main.css")
      tokens must be_>(bootstrap)
      codex must be_>(tokens)
      theme must be_>(codex)
      main must be_>(theme)
    }

    "start Bootstrap's script deferred, once the body is parsed (Firefox: a stopped page has none)" in {
      html must contain("""<script defer src="/webjars/bootstrap/5.3.8/js/bootstrap.bundle.min.js"></script>""")
    }

    "link the tab icon: the SVG, its 32 px PNG and the touch icon, files in public/images" in {
      val links = """<link rel="([^"]+)"(?: type="([^"]+)")?(?: sizes="([^"]+)")? href="/assets/images/([^"]+)">""".r
        .findAllMatchIn(html).map(m => (m.group(1), Option(m.group(2)), Option(m.group(3)), m.group(4))).toList
      links must containTheSameElementsAs(Seq(
        ("icon", Some("image/png"), Some("32x32"), "favicon-32.png"),
        ("icon", Some("image/svg+xml"), None, "favicon.svg"),
        ("apple-touch-icon", None, None, "apple-touch-icon.png")
      ))
      forall(links)(l => new File("public/images/" + l._4).isFile must beTrue)
      html must not(contain("shortcut icon"))
    }

    "show the title as given" in {
      html must contain("<title>A title</title>")
    }
  }

  "the shells" should {
    "load no script or stylesheet from another host" in {
      val pages = Seq(
        page(views.html.main("gallery")(Html(""))),
        page(views.html.mainAdmin("users")(Html(""))),
        LargeViewRenders.large(LargeViewRenders.ratedRound, LargeViewRenders.middle),
        LargeViewRenders.contestFile(LargeViewRenders.middle)
      )
      forall(pages) { p =>
        p must contain("/webjars/jquery/")
        p must not(beMatching(external))
      }
    }

    "localise their title key once" in {
      page(views.html.mainAdmin("users")(Html(""))) must contain("<title>Users</title>")
      page(views.html.main("gallery")(Html(""))) must contain("<title>Gallery</title>")
    }

    "have the sticky top bar only where the page opts in, never in the large views" in {
      val on = Seq(
        page(views.html.main("gallery", gallery = true, stickyBar = true)(Html(""))),
        page(views.html.mainAdmin("users", stickyBar = true)(Html("")))
      )
      forall(on) { p =>
        p must beMatching("""(?s).*<body class="[^"]*\bwlx-topbar-sticky\b.*""")
        p must contain("javascripts/topbar.js")
      }
      on.head must contain("""<body class="gallery wlx-topbar-sticky">""")
      // topbar.js before file-anchor.js, which reads the bar's height
      on.head.indexOf("javascripts/topbar.js") must be_<(on.head.indexOf("javascripts/file-anchor.js"))
      val off = Seq(
        page(views.html.main("gallery", gallery = true)(Html(""))),
        page(views.html.mainAdmin("users")(Html(""))),
        LargeViewRenders.large(LargeViewRenders.ratedRound, LargeViewRenders.middle),
        LargeViewRenders.contestFile(LargeViewRenders.middle)
      )
      forall(off) { p =>
        p must not contain "wlx-topbar-sticky"
        p must not contain "javascripts/topbar.js"
      }
    }
  }
}
