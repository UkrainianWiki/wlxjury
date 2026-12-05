package flow

import org.specs2.mutable.Specification
import models.AsBuilt

/** The live model's round menu against the rules the header follows (design D, step 3): its tabs are links the
  * header's controller builds (`controllers.RoundHeader`), which ViewScan can't read in the template, so they are held
  * here to `RoundMenuRule`, and its buttons to where the header shows them.
  *
  * On every page that shows the menu, for every phase and viewer the model lists links for (`walked`, `walkedBy`, as
  * every link of the model), a tab `Open` in `RoundMenuRule.of` is a `menu-<page>` link to its page, and a tab
  * `NotYet` or `Hidden`, or none, is no link. Outside those phases and viewers the model lists no link at all.
  */
class AsBuiltMenuSpec extends Specification {

  private val model = AsBuilt.model
  private val menu  = model.menu.get
  private val m     = model.resolved

  /** The page a tab leads to for a viewer, as `controllers.RoundHeader.url` builds it. */
  private def target(tab: MenuTab, viewer: Viewer): PageId = tab match {
    case MenuTab.Rules      => if (viewer == Viewer.Admin || viewer == Viewer.Root) AsBuilt.Form else AsBuilt.Info
    case MenuTab.Files      => AsBuilt.Review
    case MenuTab.Jurors     => AsBuilt.Jurors
    case MenuTab.Statistics => AsBuilt.Stat
  }

  private def menuControls(page: PageId) = m.page(page).toSeq.flatMap(_.controls).filter(_.shown.fromMenu)

  "the live model's round menu" should {

    "be on Statistics only, so far" in {
      menu.pages must_== Set(AsBuilt.Stat)
    }

    "link a tab's page exactly where RoundMenuRule has the tab open, on every page that shows it" in {
      val differences = for {
        page   <- menu.pages.toSeq
        phase  <- Phase.all
        viewer <- Viewer.all
        p       = m.page(page).get
        if p.viewers(viewer) && p.phases(phase)
        listed  = menuControls(page).collect {
                    case l: Link if l.shown.viewers.exists(_(viewer)) && l.shown.phases.exists(_(phase)) => l.to
                  }.toSet
        walked  = m.walked(phase) && m.walkedBy(viewer)
        rule    = RoundMenuRule.of(phase, viewer).toSeq.flatten.collect {
                    case (tab, TabState.Open) if target(tab, viewer) != page => target(tab, viewer)
                  }.toSet
        expected = if (walked) rule else Set.empty[PageId]
        if listed != expected
      } yield s"${page.id}, ${phase.id}, ${viewer.id}: the model links ${listed.map(_.id)}, the rule ${expected.map(_.id)}"
      differences must beEmpty
    }

    "have each tab's link named menu-<page>, with the tab's words" in {
      val links = menuControls(AsBuilt.Stat).collect { case l: Link => l }
      (links.map(l => l.id -> l.label.key).toSet must_== Set("menu-form" -> "round.tab.rules", "menu-info" -> "round.tab.rules",
        "menu-review" -> "round.tab.files", "menu-jurors" -> "round.tab.jurors")) and
        // not by seeing nothing: the admin's and the organizer's tabs while open
        (links.filter(_.shown.phases.exists(_(Phase.Open))).map(l => l.to -> l.shown.viewers.get).toSet must_==
          Set(AsBuilt.Form -> Set[Viewer](Viewer.Admin), AsBuilt.Info -> Set[Viewer](Viewer.Organizer),
            AsBuilt.Review -> Set[Viewer](Viewer.Admin, Viewer.Organizer), AsBuilt.Jurors -> Set[Viewer](Viewer.Admin)))
    }

    "show the header's buttons where the header shows them: Start or Stop to those who administer the round once it is given out, release and abandon to root where RoundActions offers them" in {
      val buttons = menuControls(AsBuilt.Stat).collect { case b: Button => b.id -> b }.toMap
      def shown(id: String, phase: Phase, viewer: Viewer) =
        buttons(id).shown.viewers.exists(_(viewer)) && buttons(id).shown.phases.exists(_(phase))
      val acting = Set[Viewer](Viewer.Admin, Viewer.Root)
      val differences = for {
        phase  <- Phase.all
        viewer <- Viewer.all
        (id, expected) <- Seq(
          "round-start-stop"     -> (acting(viewer) && (Phase.givenOut ++ Phase.held)(phase)),
          "round-release-freeze" -> (RoundActions.of(phase, viewer, RoundActions.showing("round-release-freeze"))("round-release-freeze") == Availability.Offered),
          "round-job-abandon"    -> (RoundActions.of(phase, viewer, RoundActions.showing("round-job-abandon"))("round-job-abandon") == Availability.Offered))
        if shown(id, phase, viewer) != expected
      } yield s"$id, ${phase.id}, ${viewer.id}: shown ${shown(id, phase, viewer)}, the header ${expected}"
      (buttons.keySet must_== Set("round-start-stop", "round-release-freeze", "round-job-abandon")) and
        (differences must beEmpty) and
        (buttons.values.map(b => (b.done, b.refused)).toSet must_== Set((Landing.On(AsBuilt.Stat), Landing.On(AsBuilt.Stat))))
    }
  }
}
