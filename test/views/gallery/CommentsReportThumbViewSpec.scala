package views
package gallery

import controllers.{GalleryView, Pager, RateDistribution, RoundList}
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import play.api.i18n.Messages
import play.api.mvc.Request
import play.api.mvc.{Flash, RequestHeader}
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.AppSpec
import ua.org.wikimedia.wlx.jury.{Image, ImageWithRating, Vote}

import scala.jdk.CollectionConverters._

/** The comments report's thumbnails: a video's is its still thumbnail with the ▶ mark, as in
  * the other lists, inside the row's thumbnail link (hidden from screen readers: the title's
  * link names the file), never a `<video>`. No database or Play app.
  */
class CommentsReportThumbViewSpec extends AppSpec {

  private val juror = LargeViewRenders.juror
  private val round = LargeViewRenders.binaryRound

  private implicit val request: RequestHeader = FakeRequest("GET", "/comments/round/1/user/1/page/1").withCSRFToken
  private implicit val flash: Flash = Flash()
  private implicit val messages: Messages =
    LargeViewRenders.messages(request.asInstanceOf[Request[_]])

  private def file(pageId: Long, title: String, url: String) =
    ImageWithRating(Image(pageId = pageId, title = title, url = Some(url), width = 1920, height = 1080),
      votes = Seq(Vote(pageId, juror.getId, round.getId, 1)))

  "the comments report" should {
    "show a video as its still thumbnail with a play mark, and an image without one" in {
      val files = Seq(
        file(401L, "File:Image 401.jpg", "https://upload.wikimedia.org/wikipedia/commons/a/ab/Image_401.jpg"),
        file(402L, "File:Video 402.webm", "https://upload.wikimedia.org/wikipedia/commons/c/cd/Video_402.webm"))
      val doc = Jsoup.parse(contentAsString(views.html.commentsReport(juror,
        RoundList(round, juror.getId, view = GalleryView.Comments), files, Pager(1, files.size), Nil, None,
        new RateDistribution(Map.empty), Map.empty, Map.empty, commentTotal = 0)))
      val image = doc.selectFirst("article[data-page-id=401] a[aria-hidden=true]")
      val video = doc.selectFirst("article[data-page-id=402] a[aria-hidden=true]")
      def thumb(link: Element) = {
        val imgs = link.select("img")
        (imgs.size must_== 1) and (imgs.first.hasAttr("alt") must beTrue) and (imgs.first.attr("alt") must_== "")
      }
      (doc.select("video").size must_== 0) and
        thumb(video) and thumb(image) and
        (video.selectFirst("img").attr("src") must
          beMatching(raw"/wikipedia/commons/thumb/c/cd/Video_402\.webm/\d+px--Video_402\.webm\.jpg")) and
        (video.select(".wlx-video-mark[aria-hidden=true]").size must_== 1) and
        (image.select(".wlx-video-mark").size must_== 0)
    }

    "mark each row by its page id, no id equal to it, and name the last-viewed mark's label (file-anchor.js)" in {
      val files = Seq(
        file(405L, "File:Image 405.jpg", "https://upload.wikimedia.org/wikipedia/commons/a/ab/Image_405.jpg"),
        file(406L, "File:Image 406.jpg", "https://upload.wikimedia.org/wikipedia/commons/a/ab/Image_406.jpg"))
      val doc = Jsoup.parse(contentAsString(views.html.commentsReport(juror,
        RoundList(round, juror.getId, view = GalleryView.Comments), files, Pager(1, files.size), Nil, None,
        new RateDistribution(Map.empty), Map.empty, Map.empty, commentTotal = 0)))
      val rows = doc.select("article.wlx-comments-row")
      (rows.eachAttr("data-page-id").asScala.toSeq must_== Seq("405", "406")) and
        (rows.eachAttr("data-file-anchor").asScala.toSeq must_== Seq("405", "406")) and
        (doc.getElementById("405") must beNull) and (doc.getElementById("406") must beNull) and
        (doc.selectFirst(".wlx-comments-report").attr("data-last-viewed-text") must_== "last.viewed") // the key: the stub messages
    }

    "size the thumbnail as main.css shows it: 200 px beside the text, a phone's column at most 240 px high" in {
      val files =
        Seq(file(404L, "File:Image 404.jpg", "https://upload.wikimedia.org/wikipedia/commons/a/ab/Image_404.jpg"))
      val doc = Jsoup.parse(contentAsString(views.html.commentsReport(juror,
        RoundList(round, juror.getId, view = GalleryView.Comments), files, Pager(1, files.size), Nil, None,
        new RateDistribution(Map.empty), Map.empty, Map.empty, commentTotal = 0)))
      // 1920 x 1080: 200 x 112 beside the text, 426 x 240 above it on a phone
      doc.selectFirst("article[data-page-id=404] img").attr("sizes") must_== "(max-width: 575.98px) 426px, 200px"
    }

    "load gallery-tiles.js, which greys a thumbnail that fails to load" in {
      val files =
        Seq(file(403L, "File:Image 403.jpg", "https://upload.wikimedia.org/wikipedia/commons/a/ab/Image_403.jpg"))
      val doc = Jsoup.parse(contentAsString(views.html.commentsReport(juror,
        RoundList(round, juror.getId, view = GalleryView.Comments), files, Pager(1, files.size), Nil, None,
        new RateDistribution(Map.empty), Map.empty, Map.empty, commentTotal = 0)))
      doc.select("head script[src*=gallery-tiles.js]").size must_== 1
    }
  }
}
