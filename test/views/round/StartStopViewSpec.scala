package views
package round

import org.jsoup.Jsoup
import play.api.i18n.Messages
import play.api.mvc.{Call, Request}
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.AppSpec

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

/** The start/stop button of a round (rounds page) or the pause/resume button of a juror in a round
  * (round statistics, icon only; Q10 of the round editing review): its accessible name says what it
  * does; grey either way, the icon showing that action (play; stop for a round, pause for a juror).
  */
class StartStopViewSpec extends AppSpec {

  private implicit val request: Request[_] = FakeRequest("GET", "/admin/rounds").withCSRFToken
  // stub messages: a key renders as itself
  private implicit val messages: Messages = LargeViewRenders.messages(request)

  private val submit = () => Call("POST", "/admin/setround")

  private def button(active: Boolean, withText: Boolean, what: String) =
    Jsoup.parse(views.html.snippets.startStop(active, 7L, 3L, submit, withText, what).body).selectFirst("button")

  "the start/stop button" should {

    "be named by what it does, for a round and for a juror" in {
      for {
        (what, withText) <- Seq("round" -> true, "juror" -> false)
        active <- Seq(true, false)
      } yield {
        val b = button(active, withText, what)
        val action = if (active) "stop" else "start"
        (b.attr("aria-label") must_== s"$what.$action") and (b.attr("title") must_== s"$what.$action")
      }
    }

    "be grey in both variants, the state shown by the icon and the name, not by colour" in {
      for {
        (what, withText) <- Seq("round" -> true, "juror" -> false)
        active <- Seq(true, false)
      } yield {
        val b = button(active, withText, what)
        (b.hasClass("btn-outline-secondary") must beTrue) and
          (b.className must not(contain("danger"))) and (b.className must not(contain("success"))) and
          (b.select(if (!active) "i.bi-play-fill" else if (what == "juror") "i.bi-pause-fill" else "i.bi-stop-fill")
            .size must_== 1) and
          (b.select("i.bi").size must_== 1)
      }
    }

    "on the Rounds page, name the round, held by a job or not, and be as compact as the row's Actions [2026-12-02]" in {
      def named(active: Boolean, whenJobEnds: Boolean) =
        Jsoup.parse(
          views.html.snippets.startStop(active, 7L, 3L, submit, withText = !whenJobEnds, whenJobEnds = whenJobEnds,
            roundName = Some("Final"))(LargeViewRenders.realMessages, request).body)
          .selectFirst("button")
      val expected = Seq(
        (true, false) -> "Stop round Final", (false, false) -> "Start round Final",
        (true, true) -> "Stop round Final when its job ends", (false, true) -> "Start round Final when its job ends")
      foreach(expected) { case ((active, held), name) =>
        val b = named(active, held)
        (b.attr("aria-label") must_== name) and (b.attr("title") must_== name) and
          (b.hasClass("wlx-start-stop") must beTrue)
      } and {
        // a juror's, as before
        val juror = Jsoup.parse(views.html.snippets.startStop(true, 7L, 3L, submit, withText = false, what = "juror")(
          LargeViewRenders.realMessages, request).body)
          .selectFirst("button")
        juror.attr("aria-label") must_== "Pause the juror's voting"
      }
    }

    "have its names in every language" in {
      val keys = Seq("round.start", "round.stop", "juror.start", "juror.stop")
      for (lang <- Seq("en", "fr", "uk", "ru")) yield {
        val defined = new String(Files.readAllBytes(Paths.get(s"conf/messages.$lang")), UTF_8)
          .linesIterator.map(_.takeWhile(_ != '=').trim).toSet
        keys.filterNot(defined) aka s"keys missing in messages.$lang" must beEmpty
      }
    }
  }
}
