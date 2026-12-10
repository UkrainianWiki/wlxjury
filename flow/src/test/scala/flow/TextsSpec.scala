package flow

import org.specs2.mutable.Specification

class TextsSpec extends Specification {

  private def real = new Texts(Texts.parse(Fixtures.read("conf/messages.en")))

  "Texts.parse" should {
    "read both ways a line is written, and an apostrophe written twice" in {
      Texts.parse("a = B\nb=C''s\n# x = y\n\nnot a line") must_== Map("a" -> "B", "b" -> "C's")
    }
  }

  "a text" should {
    "have N for the round's number" in {
      new Texts(Map("edit.round.n" -> "Edit round {0}"))("edit.round.n") must_== "Edit round N"
    }
    "be N for a choice of counts, as the pilot had it" in {
      real("round.info.files.dq") must_== "N"
    }
    "be the pilot's words for Back, which has no key" in {
      new Texts(Map.empty)("back") must_== "Back to … (the page that opened this one)"
    }
    "be a missing key's words in brackets, the dots as spaces" in {
      new Texts(Map.empty)("round.tab.files") must_== "(round tab files)"
    }
    "be a label's own words when it has them" in {
      val texts = new Texts(Map("edit" -> "Edit"))
      texts.of(Label("edit")) must_== "Edit"
      texts.of(Label("edit", text = Some("Edit the files"))) must_== "Edit the files"
    }
  }

  "Texts.plain" should {
    "drop the round's number, the dots and the case" in {
      Texts.plain("Edit round N…") must_== "edit round"
      Texts.plain("Back to the round's statistics") must_== "back to the round s statistics"
    }
  }
}
