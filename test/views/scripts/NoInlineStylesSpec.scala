package views
package scripts

import controllers.Pager
import org.jsoup.Jsoup
import play.api.i18n.{Lang, Messages}
import play.api.test.{FakeRequest, Helpers}
import play.twirl.api.Html
import testkit.AppSpec

/** No rendered page carries an inline style, a `style` attribute or a `<style>` element, so that the content
  * security policy's `style-src` can do without 'unsafe-inline' (the own-gallery plan's G-7; reported only for one
  * release, `modules.CspReportOnlyFilter`): the layout, the large views and the pager, rendered as the pages
  * render them. The templates that had a style attribute are checked by their own view specs too (the pager's
  * width, `PagerNavViewSpec`; a job's Retry and Cancel, `JobStatusViewSpec`; the round form's previous rounds'
  * filters, `RejectedByChoiceSpec`); the browser tests fail on any page that the report-only policy would block
  * (browser-test/lib/fixtures.js), scripts' and libraries' writes included.
  */
class NoInlineStylesSpec extends AppSpec {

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
