package views
package scripts

import controllers.Pager
import org.jsoup.Jsoup
import play.api.i18n.{Lang, Messages}
import play.api.test.{FakeRequest, Helpers}
import play.twirl.api.Html
import testkit.AppSpec

/** No template holds an inline style, so that the content security policy's `style-src` can do without
  * 'unsafe-inline' (the own-gallery plan's G-7; reported only for one release, `modules.CspReportOnlyFilter`):
  *  - every template under app/views (`*.scala.html`, its Twirl comments left out) is read for a `style` attribute
  *    (`style=`, not `data-…-style=`), a `<style>` element, and a helper's `style` argument (`'style ->`,
  *    `Symbol("style")`); no template needs one, so there is no allowlist;
  *  - the layout, the large views and the pager are rendered as the pages render them and must carry no `style`
  *    attribute or element, which also covers what their Scala helpers (`views.bs`, `LargeViewRenders`) write.
  * The templates that had a style attribute are checked by their own view specs too (the pager's width,
  * `PagerNavViewSpec`; a job's Retry and Cancel, `JobStatusViewSpec`; the round form's previous rounds' filters,
  * `RejectedByChoiceSpec`); scripts are linted for style writes (javascript-test/eslint.config.mjs), and the browser
  * tests fail on any page the report-only policy would block (browser-test/lib/fixtures.js), scripts' and
  * libraries' writes included.
  */
class NoInlineStylesSpec extends AppSpec {

  /** A style attribute (not data-wlx-style= or a script's el.style =). */
  private val Attr = """(?i)(?<![\w.-])style\s*=""".r
  private val Element = """(?i)<style\b""".r

  /** A Twirl helper's argument that renders a style attribute. */
  private val HelperArg = """(?:'style\b|Symbol\(\s*"style"\s*\))""".r

  /** The inline styles in a template's text. */
  private def inlineStyles(text: String): Seq[String] =
    (Attr.findAllIn(text) ++ Element.findAllIn(text) ++ HelperArg.findAllIn(text)).toSeq

  private lazy val layout: String = {
    implicit val request: FakeRequest[_] = FakeRequest("GET", "/")
    implicit val messages: Messages = Helpers.stubMessagesApi().preferred(Seq(Lang("en")))
    contentAsString(views.html.layout("A title")(Html(""))(Html("<p>body</p>")))
  }

  private def pager(count: Int): String = {
    implicit val messages: Messages = LargeViewRenders.realMessages
    views.html.pagerNav(Pager(page = 1, count = count), p => s"/gallery/round/7/user/3/page/$p").body
  }

  private lazy val pages: Seq[(String, String)] = Seq(
    "layout" -> layout,
    "large (binary)" -> LargeViewRenders.large(LargeViewRenders.binaryRound, LargeViewRenders.middle),
    "large (rated)" -> LargeViewRenders.large(LargeViewRenders.ratedRound, LargeViewRenders.middle),
    "contest file" -> LargeViewRenders.contestFile(LargeViewRenders.middle),
    "pager (2 pages)" -> pager(20),
    "pager (381 pages)" -> pager(5712)
  )

  "the checks themselves" should {
    "find a style attribute, a style element and a helper's style argument" in {
      (inlineStyles("""<div id="x" style="display: none">""") must haveSize(1)) and
        (inlineStyles("""<p STYLE = 'width: 2ch'>""") must haveSize(1)) and
        (inlineStyles("""@if(hide) {style="display: none"}""") must haveSize(1)) and
        (inlineStyles("""<style>p { color: red }</style>""") must haveSize(1)) and
        (inlineStyles("""@helper.inputText(field, 'style -> "x")""") must haveSize(1)) and
        (inlineStyles("""@bs.input(field, Symbol("style") -> "x")""") must haveSize(1))
    }

    "not take data attributes, class names, stylesheets, a field named style or a script's CSSOM write for one" in {
      inlineStyles(
        """<html data-wlx-style="spring"><link rel="stylesheet" href="/a.css"><p class="styled">
          |@defining(editUserForm("style")) { field => }<script>el.style = ""; el.style.width = "2px"</script>""".stripMargin) must
        beEmpty
    }

    "leave a Twirl comment out" in {
      inlineStyles(TemplateSources.withoutComments("""@* no style="x" attribute, no <style> *@<p>""")) must beEmpty
    }
  }

  "the templates" should {
    "be read at all" in {
      TemplateSources.templates.map(_._1) must contain(
        allOf("app/views/layout.scala.html", "app/views/editRound.scala.html", "app/views/pageLinks.scala.html"))
    }

    "hold no style attribute, style element or helper style argument" in {
      TemplateSources.templates.flatMap { case (file, text) => inlineStyles(text).map(s => s"$file: $s") } must
        beEmpty
    }
  }

  "the rendered pages" should {
    "carry no style attribute and no style element" in {
      forall(pages) { case (name, html) =>
        val doc = Jsoup.parse(html)
        (doc.select("[style]").size.aka(s"$name's style attributes") must_== 0) and
          (doc.select("style").size.aka(s"$name's style elements") must_== 0)
      }
    }

    "be rendered whole: each page has its body" in {
      forall(pages) { case (name, html) => Jsoup.parse(html).body.children.size.aka(name) must beGreaterThan(0) }
    }
  }
}
