package flow

import org.specs2.mutable.Specification

class ModelsSpec extends Specification {

  private val texts = new Texts(Texts.parse(Fixtures.read("conf/messages.en")))

  "today's pages" should {
    "have no model error" in {
      Validation.errors(models.AsBuilt.model, texts) must beEmpty
    }
    "be the pilot's pages and controls, the two buttons of the phases it left out, and Jurors and voting's, less the round form's Jurors panel, the jury's three pages and Statistics' links to them" in {
      val pages = models.AsBuilt.model.pages.filterNot(_.external)
      pages.size must_== 11
      // task 3 of docs/plans/2026-12-04-jurors-and-voting.md: the panel's five rows out, one line to the page in; a
      // link to the page on Rounds and Statistics; Round info's Add juror… out, its Rating group's link in. Task 5: the
      // add, reassign and jurors per file pages out (10 rows), their choices, confirms and Cancels the page's (12 rows
      // for its 4 links). Task 6: Statistics' four links of the jury's changes out. Part 3, task 7: the rating's two
      // rows (the round form's Save with its read-only rating, the jurors form's Distribute with its rating)
      pages.map(_.controls.size).sum must_== 124
    }
  }

  "design D" should {
    "have no model error" in {
      Validation.errors(models.DesignD.model, texts) must beEmpty
    }
    "be 7 views of 3 pages" in {
      val pages = models.DesignD.model.pages.filterNot(_.external)
      pages.size must_== 7
      pages.map(p => p.partOf.getOrElse(p.id.id)).distinct.size must_== 3
    }
  }
}
