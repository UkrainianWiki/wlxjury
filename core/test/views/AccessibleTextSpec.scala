package views

import org.jsoup.Jsoup
import org.specs2.mutable.Specification
import testkit.ExamplesAtOnce
import views.AccessibleText.{glyphs, shown, spoken}

/** [[AccessibleText]]: what it reads of markup as a screen reader and the eye get it. No app. */
class AccessibleTextSpec extends Specification with ExamplesAtOnce {
  override protected def parallelReason: String = "pure: each example parses its own markup, no shared state"

  private def body(html: String) = Jsoup.parse(s"<body>$html</body>").body

  "spoken" should {
    "read the visually hidden words and leave out what is aria-hidden or hidden" in {
      spoken(body(
        """<span aria-hidden="true">✓ 2</span><span class="visually-hidden">2 approvals</span><span hidden>old</span>""")) ===
        "2 approvals"
    }

    "read an aria-label in place of the content, an empty one not" in {
      (spoken(
        body("""<a href="#" aria-label="Remove the filter">&times;</a> after""")) === "Remove the filter after") and
        (spoken(body("""<a href="#" aria-label=" ">Open</a>""")) === "Open")
    }

    "read aria-labelledby's elements before an aria-label, a hidden one too" in {
      spoken(body("""<span id="a" hidden>Votes</span><span id="b">of Juror 1</span>
                    |<div aria-labelledby="a b" aria-label="ignored">content</div>""".stripMargin)) ===
        "of Juror 1 Votes of Juror 1"
    }

    "keep block elements' words apart, as jsoup's text does" in {
      spoken(body("<div>one</div><div>two</div>two<br>three")) === "one two two three"
    }
  }

  "shown and glyphs" should {
    "read the marks drawn for the eye only and the icons by their glyph's name" in {
      val e = body("""<span aria-hidden="true"><i class="bi bi-check-lg x"></i> 2 <i class="bi bi-x-lg"></i> 1</span>
                     |<span>words</span>""".stripMargin)
      (shown(e) === "2 1") and (glyphs(e) === Seq("check-lg", "x-lg"))
    }
  }
}
