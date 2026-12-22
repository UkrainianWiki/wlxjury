package views
package texts

import org.jsoup.Jsoup
import org.specs2.mutable.Specification
import play.api.i18n.Messages
import play.api.i18n.Messages.{UrlMessageSource, parse}

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters._

/** The tool's help links into the user guide (docs/plans/2026-11-26-help-links-and-guide-split.md
  * §4.2): every topic of [[HelpLinks]] points at a page of docs/user and an explicit `<a id>` in it
  * (never a heading's slug, which changes with its words), a field's topic at the paragraph that names
  * its label (the help-link principle, docs/ui/practices.md §4.4), has its link text in all four
  * languages, and is placed in a template; the templates name only the table's topics; a link is pinned
  * to the build's release tag, a snapshot's to master; and the link opens in a new tab with its mark and
  * says, for screen readers, that the guide is in English.
  */
class HelpLinksSpec extends Specification {
  sequential

  private val userDocs = Paths.get("docs", "user")
  private val langs = Seq("en", "fr", "ru", "uk")

  private def read(p: Path): String = new String(Files.readAllBytes(p), UTF_8)

  /** A page's explicit ids (`<a id="…">`). */
  private def ids(page: String): Set[String] =
    """<a id="([^"]+)"></a>""".r.findAllMatchIn(read(userDocs.resolve(page))).map(_.group(1)).toSet

  private val IdTag = """<a id="[^"]+"></a>""".r

  /** The guide's words for a topic: after its id (and any ids beside it, and a heading right after them), up to the
    * next id or heading.
    */
  private def paragraph(page: String, anchor: String): String = {
    val text = read(userDocs.resolve(page))
    val tag = s"""<a id="$anchor"></a>"""
    val at = text.indexOf(tag)
    if (at < 0) ""
    else {
      val rest = text.substring(at + tag.length).replaceFirst("""^(?:\s*<a id="[^"]+"></a>)*\s*""", "")
      val lines = rest.linesIterator.toSeq
      val body = if (lines.headOption.exists(_.startsWith("#"))) lines.drop(1) else lines
      body.indexWhere(l => l.trim.startsWith("#") || IdTag.findFirstIn(l).isDefined) match {
        case -1 => body.mkString("\n")
        case i  =>
          val last = body(i)
          val before = if (last.trim.startsWith("#")) ""
          else IdTag.findFirstMatchIn(last).fold(last)(m => last.substring(0, m.start))
          (body.take(i) :+ before).mkString("\n")
      }
    }
  }

  private lazy val messages: Map[String, Map[String, String]] = langs.map { l =>
    l -> (parse(UrlMessageSource(Paths.get(s"conf/messages.$l").toUri.toURL), s"messages.$l") match {
      case Right(m) => m
      case Left(e)  => throw e
    })
  }.toMap

  /** Every `helpLink("…")` / `helpSection("…")` key in the templates, and a field's help with its
    * link (`withHelp(text, "…")`, editRound and imageFiltering), with its file.
    */
  private lazy val placed: Seq[(String, String)] = {
    val Call = """(?:help(?:Link|Section)\(|withHelp\([^
]*?,\s*|Symbol\("_helpTopic"\)\s*->\s*|helpTopic\s*=\s*Some\()"([^"]*)"(?:\))?""".r
    Files.walk(Paths.get("app", "views")).iterator().asScala.toSeq
      .filter(_.toString.endsWith(".scala.html"))
      .filterNot(p => Set("helpLink.scala.html", "helpSection.scala.html").contains(p.getFileName.toString))
      .flatMap(p => Call.findAllMatchIn(read(p)).map(m => m.group(1) -> p.toString))
  }

  "the help topics" should {
    "point at a page of docs/user and an explicit id in it" in {
      val problems = HelpLinks.topics.toSeq.sortBy(_._1).flatMap { case (key, t) =>
        if (!Files.isRegularFile(userDocs.resolve(t.page))) Seq(s"$key: no docs/user/${t.page}")
        else if (t.anchor.nonEmpty && !ids(t.page).contains(t.anchor))
          Seq(s"$key: no <a id=\"${t.anchor}\"> in ${t.page}")
        else Nil
      }
      (HelpLinks.topics.size must be_>=(100)) and (problems must beEmpty)
    }

    "for a field, point at the paragraph that names its label" in {
      // the label as the form shows it (messages.en, a pattern: '' is '), a trailing "(optional)" left out
      // (Track label (optional) is explained as **Track label**); bold in the guide, also as a run-in heading
      // ("**Also add these files to the contest's files.**")
      val problems = HelpLinks.topics.toSeq.sortBy(_._1).flatMap { case (key, t) =>
        t.label.toSeq.flatMap { labelKey =>
          messages("en").get(labelKey) match {
            case None          => Seq(s"$key: no message $labelKey")
            case Some(pattern) =>
              val label = pattern.replace("''", "'").replaceAll("""\s*\(optional\)\s*$""", "")
              val words = paragraph(t.page, t.anchor).replaceAll("""\s+""", " ")
              if (words.contains(s"**$label**") || words.contains(s"**$label.**")) Nil
              else Seq(s"$key: no **$label** after ${t.page}#${t.anchor}")
          }
        }
      }
      (HelpLinks.topics.values.count(_.label.isDefined) must be_>=(40)) and (problems must beEmpty)
    }

    "check the paragraph after the id, not the whole page" in {
      // the anchor's own words: Vote type is after #a-rating-type, Jurors per file only before it
      (paragraph("round-jurors.md", "a-rating-type") must contain("**Vote type**")) and
        (paragraph("round-jurors.md", "a-rating-type") must not(contain("**Jurors per file**"))) and
        // a heading right after the id is skipped, the next one ends it
        (paragraph("rounds.md", "a-start-stop") must contain("**Active**")) and
        (paragraph("rounds.md", "a-start-stop") must not(contain("What jurors see")))
    }

    "give Jurors and voting, and its files for each juror, their own paragraphs of A round's jurors" in {
      (HelpLinks.topics.get("jurors-and-voting") must beSome(HelpTopic("round-jurors.md", "a-jurors-and-voting"))) and
        (HelpLinks.topics.get("files-for-each-juror") must beSome(
          HelpTopic("round-jurors.md", "a-files-for-each-juror"))) and
        // the page's name and the line's heading, as the tool shows them (round.tab.jurors, round.jurors.section.share)
        (paragraph("round-jurors.md", "a-jurors-and-voting") must contain("**Jurors and voting**")) and
        (paragraph("round-jurors.md", "a-files-for-each-juror") must contain("**Files for each juror**"))
    }

    "have their link texts, and the words about the guide's language, in every language" in {
      val keys = HelpLinks.topics.keys.toSeq.map(HelpLinks.messageKey) :+ HelpLinks.EnglishKey
      val missing = for {
        l <- langs
        k <- keys
        if !messages(l).get(k).exists(_.trim.nonEmpty)
      } yield s"$l: $k"
      (messages("en")(HelpLinks.messageKey("guide")) === "Help") and (missing must beEmpty)
    }

    "give a round's header and menu its section, with the organizers' note inside it, and keep the setup's steps" in {
      // the header's help icon after the round's name (design D, step 3): one section for admins and organizers, whose
      // note (o-round-menu) is part of it, before the next heading; the setup's steps stay a topic of their own, on the
      // header's state line while a round is set up
      val text = read(userDocs.resolve("rounds.md"))
      val (section, note) = (text.indexOf("""<a id="a-round-menu"></a>"""), text.indexOf("""<a id="o-round-menu"></a>"""))
      val between = if (section >= 0 && note > section) text.substring(section, note) else ""
      (HelpLinks.topics.get("round-menu") must beSome(HelpTopic("rounds.md", "a-round-menu"))) and
        (between must contain("## A round's header and menu")) and
        (between.linesIterator.count(_.startsWith("## ")) === 1) and
        (HelpLinks.topics.get("setup-steps") must beSome(HelpTopic("round-create.md", "a-setup-steps")))
    }

    "be placed in the templates, which name no other topic" in {
      val unknown = placed.filterNot(p => HelpLinks.topics.contains(p._1))
      val unplaced = HelpLinks.topics.keySet -- placed.map(_._1)
      (placed.size must be_>=(HelpLinks.topics.size)) and (unknown must beEmpty) and (unplaced must beEmpty)
    }
  }

  "a help link's URL" should {
    "be the page at its id as of a release's tag" in {
      (HelpLinks.url("tracks", "26.11.17.1") must beSome(
        "https://github.com/UkrainianWiki/wlxjury/blob/26.11.17.1/docs/user/tracks.md#a-track-label")) and
        (HelpLinks.url("guide", "26.12") must beSome(
          "https://github.com/UkrainianWiki/wlxjury/blob/26.12/docs/user/juror-guide.md")) and
        (HelpLinks.url("no-such-topic") must beNone)
    }

    "take the release tag from the build's version, and master for a snapshot or none" in {
      (Guide.versionOf("""{"version":"26.11.17.1"}""") must beSome("26.11.17.1")) and
        (Guide.versionOf("""{"version":"26.12"}""") must beSome("26.12")) and
        (Guide.versionOf("""{"version":"26.11.18-SNAPSHOT"}""") must beNone) and
        (Guide.versionOf("{}") must beNone) and
        (HelpLinks.url("statistics",
          Guide.versionOf("""{"version":"26.11.18-SNAPSHOT"}""").getOrElse(Guide.Fallback)) must
          beSome("https://github.com/UkrainianWiki/wlxjury/blob/master/docs/user/statistics.md#o-statistics"))
    }
  }

  "a help link" should {
    implicit val messagesEn: Messages = LargeViewRenders.realMessages

    "open in a new tab, marked as leaving the tool, saying that the guide is in English" in {
      val doc = Jsoup.parseBodyFragment(views.html.snippets.helpLink("score-rule").body)
      val a = doc.selectFirst("a.help-link")
      (a.attr("href") === HelpLinks.url("score-rule").get) and
        (a.attr("data-help-topic") === "score-rule") and
        (ExternalLinksCheck.newTab(a) must beTrue) and
        (ExternalLinksCheck.marked(a) must beTrue) and
        (a.select("i.bi-question-circle[aria-hidden=true]").size === 1) and
        (a.attr("data-tooltip") === "More about the file score") and
        (ExternalLinksCheck.ownText(a) === "More about the file score (guide in English)") and
        // the word joiner that keeps it with the text before it (2026-12-02) just before it, outside it and hidden
        // from screen readers: the link's text and name start with its words
        (a.text must not(contain("\u2060"))) and
        (a.previousElementSibling.is("span.wlx-help-joiner[aria-hidden=true]") must beTrue) and
        (a.previousElementSibling.text === "\u2060") and
        (a.select(".visually-hidden .visually-hidden").asScala.map(_.text).toSeq === Seq("(guide in English)",
          "(opens in a new tab)"))
    }

    "start with its word joiner, no white space before it (a space there is where browsers break, 2026-12-03)" in {
      views.html.snippets.helpLink("tracks").body must startWith("<span class=\"wlx-help-joiner\"")
    }

    "render nothing for a topic not in the table" in {
      views.html.snippets.helpLink("no-such-topic").body.trim must beEmpty
    }
  }
}
