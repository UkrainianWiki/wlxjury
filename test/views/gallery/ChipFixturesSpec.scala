package views
package gallery

import controllers.{GalleryView, RoundList}
import org.jsoup.Jsoup
import org.specs2.mutable.Specification
import play.api.i18n.Messages
import play.api.mvc.{AnyContentAsEmpty, Request}
import play.twirl.api.Html

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.time.ZonedDateTime

/** The vote chip (snippets.voteChip) for javascript-test/chips.test.js: the page's template a voted tile's chip is
  * cloned from (snippets.chipTemplates) and the texts tile-votes.js reads (voteTexts), and the server's own renders of
  * the chips the test builds on a tile, which it compares with them (structure, classes, attributes, words); and a
  * juror's own binary gallery's tiles (snippets/galleryTile with tileOverlay), which javascript-test/tile-votes.test.js
  * votes on. Committed under javascript-test/fixtures/, as
  * [[views.large.LargeViewFixturesSpec]]'s, since Jest runs before the Scala tests; regenerated with
  * FIXTURES_UPDATE=true:
  * {{{
  * FIXTURES_UPDATE=true sbt "testOnly views.gallery.ChipFixturesSpec"
  * }}}
  */
class ChipFixturesSpec extends Specification {
  sequential

  private val file: Path = Paths.get("javascript-test", "fixtures", "chips.html")

  private val votedAt: ZonedDateTime = ZonedDateTime.parse("2026-11-12T14:05:00Z")

  private def render(): String = {
    implicit val req: Request[AnyContentAsEmpty.type] = LargeViewRenders.request("/gallery/round/2/user/7/page/1")
    implicit val msgs: Messages = LargeViewRenders.realMessages
    def sample(id: String, html: Html) = s"""<div id="server-$id">${html.body.trim}</div>"""
    // a juror's own binary gallery's first tiles (gallery.scala.html): selected, with two comments; unrated
    val list = RoundList(LargeViewRenders.binaryRound, LargeViewRenders.juror.getId, view = GalleryView.Gallery)
    val own = TileOptions.binary(LargeViewRenders.juror, list)
    val files = LargeViewRenders.files(rated = Map(0 -> 1), sizes = Map(0 -> (4000, 3000), 1 -> (3000, 4000))).take(2)
    val tiles = files.zip(Seq(2, 0)).zipWithIndex.map { case ((f, comments), i) =>
      html.snippets.galleryTile(TileFile.ofBinary(f, list, own, comments), i)(
        html.snippets.tileOverlay(f, list, own, comments)).body
    }
    Seq(
      s"""<div id="holder" ${html.voteTexts(5).body.trim}>""",
      html.snippets.chipTemplates().body,
      """<div class="wlx-tile"></div>""",
      """<div class="wlx-tiles" id="gallery-tiles">""",
      tiles.mkString("\n"),
      "</div>",
      "</div>",
      sample("vote-selected", html.snippets.voteChip(1)),
      sample("vote-rejected-time", html.snippets.voteChip(-1, Some(Some(votedAt)))),
      sample("vote-time-none", html.snippets.voteChip(0, Some(None)))
    ).mkString("\n")
  }

  /** As [[LargeViewFixturesSpec.normalize]]: lines without their indentation, no blank ones. */
  private def normalize(html: String): String =
    html.split("\r?\n").map(_.trim).filter(_.nonEmpty).mkString("", "\n", "\n")

  private val update: Boolean =
    sys.props.get("fixtures.update").contains("true") || sys.env.get("FIXTURES_UPDATE").contains("true")

  "the chips' fixture for Jest" should {
    "match a render of the templates and the server's chips" in {
      val rendered = normalize(render())
        .replaceAll("""(data-csrf-token=")[^"]*(")""", "$1fixture-csrf-token$2")
      if (update) {
        Files.createDirectories(file.getParent)
        Files.write(file, rendered.getBytes(UTF_8))
        ok
      } else {
        val committed =
          if (Files.exists(file)) Some(normalize(new String(Files.readAllBytes(file), UTF_8)))
          else None
        if (!committed.contains(rendered)) {
          val actual = Paths.get("target", "fixtures-actual", "chips.html")
          Files.createDirectories(actual.getParent)
          Files.write(actual, rendered.getBytes(UTF_8))
        }
        (committed must beSome(rendered)).updateMessage(_ =>
          s"$file is ${if (committed.isEmpty) "missing" else "stale"}: the chips render differently. Regenerate it " +
            "with FIXTURES_UPDATE=true sbt \"testOnly views.gallery.ChipFixturesSpec\", then run Jest (javascript-test) and commit it.")
      }
    }

    "have the vote chip's template, as a page where the juror votes on the tiles has it" in {
      val doc = Jsoup.parse(render())
      Seq("vote", "tally", "comments-link", "comments").map(n => doc.select(s"template#wlx-chip-$n-template").size) ===
        Seq(1, 0, 0, 0)
    }
  }
}
