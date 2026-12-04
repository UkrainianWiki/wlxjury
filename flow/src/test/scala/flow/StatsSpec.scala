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
    "be the pilot's for today's pages" in {
      (today.pages, today.views, today.controls, today.links, today.buttons, today.actions) must_== ((14, 14, 121, 87, 18, 13))
      (today.originPages, today.originLinks) must_== ((8, 45))
      (today.busiest, today.busiestPage) must_== ((19, "Edit round N"))
      (today.findings, today.accepted) must_== ((39, 0))
    }
    "be the pilot's for design D" in {
      (d.pages, d.views, d.controls) must_== ((3, 7, 48))
      (d.busiest, d.busiestPage) must_== ((12, "Jurors and voting"))
      (d.findings, d.accepted) must_== ((0, 1))
    }
  }

  "the clicks" should {
    "count a button's first click on its page" in {
      today.clicks.toMap.apply("Add a juror") must beSome(4)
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
