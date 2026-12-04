package flow

import org.specs2.mutable.Specification
import Availability.Offered

/** A model's buttons against RoundActions: a model lists a button for a viewer in a phase exactly where the action
  * is offered (docs/plans/2026-12-04-round-actions-core.md, task 4).
  */
class ActionsMatrixSpec extends Specification {

  private type Cell = (Viewer, Phase)

  /** Where the model shows a button of each id, over all its pages. */
  private def shown(model: FlowModel): Map[String, Set[Cell]] =
    model.resolved.pages.flatMap(p => p.controls.collect { case b: Button => b }).groupBy(_.id).map { case (id, bs) =>
      id -> bs.flatMap(b => for (v <- b.shown.viewers.get; ph <- b.shown.phases.get) yield (v, ph)).toSet
    }

  /** Where the action is offered, under the facts it shows with. */
  private def offered(action: String): Set[Cell] =
    (for (v <- Viewer.all; ph <- Phase.all if RoundActions.of(ph, v, RoundActions.showing(action))(action) == Offered)
      yield (v, ph)).toSet

  private def cells(cs: Set[Cell]) =
    Viewer.all.flatMap(v => Some(Phase.all.filter(ph => cs((v, ph))).map(_.id)).filter(_.nonEmpty).map(ps => s"${v.id}: ${ps.mkString(" ")}"))
      .mkString("; ")

  private def differences(model: FlowModel): Seq[String] = {
    val rows = shown(model)
    rows.keys.toSeq.sorted.filterNot(RoundActions.withoutRound).flatMap { button =>
      RoundActions.buttons.get(button) match {
        case None => Seq(s"$button: no action of RoundActions")
        case Some(action) =>
          val may    = offered(action)
          val beyond = rows(button) -- may
          // an action's own button is everywhere the action is offered; another page's button of it only somewhere
          val missing = if (button == action) may -- rows(button) else Set.empty[Cell]
          (if (beyond.nonEmpty) Seq(s"$button: shown where $action is not offered: ${cells(beyond)}") else Nil) ++
            (if (missing.nonEmpty) Seq(s"$button: offered, and the model has no row: ${cells(missing)}") else Nil)
      }
    }
  }

  "today's pages" should {
    "show each button exactly where its action is offered" in {
      differences(models.AsBuilt.model) must beEmpty
    }
    "have a button for every action" in {
      RoundActions.all.filterNot(shown(models.AsBuilt.model).contains) must beEmpty
    }
  }

  "design D" should {
    "show each button exactly where its action is offered" in {
      differences(models.DesignD.model) must beEmpty
    }
  }
}
