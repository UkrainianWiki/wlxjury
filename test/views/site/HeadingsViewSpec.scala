package views
package site

import controllers.{GalleryView, Pager, RateDistribution, RoundList}
import db.scalikejdbc.{SharedTestDb, User}
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.data.Form
import play.api.data.Forms
import play.api.data.Forms.{text, tuple}
import play.api.i18n.Messages
import play.api.mvc.{Flash, Request}
import testkit.AppSpec
import ua.org.wikimedia.wlx.jury.{Image, ImageWithRating, Vote}

import scala.jdk.CollectionConverters._

/** Each page's one h1, its title: shown on an admin or error page (with a smaller heading's
  * look), for screen readers only where the page shows no title (a gallery, the large view);
  * a gallery's tiles are scroll targets by their own id, not by an empty h1 each. No Play app;
  * the shared test database only for the admin page, whose navbar counts the contest's rounds.
  */
class HeadingsViewSpec extends AppSpec {

  import LargeViewRenders._

  private implicit val req: Request[_] = LargeViewRenders.request("/")
  private implicit val flash: Flash = Flash()
  private implicit val msgs: Messages = LargeViewRenders.messages(req)

  private def h1s(html: String): Seq[(String, String)] =
    Jsoup.parse(html).select("h1").asScala.toSeq.map { h =>
      val heading = h.clone()
      heading.select("span.wlx-help-joiner, a.help-link").remove()
      heading.className -> heading.text
    }

  private val admin = User("Admin", "admin@example.org", id = Some(4), roles = Set("admin"), contestId = Some(1))

  private val files = (0 until 3).map { i =>
    ImageWithRating(Image(pageId = 201L + i, title = s"File:Image ${201 + i}.jpg"),
      votes = Seq(Vote(201L + i, juror.getId, ratedRound.getId, i + 1)))
  }

  "a page" should {

    "have its title as its one h1: an admin page's, with an h3's look" in {
      // the admin navbar counts the contest's rounds (Round.countByContest, its Statistics link): the
      // shared test database, so the example doesn't depend on a database spec having run before it
      SharedTestDb.initialized must beTrue
      val form = Form(tuple("userstoimport" -> text, "role" -> text, "sendInvitation" -> Forms.boolean))
      h1s(contentAsString(views.html.importUsers(admin, form, 1L, mailOn = true))) must_== Seq("h3" -> "import")
    }

    "have its title as its one h1: the error page's, with an h4's look, signed in or not" in {
      (h1s(contentAsString(views.html.errorPage(None, "error.title", "error.round.not.found"))) must_==
        Seq("h4" -> "error.title")) and
        (h1s(contentAsString(views.html.errorPage(Some(juror), "error.title", "error.round.not.found"))) must_==
          Seq("h4" -> "error.title"))
    }

    "show the wordmark above a signed-out error page, as no heading and not in the navbar, and keep its one h1" in {
      val doc = Jsoup.parse(contentAsString(views.html.errorPage(None, "error.title", "error.round.not.found")))
      (doc.select("h1").size must_== 1) and
        (doc.select("div .wlx-wordmark .wlx-wm-mark[role=img]").attr("aria-label") must_== "WLX") and
        (doc.select("h1 .wlx-wordmark").size must_== 0) and
        (doc.select("nav .wlx-wordmark").size must_== 0) and
        // signed out, nothing in the bar: no bar at all (not an empty one's lone border)
        (doc.select("nav").size must_== 0) and
        (Jsoup.parse(contentAsString(views.html.errorPage(Some(juror), "error.title", "error.round.not.found")))
          .select(".wlx-wordmark").size must_== 0)
    }

    "have a hidden h1 in a gallery, and its tiles' ids instead of an empty h1 in each" in {
      val list = RoundList(ratedRound, juror.getId, view = GalleryView.ByRate)
      val byRate = contentAsString(views.html.galleryByRate(juror, list, files, Pager(1, files.size), Nil, None,
        new RateDistribution(Map.empty)))
      val gallery = contentAsString(views.html.gallery(juror, list.withView(GalleryView.Gallery), files,
        Pager(1, files.size), Nil, None, new RateDistribution(Map.empty)))
      val doc: Document = Jsoup.parse(byRate)
      (h1s(byRate) must_== Seq("visually-hidden" -> "byrate")) and
        (h1s(gallery) must_== Seq("visually-hidden" -> "gallery")) and
        // where byRateAt's #pageId scrolls: the tile itself
        (doc.select(".wlx-tile").asScala.map(_.attr("data-page-id")) must_== files.map(_.pageId.toString))
    }

    "have a hidden h1 in the large views" in {
      (h1s(large(ratedRound, middle)) must_== Seq("visually-hidden" -> "gallery")) and
        (h1s(large(binaryRound, middle, module = "byrate")) must_== Seq("visually-hidden" -> "byrate")) and
        (h1s(contestFile(middle)) must_== Seq("visually-hidden" -> s"Image ${pageIdAt(middle)}.jpg"))
    }
  }
}
