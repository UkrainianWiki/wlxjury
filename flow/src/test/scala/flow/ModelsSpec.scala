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
      // step 4, part 2: Disqualified files out (a tab of Matching files); part 3: a list's lines out (likewise)
      // design D, step 5, task B2: the round form and Round info one page, File rules; task B5: the source edit page out
      pages.size must_== 7
      // task 3 of docs/plans/2026-12-04-jurors-and-voting.md: the panel's five rows out, one line to the page in; a
      // link to the page on Rounds and Statistics; Round info's Add juror… out, its Rating group's link in. Task 5: the
      // add, reassign and jurors per file pages out (10 rows), their choices, confirms and Cancels the page's (12 rows
      // for its 4 links). Task 6: Statistics' four links of the jury's changes out. Part 3, task 7: the rating's two
      // rows (the round form's Re-apply and the jurors form's Distribute, each with the rating they write). Task 8: the
      // Rating section's Save (two rows) and its catalogue link for its link to the round form; the round form's line
      // to the section for its criteria's catalogue link. Design D, step 3, task 4: Statistics' eight rows of its links
      // to the round's other pages and of its setup line out, for the round's menu (RoundMenu, not a page's row). Task
      // 5: the round form's four (Round info, Round files, its step bar's two links). Task 6: the review page's five
      // (its step bar's two links, Edit round N, Open the round's statistics, Round info) and Jurors and voting's four
      // (its step bar's two links, Round files, Rounds). Part 2, task 8: Round info's nine, Disqualified files' five and
      // the list's Matching files (the menu on them). Step 4, part 2: Disqualified files' three buttons out; Matching
      // files' Disqualify and Requalify in, its "Why they were disqualified" out. Part 3, task 6: the list's page and its
      // two rows out, both on Matching files' lines tab; task 7: the source line on the Rounds page, Round info and a
      // preview, and root's repair on Matching files (four in); the final fix wave: a preview's proposed source line;
      // part 2 of docs/plans/2026-12-06-disqualify-open-round.md: the Disqualified tab's third button and its pagers;
      // the round's frame (part A of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, task A1): the bar of
      // rounds a row of each of the four tabs (four in); design D, step 5, task B2: File rules one page (the form's
      // Cancel and Round info's seven Edit and lock links, its two rows of its own rounds one, out) and the Rounds page's
      // Round info button out
      // task B3: File rules' sections (its pointers to Jurors and voting and its jurors per file's link, two of its links to
      // Edit source and filters out; an organizer's source line and the read rows' rounds in; the conflicts' links one
      // each); task B5: the source edit page's two (Preview the change, Cancel) and File rules' link to it out, File rules'
      // three section buttons of a round given out in (Preview the change, the conflicts' own Save, "Give out the files")
      // design D's step 6, task C1: the Rounds row's three icon links out; its name's four rows (one per page it leads
      // to), its menu's button and four links in; its fix round: the Job column's link to Matching files out; its clean-up
      // (task C3, D2): Matching files' "Edit source and filters…" out
      pages.map(_.controls.size).sum must_== 88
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
