package flow

import Fixtures._
import org.specs2.mutable.Specification

import java.nio.file.Paths

class StatsSpec extends Specification {

  private val texts = new Texts(Texts.parse(read("conf/messages.en")))
  private val scan = ViewScan.scan(Paths.get("web/app/views"))

  private def stats(model: FlowModel) =
    Stats.of(model, texts, Rules.check(model, texts) ++ ViewScan.check(model, scan))

  private val today = stats(models.AsBuilt.model)
  private val d = stats(models.DesignD.model)

  "the counts" should {
    "be the pilot's for today's pages, with the two buttons of the phases it left out and Jurors and voting's sections" in {
      // Jurors and voting (docs/plans/2026-12-04-jurors-and-voting.md, part 1): the texts' Save and Pause/Resume, the
      // table's and the actions row's four links and the rating's link to the round form; then (task 3) the round
      // form's Jurors panel gone (four links and Pause/Resume) for one line to the page, and a link to it on Rounds and
      // Statistics; Round info's Add juror… replaced by its Rating group's own link (to the round form, the About
      // group's now to the page). Part 2 (task 5): the add, reassign and jurors per file pages gone, their buttons and
      // their choices the page's sections' (its busiest page now). Task 6: Statistics' four links of the jury's changes
      // gone (Add juror…, Change…, Resume and give a fair share…, Reassign files…). Part 3, task 7: the rating's two
      // buttons, the round form's Re-apply and the jurors form's Distribute (no new route). Task 8: the Rating section's
      // Save (a new route), two rows of the model (the rating's, and a rated round's file score's), and its criteria's
      // catalogue link, for the rating's link to the round form; the round form's line to the section for its criteria's
      // catalogue link; Round info's Rating link to the section (the filter only, no origin). Design D, step 3, task 4:
      // Statistics' eight rows out (Round info, Edit round, Jurors and voting, Round files and the setup line's four
      // links), the round's menu in (on Statistics so far: its four links, File rules counted for its two pages, and
      // the header's three buttons, on routes the model has). Task 5: the round form's four rows out (Round info, Round
      // files and its step bar's two links), the menu on the form too (its links and buttons counted once). Task 6: the
      // review page's five rows out (its step bar's two links, the next-step box's Edit round N, Open the round's
      // statistics, Round info) and Jurors and voting's four (its step bar's two links, Round files, Rounds), the menu
      // on both (its links and buttons counted once). Task 8 (part 2, the menu on the pages of a tab): Round info's nine
      // rows out (Statistics twice, Matching files twice, Edit round N and its setup line's four links), Disqualified
      // files' five (its setup line's four links and its Back), the list's Matching files. Step 4, part 2 (Disqualified
      // files a tab of Matching files): the page and its template out, with its three buttons (its own Stop, Disqualify,
      // Requalify); on Matching files the two buttons in, its count of conflicts a reload of its own (a Stay, no longer a
      // link) and its "Why they were disqualified" out. Part 3 (a list's lines a tab of Matching files): the page and its
      // template out, its Back to the preview and its tabs on Matching files' lines tab; Matching files' link to the list
      // a reload of its own (a Stay). Task 7: the source line a link to Matching files on the Rounds page, Round info and a
      // preview (three links in; the round form's had one), root's repair of the round's file list a button of Matching
      // files (an action of RoundActions; Round info's, unmodelled, before). The final fix wave: a preview's proposed source
      // line a row of its own (it passes the preview's origin; W1, W9). Part 2 of docs/plans/2026-12-06-disqualify-open-round.md:
      // the Disqualified tab's "Requalify the N files whose conflict has ended" (Requalify's action, another selection: no
      // action more) and its two pagers (a reload of its own, a Stay). The round's frame (part A of
      // docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, task A1): the bar of rounds a reload of each of the four
      // tabs (a Stay each, four in). Design D's step 5 (task B2 of the same plan): the round form and Round info one page,
      // File rules (two pages and views one); the form's Cancel, Round info's seven Edit links and lock-reason links (its
      // content an organizer's only), its bar of rounds and previous rounds one row, and the Rounds page's Round info
      // button out. Task B3: its sections (the form's pointers to Jurors and voting's texts and rating, its jurors per
      // file's link, its two more links to Edit source and filters out; the source line and the read rows' rounds an
      // organizer's too; the disqualified files' and conflicts' links one each for both viewers). Task B5: the source edit
      // page out (its page, its view, its Preview the change and Cancel), its form File rules' Which files (Preview the
      // change there, with the conflicts' own Save and "Give out the files": three buttons in), its link beside File rules'
      // source out. Design D's step 6 (task C1 of the same plan): the Rounds row's three icon links (Statistics, File rules,
      // Jurors and voting) out; its name (four rows, one per page it leads to), the button of its menu of tabs (a Stay)
      // and the menu's four links in; its fix round: the Job column's "Matching files: N" text, its link out; its clean-up
      // (task C3, D2): Matching files' "Edit source and filters…" out
      (today.pages, today.views, today.controls, today.links, today.buttons, today.actions) must_== ((7, 7, 95, 41, 31,
        18))
      // task 4 of step 3: Statistics' Edit round and its setup line's Edit round N, which named the page, out; task 6:
      // the review page's step 1 link and its box's Edit round N; task 8: Round info's Edit round N and its setup line's
      // out (Disqualified files still takes an origin, with no Back: its fix round 1; not counted as a page with a Back
      // to the page that opened it since the final fix wave). Step 4, part 2: the links to Disqualified files, which named
      // the page they were on, lead to Matching files' Disqualified tab with the filter only, and the page's own links
      // (its menu's File rules) are gone with it. Part 3: a preview's link to its proposed list's lines and the lines tab's
      // Back to the preview pass the preview's own origin (two in); task 7: root's repair posts this page as its origin;
      // the final fix wave: a preview's proposed source line passes the preview's origin too. Design D's step 5, task B2:
      // File rules takes no origin and has no Back (question B7): the round form out of the pages with a Back; the menu's
      // File rules item carries the filter only, and Round info's links that named it as the way back are gone
      // Task B3: File rules' two more links to Edit source and filters gone with the read files section of a round given out
      // Task B5: the source edit page out (a page with a Back); Matching files' and a preview's "Edit source and filters…"
      // lead to File rules' Which files with the filter only
      (today.originPages, today.originLinks) must_== ((2, 10))
      // task 6: Jurors and voting's four rows out, the menu's three links and three buttons in; the round's frame: its
      // bar of rounds in
      (today.busiest, today.busiestPage) must_== ((21, "Jurors and voting"))
      // flow/src/test/resources/flow/round-pages.findings.tsv: among them 9 of the rule O1, buttons the pages show
      // where they would not be done (task 6: Statistics' Pause/Resume follows flow.RoundActions, its O1 gone with
      // the D1 and three N1 of its links of the jury's changes), and none of O2 since task 8 (the Rating section's Save)
      // Design D, step 3, task 4 (the menu on Statistics): B2 and D1 of Statistics gone; B1, three N1 and N3 of its
      // tabs come, until the tabs' pages carry the menu and their names (tasks 5 and 6, step 5). Task 5 (the menu on the
      // round form, named File rules as its tab): B2 of the review page (from Round files) and the N1 of Statistics'
      // File rules gone; eight N1 of the links that still name the form "Edit round N" or "Which files" (Rounds, Round
      // info, the conflicts page, the review page, Jurors and voting), the N1 of the form's Matching files and the D1
      // of its Jurors and voting tab and its line to the texts' section (round-form-texts-link; the rating's line is a
      // variant of its own, apart) come. Task 6, commit A: the File rules tab names the page it is on (from=), as the
      // links it replaced did: B1 of Statistics' tab gone. Task 6 (the menu on the review page, named Matching files as
      // its tab and taking the filter, and on Jurors and voting): ten gone (B1 and N1 of Jurors and voting's Which
      // files, B2 of it from the form's Change…, D1 of its two links to the review page, D1 of the review page's two
      // links to the form, F1 of the review page's links taking no filter, N1 of its Edit round N and Which files, N1 of
      // the form's and Statistics' Matching files tabs); fifteen come: nine F1 of links into the review page, or out of
      // it, without the filter (it takes one now), five N1 of links that still say "Check the files" and the N1 of an
      // organizer's File rules tab there (Round info). Part 1's fix wave: one gone, N2 of the form's Back, named "Back to
      // File rules" now (round.back.form). Part 2, task 8 (the menu on Round info, Disqualified files, a list's lines, the
      // source edit and a preview): twenty-three gone (the D1, F1 and N1 of Round info's and Disqualified files' links
      // that said "Check the files", "Edit round N", "Matching files" and "Statistics"; B2 of Jurors and voting from their
      // "Next: jurors and voting" and of the list from File rules; B1 of a preview's conflicts link, the page having no
      // Back now; N3 of Statistics, moved), twenty come: the B1 of File rules from a page no origin names (four, the
      // filter only), eleven B2 of a tab's page opened from a page of a tab that its menu does not link back to, N1 of an
      // organizer's File rules (Round info) on three of them, N3 of File rules (on Round info now, wider). Its fix round
      // 1: Disqualified files takes the origin it reads (B1: it has no Back), so the B1 of a preview's conflicts link is
      // back for the B2; File rules passes on another page from the four pages no origin names, its four B1 now saying
      // that the form's Back skips the page instead of going to Rounds. Step 4, task 1 (B2 asks a link back for every
      // viewer and phase a link in is shown in, and names those left without one): three B2 come, an admin's from Round
      // info to Matching files, Statistics and Disqualified files, where only an organizer's File rules leads back. Step
      // 4, task 3 (every address of Matching files carries the Rounds page's filter): three F1 gone, the Rounds page's
      // "Check the files" and "Matching files" and the page's own lineage links to the statistics ("Round N"). Step 4,
      // task 4 (Disqualified files a tab of Matching files, its buttons as flow.RoundActions offers them): nineteen gone
      // (the eight O1 of Disqualify and Requalify shown where refused; the page's two B1, its B2 from a preview and from
      // Round info (Round info's to Matching files says it now) and Jurors and voting's B2 from it; the N1 of its File
      // rules, of the review page's "Why they were disqualified", and the three N1 of the links that named the page,
      // reworded), six come: five N1 of the links to the tab that still name the old page or its section ("Conflicts of
      // interest of this round", "The round's conflicts of interest", "Disqualified files and conflicts of interest" on
      // the round form, Round info, a preview, Rounds and Statistics) and N3 of File rules, reworded without the page.
      // Its fix round: those five N1 gone, the links named for the page they open ("Matching files: …"). Step 4, task 6
      // (a list's lines a tab of Matching files): seven gone (the page's two B1, the B2 of Round info, Jurors and voting
      // and Statistics opened from it, its F1, its N1 of File rules; N3 reworded without it), three come: B1 of the tab's
      // Back to the preview, which passes the preview's own origin; D1 of Matching files' two links to a preview (its
      // latest change's and a proposed list's Back, shown together for the same preview on that tab); F1 of the round form's source line, which takes no
      // filter until task 7. Task 7: that F1 gone (the source line carries the filter). Task 8 (the rulings): the D1 gone
      // (on a proposed list's lines tab the head's latest-change line about that preview has no link, so "Back to the
      // preview" is a use of its own, a variant), the B1 of "Back to the preview" accepted (a side page of the preview)
      // The round's frame (part A of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, task A2, question A7): the
      // two B2 of a preview (Jurors and voting and Statistics opened from it) accepted. Design D's step 5, task B2 (File
      // rules one page at one address, no origin, no Cancel): twelve gone (A1 of Round info's Edit to Jurors and voting;
      // B1 of File rules opened from a preview and from the source edit with their origin; B2 of Round info opened from a
      // preview, and of Jurors and voting, Matching files and Statistics opened from Round info; N1 of "File rules"
      // opening Round info on a preview, Matching files and Statistics, and of the Rounds page's "Info on round N"; N3 of
      // "File rules" naming two pages), the round form's D1 (two), F1 (two) and T1 now File rules'; one comes, accepted:
      // B2 of File rules opened from a preview, which has no Back now (question A7's reason, as Jurors and voting's and
      // Statistics')
      // Task B3: seven gone (D1 of File rules' two links to Jurors and voting and three to Edit source and filters; F1 of
      // Add round's and File rules' wait box link and of File rules' lineage links), the two T1 of the wait box's new tab
      // accepted (the form's typed values stay: the plan's part 1)
      // Task B5: four gone with the source edit page (B1 of a preview's "Edit source and filters…" with its own origin; B2
      // of Jurors and voting and Statistics opened from the page; O1 of its "Preview the change" shown while the round is
      // held by its job); B2 of File rules opened from a preview accepted on the preview's own link too (question B7)
      // Task C1 (the Rounds row): five gone (D1 of its two links to File rules, F1 of root's Release without the filter,
      // N1 of "Check the files" and of "Edit round N" twice), three come, accepted: D1 of its next step's button beside
      // the menu's tab of the same page (Matching files, File rules, Jurors and voting; design D §9, 1)
      // Task C3 (the clean-up): finding 16, D1 of Matching files' "Next: jurors and voting" beside the menu's tab,
      // accepted with design D's reason
      // The ways back (fix/round-ways-back): both gone, F1 of Statistics' lineage links (they carry the filter now) and
      // N2 of a preview's way back (named "Back to Preview of a file change", the page's name, now)
      (today.findings, today.accepted) must_== ((0, 10))
    }
    "be the pilot's for design D, with the same two buttons" in {
      // part 3 of the jurors and voting plan: the Rating section's Save on Jurors and voting; design D step 4, task 7:
      // root's repair of the round's file list on Matching files, as built; design D step 5 (task B1 of
      // docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): File rules without the criteria catalogue's link, the
      // criteria being on Jurors and voting's Rating section
      // task B5 of the same plan (questions B1 and B2): the conflicts' own Save and "Give out the files" on File rules;
      // task C1 (questions C1 to C3): the Rounds row's name to its current step or Statistics (four rows for one), its two
      // links to Jurors and voting and File rules for the menu of its four tabs and its button; its next step's button
      // beside the menu's tab of the same page, three D1 accepted (§9, 1)
      (d.pages, d.views, d.controls) must_== ((3, 7, 59))
      (d.busiest, d.busiestPage) must_== ((13, "Jurors and voting"))
      (d.findings, d.accepted) must_== ((0, 4))
    }
  }

  "a round menu" should {
    "have its links counted once among the links, and its button once among the buttons" in {
      (d.links, d.buttons, d.actions) must_== ((24, 25, 18))
      val menu = small.menu.get
      val none = Stats.of(small.copy(menu = None), Fixtures.texts, Nil)
      val all = Stats.of(small, Fixtures.texts, Nil)
      (all.links - none.links, all.buttons - none.buttons, all.controls - none.controls) must_==
        ((menu.items.size, menu.buttons.size, menu.items.size + menu.buttons.size))
      all.actions must_== none.actions + 1
    }
  }

  "the clicks" should {
    "count a button's first click on its page, and a menu's button before its link (the Rounds row's menu of tabs)" in {
      // Rounds, its row's menu, Jurors and voting, Add juror…, its confirm (design D, step 6: one click more than the
      // row's Jurors and voting link before)
      (today.clicks.toMap.apply("Add a juror") must beSome(4)) and (d.clicks.toMap.apply("Add a juror") must beSome(4))
    }
    "take the fewest clicks where a page is reached first by a longer way (a link after a menu's button)" in {
      // Disqualify on Matching files: the round's source line opens it in one click; the row's menu, listed before it,
      // in two
      (today.clicks.toMap.apply("Disqualify files") must beSome(2)) and
        (d.clicks.toMap.apply("Disqualify files") must beSome(2))
    }
    "be none for a button the model lacks" in {
      Stats.of(small, Fixtures.texts, Nil).clicks.map(_._2).distinct must_== Seq(None)
    }
    "be for the pilot's eight tasks" in {
      Stats.tasks.map(_._3) must_== Seq("round-jurors-form", "round-form-save", "round-juror-pause",
        "round-juror-add-form",
        "round-juror-reassign-form", "round-quorum-form", "round-source-apply-submit", "coi-disqualify")
    }
  }

  "the comparison" should {
    "be the pilot's table for today's pages and design D, line for line" in {
      Stats.table(Seq(models.AsBuilt.model -> today, models.DesignD.model -> d)).split("\n").toSeq must_==
        read("flow/src/test/resources/flow/compare.md").split("\n").toSeq
    }
  }
}
