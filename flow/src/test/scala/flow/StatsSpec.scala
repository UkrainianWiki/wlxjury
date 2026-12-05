package flow

import java.nio.file.Paths

import org.specs2.mutable.Specification
import Fixtures._

class StatsSpec extends Specification {

  private val texts = new Texts(Texts.parse(read("conf/messages.en")))
  private val scan  = ViewScan.scan(Paths.get("app/views"))

  private def stats(model: FlowModel) =
    Stats.of(model, texts, Rules.check(model, texts) ++ ViewScan.check(model, scan))

  private val today = stats(models.AsBuilt.model)
  private val d     = stats(models.DesignD.model)

  "the counts" should {
    "be the pilot's for today's pages, with the two buttons of the phases it left out and Jurors and voting's sections" in {
      // Jurors and voting (docs/plans/2026-12-04-jurors-and-voting.md, part 1): the texts' Save and Pause/Resume, the
      // table's and the actions row's four links and the rating's link to the round form; then (task 3) the round
      // form's Jurors panel gone (four links and Pause/Resume) for one line to the page, and a link to it on Rounds and
      // Statistics; Round info's Add juror… replaced by its Rating group's own link (to the round form, the About
      // group's now to the page). Part 2 (task 5): the add, reassign and jurors per file pages gone, their buttons and
      // their choices the page's sections' (its busiest page now). Task 6: Statistics' four links of the jury's changes
      // gone (Add juror…, Change…, Resume and give a fair share…, Reassign files…). Part 3, task 7: the rating's two
      // buttons, the round form's Save and the jurors form's Distribute (no new route)
      (today.pages, today.views, today.controls, today.links, today.buttons, today.actions) must_== ((11, 11, 124, 83, 23, 16))
      (today.originPages, today.originLinks) must_== ((5, 32))
      (today.busiest, today.busiestPage) must_== ((17, "Jurors and voting"))
      // flow/src/test/resources/flow/round-pages.findings.tsv: among them 12 of the rule O1, buttons the pages show
      // where they would not be done (task 6: Statistics' Pause/Resume follows flow.RoundActions, its O1 gone with
      // the D1 and three N1 of its links of the jury's changes; part 3, task 7: three of the round form's Save with its
      // read-only rating, held by a job, frozen, and before the files are found)
      (today.findings, today.accepted) must_== ((48, 0))
    }
    "be the pilot's for design D, with the same two buttons" in {
      // part 3 of the jurors and voting plan: the rating's two rows on Jurors and voting (step 3's Distribute, the
      // Rating section's Save)
      (d.pages, d.views, d.controls) must_== ((3, 7, 52))
      (d.busiest, d.busiestPage) must_== ((13, "Jurors and voting"))
      (d.findings, d.accepted) must_== ((0, 1))
    }
  }

  "a round menu" should {
    "have its links counted once among the links, and its button once among the buttons" in {
      (d.links, d.buttons, d.actions) must_== ((20, 23, 17))
      val menu = small.menu.get
      val none = Stats.of(small.copy(menu = None), Fixtures.texts, Nil)
      val all  = Stats.of(small, Fixtures.texts, Nil)
      (all.links - none.links, all.buttons - none.buttons, all.controls - none.controls) must_==
        ((menu.items.size, menu.buttons.size, menu.items.size + menu.buttons.size))
      all.actions must_== none.actions + 1
    }
  }

  "the clicks" should {
    "count a button's first click on its page" in {
      today.clicks.toMap.apply("Add a juror") must beSome(3)
      d.clicks.toMap.apply("Add a juror") must beSome(3)
    }
    "be none for a button the model lacks" in {
      Stats.of(small, Fixtures.texts, Nil).clicks.map(_._2).distinct must_== Seq(None)
    }
    "be for the pilot's eight tasks" in {
      Stats.tasks.map(_._3) must_== Seq("round-jurors-form", "round-form-save", "round-juror-pause", "round-juror-add-form",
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
