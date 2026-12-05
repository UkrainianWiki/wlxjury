package flow

import org.specs2.mutable.Specification
import Fixtures._

/** The two models' buttons against `RoundActions` (docs/plans/2026-12-04-round-actions-core.md, task 4). The rules O1
  * and O2 compare every button's viewers and phases with where its action would be done; here: that every button is
  * an action's, that today's pages have a button for every action (the texts' Save since "Jurors and voting",
  * docs/plans/2026-12-04-jurors-and-voting.md), and that the design shows no button where it would not be done. What today's pages show where it would be refused is in their expected findings (`RulesSpec`).
  */
class ActionsMatrixSpec extends Specification {

  private val texts = new Texts(Texts.parse(read("conf/messages.en")))

  private def buttons(model: FlowModel): Set[String] =
    model.resolved.pages.flatMap(_.controls.collect { case b: Button => b.id }).toSet

  private def unknown(model: FlowModel): Seq[String] =
    buttons(model).filterNot(id => RoundActions.buttons.contains(id) || RoundActions.withoutRound(id)).toSeq.sorted

  private def ofButtons(model: FlowModel): Seq[Finding] = Rules.check(model, texts).filter(_.rule.startsWith("O"))

  "today's pages" should {
    "have no button that is no action of a round" in {
      unknown(models.AsBuilt.model) must beEmpty
    }
    "have a button for every action" in {
      RoundActions.all.filterNot(buttons(models.AsBuilt.model)) must beEmpty
    }
    "show every action's button wherever it would be done, but the rating's while the round is given out" in {
      // The one exception (part 3 of docs/plans/2026-12-04-jurors-and-voting.md, task 7): round-rating-save is done in
      // an open or stopped round with no cast vote, and no page shows its button yet (the round form keeps a given-out
      // round's rating). Task 8 gives it its Save on "Jurors and voting" and removes this exception.
      val rating = models.AsBuilt.model.pages.flatMap(_.controls).collectFirst { case b: Button if b.id == "round-rating-save" => b }
      (rating.map(_.label.key) must beSome("round.form.reapply")) and
        (ofButtons(models.AsBuilt.model).filter(_.rule == "O2").map(f => f.page -> f.text) must_==
          Seq("form" -> "\"Re-apply filters\" would be done for admin, root while the round is open or stopped, and no page shows it"))
    }
  }

  "design D" should {
    "have no button that is no action of a round" in {
      unknown(models.DesignD.model) must beEmpty
    }
    "have a button for every action" in {
      RoundActions.all.filterNot(buttons(models.DesignD.model)) must beEmpty
    }
    "show each button exactly where its action would be done" in {
      ofButtons(models.DesignD.model) must beEmpty
    }
  }
}
